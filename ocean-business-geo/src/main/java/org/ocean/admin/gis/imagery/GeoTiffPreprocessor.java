package org.ocean.admin.gis.imagery;

import lombok.extern.slf4j.Slf4j;
import it.geosolutions.imageioimpl.plugins.tiff.TIFFImageReaderSpi;
import it.geosolutions.imageioimpl.plugins.tiff.TIFFStreamMetadata;
import org.eclipse.imagen.ImageLayout;
import org.eclipse.imagen.Interpolation;
import org.geotools.api.coverage.grid.GridEnvelope;
import org.geotools.api.parameter.GeneralParameterValue;
import org.geotools.api.referencing.crs.CoordinateReferenceSystem;
import org.geotools.coverage.grid.GridCoverage2D;
import org.geotools.coverage.grid.GridCoverageFactory;
import org.geotools.coverage.grid.GridEnvelope2D;
import org.geotools.coverage.grid.GridGeometry2D;
import org.geotools.coverage.grid.io.AbstractGridFormat;
import org.geotools.coverage.processing.Operations;
import org.geotools.gce.geotiff.GeoTiffFormat;
import org.geotools.gce.geotiff.GeoTiffReader;
import org.geotools.gce.geotiff.GeoTiffWriteParams;
import org.geotools.gce.geotiff.GeoTiffWriter;
import org.geotools.geometry.jts.ReferencedEnvelope;
import org.geotools.referencing.CRS;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.index.strtree.STRtree;
import org.ocean.admin.gis.imagery.GeoTiffTileGenerator.SourceRaster;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.processing.config.GisProcessingProperties;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.stream.ImageInputStream;
import java.awt.Rectangle;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.RenderedImage;
import java.awt.image.WritableRaster;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.stream.Stream;

/** 将任意物理布局的 GeoTIFF 确定性地标准化为有界、目标网格对齐的分块影像。 */
@Slf4j
public class GeoTiffPreprocessor {

    private static final String CACHE_VERSION = "v13-mosaic-overviews";
    private static final String COMPLETE_MARKER = "complete.marker";
    private static final int TIFF_TILE_SIZE = 256;
    private static final int MAX_ZOOM = ImageryTileOptions.MAX_ZOOM;
    private static final double WEB_MERCATOR_LIMIT = 20_037_508.342789244;
    private static final double WEB_MERCATOR_MAX_LATITUDE = 85.0511287798066;
    private static final CoordinateReferenceSystem WGS84 = decode("EPSG:4326");
    private static final CoordinateReferenceSystem WEB_MERCATOR = decode("EPSG:3857");
    private static final ConcurrentHashMap<String, ReentrantLock> JVM_CACHE_LOCKS =
            new ConcurrentHashMap<>();

    private final Path cacheRoot;
    private final Path normalizedRoot;
    private final boolean enabled;
    private final long maxWindowPixels;
    private final int overviewMinimumSize;
    private final GeoTiffOverviewBuilder overviewBuilder;

    public GeoTiffPreprocessor(
            GisProcessingProperties properties,
            org.ocean.admin.gis.service.GisStorageService storage,
            GeoTiffOverviewBuilder overviewBuilder) {
        this.cacheRoot = storage.resolveKey("cache/imagery");
        this.normalizedRoot = storage.resolveKey("runtime/native-read");
        this.enabled = properties.isImageryOptimizationEnabled();
        this.maxWindowPixels = properties.getImageryPreprocessingMaxWindowPixels();
        this.overviewMinimumSize = properties.getImageryOverviewMinSize();
        this.overviewBuilder = overviewBuilder;
    }

    /** 按绘制顺序归并连续的同网格来源，维持不同分辨率和不同输入的覆盖优先级。 */
    public Map<SourceRaster, PreparedRaster> prepare(
            List<SourceRaster> sources,
            ImageryTileOptions options,
            Consumer<ProgressStage> progressListener) {
        var prepared = new LinkedHashMap<SourceRaster, PreparedRaster>();
        var group = new ArrayList<Member>();
        var groupBounds = new Envelope();
        var ordered =
                sources.stream()
                        .sorted(
                                Comparator.comparingDouble(SourceRaster::pixelArea)
                                        .reversed()
                                        .thenComparingInt(SourceRaster::sequence))
                        .toList();
        try {
            for (SourceRaster source : ordered) {
                source.validateUnchanged();
                GeoTiffReader reader = new GeoTiffReader(source.path().toFile());
                RasterInspection inspection;
                try {
                    inspection = inspect(reader, options);
                } finally {
                    reader.dispose();
                }
                if (!enabled) {
                    prepared.put(
                            source,
                            PreparedRaster.direct(
                                    source.path(),
                                    inspection.sourceBounds(),
                                    inspection.width(),
                                    inspection.height()));
                    continue;
                }
                var member = new Member(source, inspection);
                groupBounds.expandToInclude(inspection.sourceBounds());
                if (!group.isEmpty() && !sameGrid(group.getFirst(), member, groupBounds)) {
                    prepared.put(
                            group.getLast().source(),
                            prepareGroup(group, options, progressListener));
                    group.clear();
                    groupBounds = new Envelope(inspection.sourceBounds());
                }
                group.add(member);
            }
            if (!group.isEmpty()) {
                prepared.put(
                        group.getLast().source(), prepareGroup(group, options, progressListener));
            }
            return prepared;
        } catch (RuntimeException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("影像预处理失败: " + ex.getMessage(), ex);
        }
    }

    private record Member(SourceRaster source, RasterInspection raster) {}

    private boolean sameGrid(Member first, Member next, Envelope groupBounds) {
        var a = first.raster();
        var b = next.raster();
        if (!a.northUp()
                || !b.northUp()
                || first.source().nativeZoom() != next.source().nativeZoom()
                || !CRS.equalsIgnoreMetadata(a.sourceCrs(), b.sourceCrs())) {
            return false;
        }
        var origin = a.sourceBounds();
        var bounds = b.sourceBounds();
        double dx = origin.getWidth() / a.width();
        double dy = origin.getHeight() / a.height();
        double x = (bounds.getMinX() - origin.getMinX()) / dx;
        double y = (origin.getMaxY() - bounds.getMaxY()) / dy;
        // 同时核验两端，避免图幅内的微小分辨率差累积成一个像元。
        return groupBounds.getWidth() / dx < Integer.MAX_VALUE - 4L
                && groupBounds.getHeight() / dy < Integer.MAX_VALUE - 4L
                && Math.abs(x - Math.rint(x)) < 1e-6
                && Math.abs(y - Math.rint(y)) < 1e-6
                && Math.abs(bounds.getWidth() / dx - b.width()) < 1e-6
                && Math.abs(bounds.getHeight() / dy - b.height()) < 1e-6;
    }

    private PreparedRaster prepareGroup(
            List<Member> members,
            ImageryTileOptions options,
            Consumer<ProgressStage> progressListener)
            throws Exception {
        long startedAt = System.nanoTime();
        // 网格已验证相同，按输入序号合成，避免坐标相减的浮点尾差颠倒同分辨率来源。
        members =
                members.stream()
                        .sorted(Comparator.comparingInt(member -> member.source().sequence()))
                        .toList();
        var first = members.getFirst();
        var grid = first.raster();
        int zoom = first.source().nativeZoom();
        var sourceBounds = new ReferencedEnvelope(grid.sourceBounds());
        var targetBounds = new ReferencedEnvelope(grid.targetBounds());
        var keys = new StringBuilder();
        for (var member : members) {
            sourceBounds.expandToInclude(member.raster().sourceBounds());
            targetBounds.expandToInclude(member.raster().targetBounds());
            keys.append(cacheKey(member.source().path(), member.raster(), zoom, options));
        }
        String key = keys.toString();
        if (members.size() > 1) {
            key =
                    HexFormat.of()
                            .formatHex(
                                    sha256().digest(
                                                    ("mosaic-v1:" + keys)
                                                            .getBytes(StandardCharsets.UTF_8)));
            int width =
                    Math.toIntExact(
                            Math.round(
                                    sourceBounds.getWidth()
                                            / (grid.sourceBounds().getWidth() / grid.width())));
            int height =
                    Math.toIntExact(
                            Math.round(
                                    sourceBounds.getHeight()
                                            / (grid.sourceBounds().getHeight() / grid.height())));
            var geometry =
                    new GridGeometry2D(new GridEnvelope2D(0, 0, width, height), sourceBounds);
            grid =
                    new RasterInspection(
                            width,
                            height,
                            grid.sourceCrs(),
                            grid.targetCrs(),
                            sourceBounds,
                            targetBounds,
                            geometry,
                            true,
                            TIFF_TILE_SIZE,
                            TIFF_TILE_SIZE,
                            null,
                            null);
        }
        ReentrantLock lock = JVM_CACHE_LOCKS.computeIfAbsent(key, ignored -> new ReentrantLock());
        lock.lock();
        try {
            return prepareLocked(members, grid, zoom, options, progressListener, key, startedAt);
        } finally {
            lock.unlock();
        }
    }

    private PreparedRaster prepareLocked(
            List<Member> members,
            RasterInspection inspection,
            int nativeZoom,
            ImageryTileOptions options,
            Consumer<ProgressStage> progressListener,
            String key,
            long startedAt)
            throws Exception {
        Path cacheDirectory = cacheRoot.resolve(key);
        Files.createDirectories(cacheDirectory);
        Path lockPath = cacheDirectory.resolve("preparation.lock");
        Path generationDirectory = null;
        try (FileChannel lockChannel =
                        FileChannel.open(
                                lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                FileLock ignored = lockChannel.lock()) {
            PreparedRaster cached = loadValidCache(cacheDirectory, inspection);
            if (cached != null) {
                progressListener.accept(
                        ProgressStage.determinate(
                                "preparing",
                                "已复用影像分块优化缓存",
                                cached.parts().size(),
                                cached.parts().size(),
                                ProgressUnit.BLOCK));
                log.info(
                        "[Imagery][Preprocess] 命中分块缓存，分块数: {}，耗时: {} ms",
                        cached.parts().size(),
                        elapsedMillis(startedAt));
                return cached;
            }

            Files.deleteIfExists(cacheDirectory.resolve(COMPLETE_MARKER));
            String generationName = "parts-" + UUID.randomUUID();
            generationDirectory = cacheDirectory.resolve(generationName);
            Files.createDirectories(generationDirectory);

            ReadPlan plan =
                    members.size() == 1
                            ? createReadPlan(inspection, nativeZoom, options)
                            : mosaicReadPlan(members, inspection, nativeZoom, options);
            progressListener.accept(
                    ProgressStage.determinate(
                            "preparing",
                            "影像预处理工作量已确定，共" + plan.windows().size() + "个分块",
                            0,
                            plan.windows().size(),
                            ProgressUnit.BLOCK));
            log.info(
                    "[Imagery][Preprocess] 开始有界分块处理，分块数: {}，最大窗口像素: {}，" + "全局目标尺寸: {}x{}",
                    plan.windows().size(),
                    maxWindowPixels,
                    plan.globalTargetGrid().getGridRange2D().width,
                    plan.globalTargetGrid().getGridRange2D().height);

            List<PreparedPart> parts =
                    prepareParts(
                            members,
                            inspection,
                            options,
                            generationDirectory,
                            plan.windows(),
                            progressListener);

            for (var member : members) {
                member.source().validateUnchanged();
            }
            Files.writeString(
                    cacheDirectory.resolve(COMPLETE_MARKER),
                    generationName + "\n" + parts.size(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING);
            cleanupStaleGenerations(cacheDirectory, generationName);
            log.info(
                    "[Imagery][Preprocess] 有界分块处理完成，分块数: {}，总耗时: {} ms",
                    parts.size(),
                    elapsedMillis(startedAt));
            return new PreparedRaster(
                    List.copyOf(parts),
                    inspection.targetBounds(),
                    inspection.width(),
                    inspection.height(),
                    true,
                    false,
                    false);
        } catch (Exception ex) {
            Files.deleteIfExists(cacheDirectory.resolve(COMPLETE_MARKER));
            try {
                if (generationDirectory != null) {
                    deleteRecursively(generationDirectory);
                }
            } catch (IOException cleanupException) {
                ex.addSuppressed(cleanupException);
                log.warn(
                        "[Imagery][Preprocess] 未完成分块暂时无法清理: {}",
                        generationDirectory,
                        cleanupException);
            }
            throw ex;
        }
    }

    private List<PreparedPart> prepareParts(
            List<Member> members,
            RasterInspection inspection,
            ImageryTileOptions options,
            Path directory,
            List<ReadWindow> windows,
            Consumer<ProgressStage> progress)
            throws Exception {
        int processors = Runtime.getRuntime().availableProcessors();
        long heap = Runtime.getRuntime().maxMemory();
        long largestWindow = 1;
        for (ReadWindow window : windows) {
            var source = window.sourceRead();
            var target = window.targetGrid().getGridRange2D();
            largestWindow =
                    Math.max(
                            largestWindow,
                            Math.max(
                                    (long) source.width * source.height,
                                    (long) target.width * target.height));
        }
        // 每个窗口同时持有源、重采样输出及概览，按像元数限制并行窗口。
        int workers =
                (int) Math.max(1, Math.min(8, Math.min(processors / 3, heap / 64 / largestWindow)));
        workers = Math.max(1, Math.min(workers, windows.size()));
        var next = new AtomicInteger();
        var parts = new PreparedPart[windows.size()];
        try (var executor = Executors.newFixedThreadPool(workers)) {
            var completed = new ExecutorCompletionService<Void>(executor);
            var count = new AtomicInteger();
            try {
                for (int worker = 0; worker < workers; worker++) {
                    completed.submit(
                            () -> {
                                try (var reader = new MosaicWindows(members, inspection)) {
                                    int index;
                                    while ((index = next.getAndIncrement()) < windows.size()) {
                                        if (Thread.currentThread().isInterrupted()) {
                                            throw new InterruptedException("影像预处理已中断");
                                        }
                                        parts[index] =
                                                preparePart(
                                                        reader,
                                                        inspection,
                                                        options,
                                                        directory,
                                                        windows.get(index));
                                        count.incrementAndGet();
                                    }
                                }
                                return null;
                            });
                }
                int reported = 0;
                while (workers > 0) {
                    var finished = completed.poll(2, TimeUnit.SECONDS);
                    if (finished != null) {
                        finished.get();
                        workers--;
                    }
                    int done = count.get();
                    if (done != reported) {
                        progress.accept(
                                ProgressStage.determinate(
                                        "preparing",
                                        "正在标准化影像分块：" + done + "/" + windows.size(),
                                        done,
                                        windows.size(),
                                        ProgressUnit.BLOCK));
                        reported = done;
                    }
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw ex;
            } finally {
                executor.shutdownNow();
            }
        }
        return List.of(parts);
    }

    private PreparedPart preparePart(
            MosaicWindows windowReader,
            RasterInspection inspection,
            ImageryTileOptions options,
            Path partsDirectory,
            ReadWindow window)
            throws Exception {
        long startedAt = System.nanoTime();
        GridCoverage2D boundedSource = null;
        GridCoverage2D projected = null;
        Path partPath = partsDirectory.resolve("part-%06d.tif".formatted(window.sequence()));
        try {
            boundedSource = readWindow(windowReader, inspection, window.sourceRead());
            projected =
                    (GridCoverage2D)
                            Operations.DEFAULT.resample(
                                    boundedSource,
                                    inspection.targetCrs(),
                                    window.targetGrid(),
                                    interpolation(options.resampling()),
                                    new double[] {0, 0, 0, 0});
            int overviews = writeCoverage(projected, partPath, options.resampling());
            overviewBuilder.validate(partPath, overviewMinimumSize);
            log.info(
                    "[Imagery][Preprocess][{}/{}] 分块完成，源核心: {}，源读取: {}，"
                            + "目标尺寸: {}x{}，概览层数: {}，耗时: {} ms",
                    window.sequence() + 1,
                    window.total(),
                    window.sourceCore(),
                    window.sourceRead(),
                    window.targetGrid().getGridRange2D().width,
                    window.targetGrid().getGridRange2D().height,
                    overviews,
                    elapsedMillis(startedAt));
            return new PreparedPart(
                    partPath,
                    window.targetBounds(),
                    window.sequence(),
                    window.targetGrid().getGridRange2D().width,
                    window.targetGrid().getGridRange2D().height,
                    overviews);
        } finally {
            if (projected != null) {
                projected.dispose(true);
            }
            if (boundedSource != null) {
                boundedSource.dispose(true);
            }
        }
    }

    private GridCoverage2D readWindow(
            MosaicWindows windowReader, RasterInspection inspection, GridEnvelope2D region)
            throws Exception {
        ReferencedEnvelope envelope =
                gridEnvelope(inspection.sourceGrid(), region, inspection.sourceCrs());
        BufferedImage image = windowReader.read(region);
        int actualWidth = image.getWidth();
        int actualHeight = image.getHeight();
        if (actualWidth != region.width || actualHeight != region.height) {
            image.flush();
            throw new IOException(
                    "GeoTIFF 窗口读取结果与请求不一致，期望 "
                            + region.width
                            + "x"
                            + region.height
                            + "，实际 "
                            + actualWidth
                            + "x"
                            + actualHeight);
        }
        return new GridCoverageFactory().create("source-window", image, envelope);
    }

    private int writeCoverage(
            GridCoverage2D coverage, Path output, ImageryTileOptions.Resampling resampling)
            throws IOException {
        Path temporary = output.resolveSibling(output.getFileName() + ".tmp");
        Files.deleteIfExists(temporary);
        GridCoverage2D materialized = materializeCoverage(coverage);
        GeoTiffWriter writer = null;
        try {
            GeoTiffWriteParams writeParams = new GeoTiffWriteParams();
            writeParams.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            writeParams.setCompressionType("Deflate");
            writeParams.setCompressionQuality(0.6F);
            writeParams.setTilingMode(ImageWriteParam.MODE_EXPLICIT);
            int tileWidth = Math.min(TIFF_TILE_SIZE, materialized.getRenderedImage().getWidth());
            int tileHeight = Math.min(TIFF_TILE_SIZE, materialized.getRenderedImage().getHeight());
            writeParams.setTiling(Math.max(1, tileWidth), Math.max(1, tileHeight));
            writeParams.setForceToBigTIFF(false);

            GeoTiffFormat format = new GeoTiffFormat();
            var parameters = format.getWriteParameters();
            parameters
                    .parameter(AbstractGridFormat.GEOTOOLS_WRITE_PARAMS.getName().toString())
                    .setValue(writeParams);
            writer = new GeoTiffWriter(temporary.toFile());
            writer.write(materialized, parameters.values().toArray(new GeneralParameterValue[0]));
            writer.dispose();
            writer = null;
            moveAtomically(temporary, output);
            return overviewBuilder.build(
                    output, materialized.getRenderedImage(), overviewMinimumSize, resampling);
        } finally {
            if (writer != null) {
                writer.dispose();
            }
            materialized.dispose(true);
        }
    }

    private GridCoverage2D materializeCoverage(GridCoverage2D coverage) throws IOException {
        RenderedImage source = coverage.getRenderedImage();
        ColorModel colorModel = source.getColorModel();
        if (colorModel == null) {
            throw new IOException("重投影影像缺少颜色模型");
        }
        WritableRaster canonicalRaster =
                colorModel.createCompatibleWritableRaster(source.getWidth(), source.getHeight());
        WritableRaster sourceAlignedRaster =
                canonicalRaster.createWritableTranslatedChild(source.getMinX(), source.getMinY());
        source.copyData(sourceAlignedRaster);
        BufferedImage image =
                new BufferedImage(
                        colorModel, canonicalRaster, colorModel.isAlphaPremultiplied(), null);
        GridGeometry2D canonicalGeometry = coverage.getGridGeometry().toCanonical();
        validateCanonicalGrid(source, image, canonicalGeometry);
        return new GridCoverageFactory()
                .create(
                        coverage.getName(),
                        image,
                        canonicalGeometry,
                        coverage.getSampleDimensions(),
                        null,
                        null);
    }

    private void validateCanonicalGrid(
            RenderedImage source, BufferedImage image, GridGeometry2D geometry) throws IOException {
        GridEnvelope2D range = geometry.getGridRange2D();
        if (image.getMinX() != range.x
                || image.getMinY() != range.y
                || image.getWidth() != range.width
                || image.getHeight() != range.height) {
            throw new IOException(
                    "重投影影像规范化后网格不一致，源图像范围: "
                            + imageRange(source)
                            + "，规范化图像范围: "
                            + imageRange(image)
                            + "，规范化网格范围: "
                            + gridRange(range));
        }
    }

    private String imageRange(RenderedImage image) {
        return "[x="
                + image.getMinX()
                + ".."
                + (image.getMinX() + image.getWidth())
                + ", y="
                + image.getMinY()
                + ".."
                + (image.getMinY() + image.getHeight())
                + ")";
    }

    private String gridRange(GridEnvelope2D range) {
        return "[x="
                + range.x
                + ".."
                + (range.x + range.width)
                + ", y="
                + range.y
                + ".."
                + (range.y + range.height)
                + ")";
    }

    /** 在瓦片矩阵上分配不重叠的目标窗口，仅枚举有来源覆盖的块。 */
    private ReadPlan mosaicReadPlan(
            List<Member> members, RasterInspection grid, int nativeZoom, ImageryTileOptions options)
            throws Exception {
        int zoom = options.maxZoom() == null ? nativeZoom : Math.min(nativeZoom, options.maxZoom());
        double step = worldHeight(options.targetCrs()) / (TIFF_TILE_SIZE * (1L << zoom));
        int side =
                Math.max(
                        1, Math.min(2048, Integer.highestOneBit((int) Math.sqrt(maxWindowPixels))));
        side = Math.min(side, TIFF_TILE_SIZE << zoom);
        double west = worldMinX(options.targetCrs());
        double north = worldMaxY(options.targetCrs());
        var blocks = new LinkedHashSet<Long>();
        var footprints = new STRtree();
        for (var member : members) {
            var bounds = member.raster().targetBounds();
            footprints.insert(bounds, bounds);
            int x0 = (int) Math.floor(snapPixelCoordinate((bounds.getMinX() - west) / step) / side);
            int y0 =
                    (int) Math.floor(snapPixelCoordinate((north - bounds.getMaxY()) / step) / side);
            int x1 = (int) Math.ceil(snapPixelCoordinate((bounds.getMaxX() - west) / step) / side);
            int y1 = (int) Math.ceil(snapPixelCoordinate((north - bounds.getMinY()) / step) / side);
            for (int y = y0; y < y1; y++) {
                for (int x = x0; x < x1; x++) {
                    blocks.add(((long) x << 32) | (y & 0xffffffffL));
                }
            }
        }
        var windows = new ArrayList<ReadWindowSeed>();
        footprints.build();
        for (long block : blocks) {
            int x = (int) (block >>> 32) * side;
            int y = (int) block * side;
            planMosaicWindow(grid, footprints, west, north, step, x, y, side, windows);
        }
        return numberedWindows(targetGrid(grid, nativeZoom, options), windows);
    }

    private void planMosaicWindow(
            RasterInspection grid,
            STRtree footprints,
            double west,
            double north,
            double step,
            int x,
            int y,
            int size,
            List<ReadWindowSeed> windows)
            throws Exception {
        var bounds =
                new ReferencedEnvelope(
                        west + x * step,
                        west + ((long) x + size) * step,
                        north - ((long) y + size) * step,
                        north - y * step,
                        grid.targetCrs());
        var covered = new ReferencedEnvelope(grid.targetCrs());
        for (Object item : footprints.query(bounds)) {
            var overlap = bounds.intersection((ReferencedEnvelope) item);
            if (overlap.getWidth() > 0 && overlap.getHeight() > 0) {
                covered.expandToInclude(overlap);
            }
        }
        if (covered.isEmpty()) {
            return;
        }
        var sourceBounds = covered.transform(grid.sourceCrs(), true);
        var core =
                intersection(
                        grid.sourceGrid().worldToGrid(sourceBounds),
                        new GridEnvelope2D(0, 0, grid.width(), grid.height()));
        if (core.isEmpty()) {
            return;
        }
        var read = expand(core, 2, grid.width(), grid.height());
        boolean sparse = size > TIFF_TILE_SIZE && covered.getArea() < bounds.getArea() / 4;
        if (size > 1 && (sparse || (long) read.width * read.height > maxWindowPixels)) {
            int half = size / 2;
            for (int row = 0; row < 2; row++) {
                for (int col = 0; col < 2; col++) {
                    planMosaicWindow(
                            grid,
                            footprints,
                            west,
                            north,
                            step,
                            x + col * half,
                            y + row * half,
                            half,
                            windows);
                }
            }
            return;
        }
        if (size == 1 && (long) read.width * read.height > maxWindowPixels) {
            // 单个目标像素只需中心附近的插值样本，跨度再大也不读取整幅源图。
            var centre =
                    new ReferencedEnvelope(
                                    bounds.centre().x,
                                    bounds.centre().x,
                                    bounds.centre().y,
                                    bounds.centre().y,
                                    grid.targetCrs())
                            .transform(grid.sourceCrs(), true);
            var src = grid.sourceBounds();
            int col =
                    (int)
                            Math.floor(
                                    (centre.getMinX() - src.getMinX())
                                            / src.getWidth()
                                            * grid.width());
            int row =
                    (int)
                            Math.floor(
                                    (src.getMaxY() - centre.getMaxY())
                                            / src.getHeight()
                                            * grid.height());
            if (col < 0 || row < 0 || col >= grid.width() || row >= grid.height()) {
                return;
            }
            read = expand(new GridEnvelope2D(col, row, 1, 1), 2, grid.width(), grid.height());
        }
        var partGrid = new GridGeometry2D(new GridEnvelope2D(0, 0, size, size), bounds);
        windows.add(new ReadWindowSeed(core, read, partGrid, bounds));
    }

    private ReadPlan createReadPlan(
            RasterInspection inspection, int nativeZoom, ImageryTileOptions options)
            throws Exception {
        GridGeometry2D globalTargetGrid = targetGrid(inspection, nativeZoom, options);
        int width = inspection.width();
        int height = inspection.height();
        int blockWidth = inspection.blockWidth();
        int blockHeight = inspection.blockHeight();
        long blockPixels = Math.multiplyExact((long) blockWidth, blockHeight);
        long maxBlocks = Math.max(1L, maxWindowPixels / blockPixels);

        int blocksX = divideCeil(width, blockWidth);
        int blocksY = divideCeil(height, blockHeight);
        int windowBlocksX;
        int windowBlocksY;
        if (blockWidth >= width) {
            windowBlocksX = 1;
            windowBlocksY = (int) Math.min(blocksY, maxBlocks);
        } else {
            double squareBlockColumns = Math.sqrt(maxBlocks * ((double) blockHeight / blockWidth));
            windowBlocksX = Math.max(1, Math.min(blocksX, (int) Math.floor(squareBlockColumns)));
            windowBlocksY =
                    Math.max(1, Math.min(blocksY, (int) Math.max(1L, maxBlocks / windowBlocksX)));
        }
        int windowWidth = Math.multiplyExact(windowBlocksX, blockWidth);
        int windowHeight = Math.multiplyExact(windowBlocksY, blockHeight);
        int interpolationRadius =
                options.resampling() == ImageryTileOptions.Resampling.NEAREST ? 0 : 1;
        ReferencedEnvelope valid =
                validSourceBounds(
                        inspection.sourceBounds(), inspection.sourceCrs(), inspection.targetCrs());
        GridEnvelope2D validSourceGrid =
                intersection(
                        inspection.sourceGrid().worldToGrid(valid),
                        new GridEnvelope2D(0, 0, width, height));

        List<ReadWindowSeed> seeds = new ArrayList<>();
        for (int y = 0; y < height; y += windowHeight) {
            for (int x = 0; x < width; x += windowWidth) {
                GridEnvelope2D core =
                        intersection(
                                new GridEnvelope2D(
                                        x,
                                        y,
                                        Math.min(windowWidth, width - x),
                                        Math.min(windowHeight, height - y)),
                                validSourceGrid);
                if (core.isEmpty()) {
                    continue;
                }
                ReferencedEnvelope coreEnvelope =
                        gridEnvelope(inspection.sourceGrid(), core, inspection.sourceCrs());
                double minX = Math.max(coreEnvelope.getMinX(), valid.getMinX());
                double maxX = Math.min(coreEnvelope.getMaxX(), valid.getMaxX());
                double minY = Math.max(coreEnvelope.getMinY(), valid.getMinY());
                double maxY = Math.min(coreEnvelope.getMaxY(), valid.getMaxY());
                if (minX >= maxX || minY >= maxY) {
                    continue;
                }
                coreEnvelope =
                        new ReferencedEnvelope(minX, maxX, minY, maxY, inspection.sourceCrs());
                ReferencedEnvelope transformed =
                        clampTarget(
                                coreEnvelope.transform(inspection.targetCrs(), true),
                                options.targetCrs());
                GridGeometry2D partGrid =
                        alignedPartGrid(globalTargetGrid, transformed, inspection.targetCrs());
                GridEnvelope2D read =
                        sourceReadWindow(inspection, core, partGrid, interpolationRadius);
                seeds.add(
                        new ReadWindowSeed(
                                core,
                                read,
                                partGrid,
                                new ReferencedEnvelope(partGrid.getEnvelope2D())));
            }
        }
        return numberedWindows(globalTargetGrid, seeds);
    }

    private ReadPlan numberedWindows(GridGeometry2D globalTargetGrid, List<ReadWindowSeed> seeds) {
        List<ReadWindow> windows = new ArrayList<>(seeds.size());
        for (int index = 0; index < seeds.size(); index++) {
            ReadWindowSeed seed = seeds.get(index);
            windows.add(
                    new ReadWindow(
                            seed.sourceCore(),
                            seed.sourceRead(),
                            seed.targetGrid(),
                            seed.targetBounds(),
                            index,
                            seeds.size()));
        }
        return new ReadPlan(globalTargetGrid, List.copyOf(windows));
    }

    private GridEnvelope2D sourceReadWindow(
            RasterInspection inspection,
            GridEnvelope2D sourceCore,
            GridGeometry2D targetGrid,
            int interpolationRadius)
            throws Exception {
        ReferencedEnvelope requiredSourceBounds =
                new ReferencedEnvelope(targetGrid.getEnvelope2D())
                        .transform(inspection.sourceCrs(), true);
        GridEnvelope2D requiredSourceGrid =
                inspection.sourceGrid().worldToGrid(requiredSourceBounds);

        int minX = Math.min(sourceCore.x, requiredSourceGrid.x);
        int minY = Math.min(sourceCore.y, requiredSourceGrid.y);
        int maxX =
                Math.max(
                        sourceCore.x + sourceCore.width,
                        requiredSourceGrid.x + requiredSourceGrid.width);
        int maxY =
                Math.max(
                        sourceCore.y + sourceCore.height,
                        requiredSourceGrid.y + requiredSourceGrid.height);
        GridEnvelope2D required = new GridEnvelope2D(minX, minY, maxX - minX, maxY - minY);
        return expand(required, interpolationRadius, inspection.width(), inspection.height());
    }

    private GridGeometry2D alignedPartGrid(
            GridGeometry2D global, ReferencedEnvelope bounds, CoordinateReferenceSystem targetCrs) {
        GridEnvelope2D grid = global.getGridRange2D();
        ReferencedEnvelope globalBounds = new ReferencedEnvelope(global.getEnvelope2D());
        double resolutionX = globalBounds.getWidth() / grid.width;
        double resolutionY = globalBounds.getHeight() / grid.height;
        int minX =
                clamp(
                        (int) Math.floor((bounds.getMinX() - globalBounds.getMinX()) / resolutionX),
                        0,
                        grid.width - 1);
        int maxX =
                clamp(
                        (int) Math.ceil((bounds.getMaxX() - globalBounds.getMinX()) / resolutionX),
                        minX + 1,
                        grid.width);
        int minY =
                clamp(
                        (int) Math.floor((globalBounds.getMaxY() - bounds.getMaxY()) / resolutionY),
                        0,
                        grid.height - 1);
        int maxY =
                clamp(
                        (int) Math.ceil((globalBounds.getMaxY() - bounds.getMinY()) / resolutionY),
                        minY + 1,
                        grid.height);
        ReferencedEnvelope aligned =
                new ReferencedEnvelope(
                        globalBounds.getMinX() + minX * resolutionX,
                        globalBounds.getMinX() + maxX * resolutionX,
                        globalBounds.getMaxY() - maxY * resolutionY,
                        globalBounds.getMaxY() - minY * resolutionY,
                        targetCrs);
        return new GridGeometry2D(new GridEnvelope2D(0, 0, maxX - minX, maxY - minY), aligned);
    }

    private PreparedRaster loadValidCache(Path cacheDirectory, RasterInspection inspection) {
        if (!Files.isRegularFile(cacheDirectory.resolve(COMPLETE_MARKER))) {
            return null;
        }
        String generationName;
        int partCount;
        try {
            var marker =
                    Files.readAllLines(
                            cacheDirectory.resolve(COMPLETE_MARKER), StandardCharsets.UTF_8);
            if (marker.size() != 2) {
                return null;
            }
            generationName = marker.getFirst();
            partCount = Integer.parseInt(marker.getLast());
        } catch (IOException | NumberFormatException ex) {
            return null;
        }
        if (!generationName.startsWith("parts-")
                || generationName.contains("..")
                || generationName.contains("/")
                || generationName.contains("\\")) {
            return null;
        }
        Path partsDirectory = cacheDirectory.resolve(generationName);
        try (Stream<Path> paths = Files.list(partsDirectory)) {
            List<Path> partPaths =
                    paths.filter(path -> path.getFileName().toString().endsWith(".tif"))
                            .sorted()
                            .toList();
            if (partPaths.isEmpty() || partPaths.size() != partCount) {
                return null;
            }
            List<PreparedPart> parts = new ArrayList<>(partPaths.size());
            for (int index = 0; index < partPaths.size(); index++) {
                Path path = partPaths.get(index);
                int overviews = overviewBuilder.validate(path, overviewMinimumSize);
                GeoTiffReader partReader = new GeoTiffReader(path.toFile());
                try {
                    parts.add(
                            new PreparedPart(
                                    path,
                                    new ReferencedEnvelope(partReader.getOriginalEnvelope()),
                                    index,
                                    partReader.getOriginalGridRange().getSpan(0),
                                    partReader.getOriginalGridRange().getSpan(1),
                                    overviews));
                } finally {
                    partReader.dispose();
                }
            }
            return new PreparedRaster(
                    List.copyOf(parts),
                    inspection.targetBounds(),
                    inspection.width(),
                    inspection.height(),
                    true,
                    true,
                    false);
        } catch (Exception ex) {
            log.warn("[Imagery][Preprocess] 分块缓存无效，将重新生成: {}", cacheDirectory, ex);
            return null;
        }
    }

    private RasterInspection inspect(GeoTiffReader reader, ImageryTileOptions options)
            throws Exception {
        GridEnvelope range = reader.getOriginalGridRange();
        int width = range.getSpan(0);
        int height = range.getSpan(1);
        CoordinateReferenceSystem sourceCrs = canonicalCrs(reader.getCoordinateReferenceSystem());
        CoordinateReferenceSystem targetCrs = targetCrs(options.targetCrs());
        ImageLayout layout = reader.getImageLayout();
        int blockWidth =
                layout.isValid(ImageLayout.TILE_WIDTH_MASK) ? layout.getTileWidth(null) : width;
        int blockHeight =
                layout.isValid(ImageLayout.TILE_HEIGHT_MASK) ? layout.getTileHeight(null) : height;
        blockWidth = clamp(blockWidth, 1, width);
        blockHeight = clamp(blockHeight, 1, height);
        var transform =
                reader.getOriginalGridToWorld(
                        org.geotools.api.referencing.datum.PixelInCell.CELL_CORNER);
        boolean northUp =
                transform instanceof java.awt.geom.AffineTransform affine
                        && affine.getScaleX() > 0
                        && affine.getScaleY() < 0
                        && affine.getShearX() == 0
                        && affine.getShearY() == 0;
        ReferencedEnvelope sourceBounds =
                new ReferencedEnvelope(reader.getOriginalEnvelope()).transform(sourceCrs, true);
        ReferencedEnvelope targetBounds =
                clampTarget(
                        validSourceBounds(sourceBounds, sourceCrs, targetCrs)
                                .transform(targetCrs, true),
                        options.targetCrs());
        return new RasterInspection(
                width,
                height,
                sourceCrs,
                targetCrs,
                sourceBounds,
                targetBounds,
                new GridGeometry2D(reader.getOriginalGridRange(), reader.getOriginalEnvelope()),
                northUp,
                blockWidth,
                blockHeight,
                reader.getMetadata().hasNoData() ? reader.getMetadata().getNoData() : null,
                reader.getMaskOverviewProvider().hasExternalMasks()
                        ? Path.of(reader.getMaskOverviewProvider().getMaskURL().toURI())
                        : null);
    }

    private GridGeometry2D targetGrid(
            RasterInspection inspection, int nativeZoom, ImageryTileOptions options)
            throws Exception {
        ReferencedEnvelope bounded = inspection.targetBounds();
        int preparationZoom =
                options.maxZoom() == null ? nativeZoom : Math.min(nativeZoom, options.maxZoom());
        double resolution =
                worldHeight(options.targetCrs())
                        / (ImageryTileOptions.TILE_SIZE * (1L << preparationZoom));
        ReferencedEnvelope aligned = alignToPixelGrid(bounded, options.targetCrs(), resolution);
        int width = Math.toIntExact(Math.round(aligned.getWidth() / resolution));
        int height = Math.toIntExact(Math.round(aligned.getHeight() / resolution));
        if (width < 1 || height < 1) {
            throw new IllegalArgumentException("重投影后的目标栅格尺寸无效");
        }
        return new GridGeometry2D(new GridEnvelope2D(0, 0, width, height), aligned);
    }

    private ReferencedEnvelope validSourceBounds(
            ReferencedEnvelope bounds,
            CoordinateReferenceSystem sourceCrs,
            CoordinateReferenceSystem targetCrs) {
        if (CRS.equalsIgnoreMetadata(sourceCrs, WEB_MERCATOR)) {
            // 投影前先裁掉世界边界外的网格余量，避免经度转换将边缘绕回另一侧。
            return clampTarget(bounds, ImageryTileOptions.TargetCrs.EPSG_3857);
        }
        if (!CRS.equalsIgnoreMetadata(sourceCrs, WGS84)
                || !CRS.equalsIgnoreMetadata(targetCrs, WEB_MERCATOR)) {
            return bounds;
        }
        double minY = Math.max(bounds.getMinY(), -WEB_MERCATOR_MAX_LATITUDE);
        double maxY = Math.min(bounds.getMaxY(), WEB_MERCATOR_MAX_LATITUDE);
        if (minY >= maxY) {
            throw new IllegalArgumentException("影像范围不在 Web Mercator 有效纬度范围内");
        }
        return new ReferencedEnvelope(bounds.getMinX(), bounds.getMaxX(), minY, maxY, WGS84);
    }

    private ReferencedEnvelope clampTarget(
            ReferencedEnvelope bounds, ImageryTileOptions.TargetCrs targetCrs) {
        double minX = Math.max(worldMinX(targetCrs), bounds.getMinX());
        double maxX = Math.min(worldMaxX(targetCrs), bounds.getMaxX());
        double minY = Math.max(worldMinY(targetCrs), bounds.getMinY());
        double maxY = Math.min(worldMaxY(targetCrs), bounds.getMaxY());
        if (minX >= maxX || minY >= maxY) {
            throw new IllegalArgumentException("GeoTIFF 范围不在目标坐标系可处理区域内");
        }
        return new ReferencedEnvelope(minX, maxX, minY, maxY, targetCrs(targetCrs));
    }

    private ReferencedEnvelope alignToPixelGrid(
            ReferencedEnvelope bounds, ImageryTileOptions.TargetCrs targetCrs, double resolution) {
        double minPixelX =
                snapPixelCoordinate((bounds.getMinX() - worldMinX(targetCrs)) / resolution);
        double maxPixelX =
                snapPixelCoordinate((bounds.getMaxX() - worldMinX(targetCrs)) / resolution);
        double minPixelY =
                snapPixelCoordinate((worldMaxY(targetCrs) - bounds.getMaxY()) / resolution);
        double maxPixelY =
                snapPixelCoordinate((worldMaxY(targetCrs) - bounds.getMinY()) / resolution);
        double minX = worldMinX(targetCrs) + Math.floor(minPixelX) * resolution;
        double maxX = worldMinX(targetCrs) + Math.ceil(maxPixelX) * resolution;
        double maxY = worldMaxY(targetCrs) - Math.floor(minPixelY) * resolution;
        double minY = worldMaxY(targetCrs) - Math.ceil(maxPixelY) * resolution;
        return clampTarget(
                new ReferencedEnvelope(minX, maxX, minY, maxY, targetCrs(targetCrs)), targetCrs);
    }

    /** 防止 GeoTransform 的十进制尾差把已对齐边界错误扩展一个完整目标像素。 */
    private double snapPixelCoordinate(double value) {
        double integer = Math.rint(value);
        double tolerance = Math.max(1e-6, Math.ulp(Math.max(1.0, Math.abs(value))) * 32.0);
        return Math.abs(value - integer) <= tolerance ? integer : value;
    }

    private ReferencedEnvelope gridEnvelope(
            GridGeometry2D grid, GridEnvelope2D region, CoordinateReferenceSystem crs)
            throws Exception {
        return new ReferencedEnvelope(grid.gridToWorld(region), crs);
    }

    private GridEnvelope2D expand(GridEnvelope2D core, int radius, int width, int height) {
        int minX = Math.max(0, core.x - radius);
        int minY = Math.max(0, core.y - radius);
        int maxX = Math.min(width, core.x + core.width + radius);
        int maxY = Math.min(height, core.y + core.height + radius);
        return new GridEnvelope2D(minX, minY, maxX - minX, maxY - minY);
    }

    private GridEnvelope2D intersection(GridEnvelope2D left, GridEnvelope2D right) {
        int minX = Math.max(left.x, right.x);
        int minY = Math.max(left.y, right.y);
        int maxX = Math.min(left.x + left.width, right.x + right.width);
        int maxY = Math.min(left.y + left.height, right.y + right.height);
        return new GridEnvelope2D(minX, minY, Math.max(0, maxX - minX), Math.max(0, maxY - minY));
    }

    private Interpolation interpolation(ImageryTileOptions.Resampling resampling) {
        return Interpolation.getInstance(
                resampling == ImageryTileOptions.Resampling.NEAREST
                        ? Interpolation.INTERP_NEAREST
                        : Interpolation.INTERP_BILINEAR);
    }

    private CoordinateReferenceSystem canonicalCrs(CoordinateReferenceSystem crs) {
        if (crs == null) {
            throw new IllegalArgumentException("GeoTIFF 缺少坐标参考系");
        }
        if (CRS.equalsIgnoreMetadata(crs, WGS84)) {
            return WGS84;
        }
        if (CRS.equalsIgnoreMetadata(crs, WEB_MERCATOR)) {
            return WEB_MERCATOR;
        }
        return crs;
    }

    private CoordinateReferenceSystem targetCrs(ImageryTileOptions.TargetCrs targetCrs) {
        return targetCrs == ImageryTileOptions.TargetCrs.EPSG_4326 ? WGS84 : WEB_MERCATOR;
    }

    /**
     * 为栅格瓦片缓存生成一个唯一且稳定的缓存键
     * @param source 源栅格文件路径
     * @param inspection 对源文件进行检查后得到的信息
     * @param options 瓦片生成选项
     * @return 缓存键
     * @throws IOException io异常
     */
    private String cacheKey(
            Path source, RasterInspection inspection, int nativeZoom, ImageryTileOptions options)
            throws IOException {
        boolean temporary = source.startsWith(normalizedRoot);
        String identity = fileIdentity(source, temporary);
        int preparationZoom =
                options.maxZoom() == null ? nativeZoom : Math.min(nativeZoom, options.maxZoom());
        String value =
                CACHE_VERSION
                        + '|'
                        + identity
                        + '|'
                        + options.targetCrs().code()
                        + '|'
                        + preparationZoom
                        + '|'
                        + options.resampling()
                        + '|'
                        + maxWindowPixels
                        + '|'
                        + overviewMinimumSize;
        if (inspection.maskPath() != null) {
            value += "|mask:" + fileIdentity(inspection.maskPath(), temporary);
        }
        return HexFormat.of().formatHex(sha256().digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private String fileIdentity(Path path, boolean temporary) throws IOException {
        if (!temporary) {
            return path + "|" + Files.size(path) + "|" + Files.getLastModifiedTime(path);
        }
        // 原生工作进程每次使用不同目录，标准化 TIFF 的内容包含实际波段、显示范围及定位。
        var digest = sha256();
        try (var input = new java.security.DigestInputStream(Files.newInputStream(path), digest)) {
            input.transferTo(java.io.OutputStream.nullOutputStream());
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("当前 JVM 不支持 SHA-256", ex);
        }
    }

    private void deleteRecursively(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    private void cleanupStaleGenerations(Path cacheDirectory, String activeGeneration) {
        try (Stream<Path> paths = Files.list(cacheDirectory)) {
            for (Path path :
                    paths.filter(Files::isDirectory)
                            .filter(
                                    candidate ->
                                            candidate.getFileName().toString().startsWith("parts-"))
                            .filter(
                                    candidate ->
                                            !candidate
                                                    .getFileName()
                                                    .toString()
                                                    .equals(activeGeneration))
                            .toList()) {
                try {
                    deleteRecursively(path);
                } catch (IOException ex) {
                    log.debug("[Imagery][Preprocess] 旧缓存代次暂时无法清理: {}", path, ex);
                }
            }
        } catch (IOException ex) {
            log.debug("[Imagery][Preprocess] 无法枚举旧缓存代次: {}", cacheDirectory, ex);
        }
    }

    private void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(
                    source,
                    target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static CoordinateReferenceSystem decode(String code) {
        try {
            return CRS.decode(code, true);
        } catch (Exception ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private int divideCeil(int value, int divisor) {
        return (value + divisor - 1) / divisor;
    }

    private int clamp(int value, int minimum, int maximum) {
        return Math.max(minimum, Math.min(maximum, value));
    }

    private double worldMinX(ImageryTileOptions.TargetCrs targetCrs) {
        return targetCrs == ImageryTileOptions.TargetCrs.EPSG_4326 ? -180.0 : -WEB_MERCATOR_LIMIT;
    }

    private double worldMaxX(ImageryTileOptions.TargetCrs targetCrs) {
        return -worldMinX(targetCrs);
    }

    private double worldMinY(ImageryTileOptions.TargetCrs targetCrs) {
        return targetCrs == ImageryTileOptions.TargetCrs.EPSG_4326 ? -90.0 : -WEB_MERCATOR_LIMIT;
    }

    private double worldMaxY(ImageryTileOptions.TargetCrs targetCrs) {
        return -worldMinY(targetCrs);
    }

    private double worldHeight(ImageryTileOptions.TargetCrs targetCrs) {
        return worldMaxY(targetCrs) - worldMinY(targetCrs);
    }

    private long elapsedMillis(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    /** 读取逻辑栅格的一个窗口。所有来源先合成到同一个源像素坐标系，再交给重采样器。 */
    private static final class MosaicWindows implements AutoCloseable {
        private record Placed(Member member, Rectangle extent, int order) {}

        private final STRtree index = new STRtree();
        private final LinkedHashMap<Path, DirectWindowReader> readers =
                new LinkedHashMap<>(8, 0.75F, true);
        private final Member single;

        MosaicWindows(List<Member> members, RasterInspection grid) {
            single = members.size() == 1 ? members.getFirst() : null;
            double dx = grid.sourceBounds().getWidth() / grid.width();
            double dy = grid.sourceBounds().getHeight() / grid.height();
            for (int i = 0; i < members.size(); i++) {
                var member = members.get(i);
                var raster = member.raster();
                int x =
                        (int)
                                Math.round(
                                        (raster.sourceBounds().getMinX()
                                                        - grid.sourceBounds().getMinX())
                                                / dx);
                int y =
                        (int)
                                Math.round(
                                        (grid.sourceBounds().getMaxY()
                                                        - raster.sourceBounds().getMaxY())
                                                / dy);
                var extent = new Rectangle(x, y, raster.width(), raster.height());
                index.insert(
                        new Envelope(x, extent.getMaxX(), y, extent.getMaxY()),
                        new Placed(member, extent, i));
            }
            index.build();
        }

        private DirectWindowReader reader(Member member) throws IOException {
            Path path = member.source().path();
            var existing = readers.get(path);
            if (existing != null) {
                return existing;
            }
            if (readers.size() >= 8) {
                readers.pollFirstEntry().getValue().close();
            }
            var created = new DirectWindowReader(path, member.raster());
            readers.put(path, created);
            return created;
        }

        BufferedImage read(GridEnvelope2D region) throws IOException {
            if (single != null) {
                return reader(single).read(region, false);
            }
            var hits = new ArrayList<Placed>();
            for (Object item :
                    index.query(
                            new Envelope(region.x, region.getMaxX(), region.y, region.getMaxY()))) {
                hits.add((Placed) item);
            }
            hits.sort(Comparator.comparingInt(Placed::order));
            var image =
                    new BufferedImage(
                            region.width, region.height, BufferedImage.TYPE_4BYTE_ABGR_PRE);
            var graphics = image.createGraphics();
            try {
                for (var hit : hits) {
                    Rectangle clipped = hit.extent().intersection(region);
                    if (clipped.isEmpty()) {
                        continue;
                    }
                    var local =
                            new GridEnvelope2D(
                                    clipped.x - hit.extent().x,
                                    clipped.y - hit.extent().y,
                                    clipped.width,
                                    clipped.height);
                    var pixels = reader(hit.member()).read(local, true);
                    try {
                        graphics.drawImage(
                                pixels, clipped.x - region.x, clipped.y - region.y, null);
                    } finally {
                        pixels.flush();
                    }
                }
                return image;
            } finally {
                graphics.dispose();
            }
        }

        @Override
        public void close() throws IOException {
            IOException failure = null;
            for (var reader : readers.values()) {
                try {
                    reader.close();
                } catch (IOException ex) {
                    if (failure == null) {
                        failure = ex;
                    } else {
                        failure.addSuppressed(ex);
                    }
                }
            }
            if (failure != null) {
                throw failure;
            }
        }
    }

    /** 源区域读取，同时把源 NoData、独立 mask 和 alpha 归一为透明像素。 */
    private static final class DirectWindowReader implements AutoCloseable {
        private final ImageInputStream input;
        private final ImageReader reader;
        private final ImageInputStream maskInput;
        private final ImageReader maskReader;
        private final int maskIndex;
        private final Double noData;

        private DirectWindowReader(Path source, RasterInspection inspection) throws IOException {
            ImageInputStream createdInput =
                    new javax.imageio.stream.FileImageInputStream(source.toFile());
            ImageReader createdReader = null;
            ImageInputStream createdMaskInput = null;
            ImageReader createdMaskReader = null;
            try {
                createdReader = new TIFFImageReaderSpi().createReaderInstance();
                createdReader.setInput(createdInput, false, false);
                if (createdReader.getWidth(0) != inspection.width()
                        || createdReader.getHeight(0) != inspection.height()) {
                    throw new IOException("GeoTIFF 窗口读取器尺寸与元数据不一致: " + source);
                }
                createdReader.getNumImages(true);
                var layout = ((TIFFStreamMetadata) createdReader.getStreamMetadata()).dtLayout;
                int index = 0;
                if (layout.getNumInternalMasks() > 0 || inspection.maskPath() != null) {
                    Path maskPath =
                            layout.getNumInternalMasks() > 0 ? source : inspection.maskPath();
                    index =
                            layout.getNumInternalMasks() > 0
                                    ? layout.getInternalMaskImageIndex(0)
                                    : 0;
                    createdMaskInput =
                            new javax.imageio.stream.FileImageInputStream(maskPath.toFile());
                    createdMaskReader = new TIFFImageReaderSpi().createReaderInstance();
                    createdMaskReader.setInput(createdMaskInput, false, false);
                    if (createdMaskReader.getWidth(index) != inspection.width()
                            || createdMaskReader.getHeight(index) != inspection.height()
                            || createdMaskReader
                                            .getRawImageType(index)
                                            .getSampleModel()
                                            .getNumBands()
                                    != 1) {
                        throw new IOException("独立 mask 必须为与影像尺寸一致的单波段图像");
                    }
                }
                this.input = createdInput;
                this.reader = createdReader;
                this.maskInput = createdMaskInput;
                this.maskReader = createdMaskReader;
                this.maskIndex = index;
                this.noData = inspection.noData();
            } catch (Exception ex) {
                if (createdMaskReader != null) {
                    createdMaskReader.dispose();
                }
                if (createdMaskInput != null) {
                    createdMaskInput.close();
                }
                if (createdReader != null) {
                    createdReader.dispose();
                }
                createdInput.close();
                throw new IOException("初始化 GeoTIFF 窗口读取器失败: " + source, ex);
            }
        }

        private BufferedImage read(GridEnvelope2D region, boolean compositing) throws IOException {
            Rectangle rectangle = new Rectangle(region.x, region.y, region.width, region.height);
            ImageReadParam parameters = reader.getDefaultReadParam();
            parameters.setSourceRegion(rectangle);
            BufferedImage image = reader.read(0, parameters);
            if (image == null) {
                throw new IOException("GeoTIFF ImageReader 返回空窗口: " + region);
            }
            // 合成画布已有透明通道，可直接绘制无需有效性转换的 RGB 窗口。
            var color = image.getColorModel();
            if (compositing
                    && maskReader == null
                    && noData == null
                    && !color.hasAlpha()
                    && color.getColorSpace().isCS_sRGB()
                    && image.getRaster().getTransferType() == DataBuffer.TYPE_BYTE) {
                return image;
            }
            BufferedImage mask = null;
            try {
                if (maskReader != null) {
                    ImageReadParam maskParameters = maskReader.getDefaultReadParam();
                    maskParameters.setSourceRegion(rectangle);
                    mask = maskReader.read(maskIndex, maskParameters);
                    if (mask == null
                            || mask.getWidth() != image.getWidth()
                            || mask.getHeight() != image.getHeight()) {
                        throw new IOException("独立 mask 的窗口与影像窗口不一致");
                    }
                }
                return validRgba(image, mask, noData);
            } finally {
                image.flush();
                if (mask != null) {
                    mask.flush();
                }
            }
        }

        private static BufferedImage validRgba(
                BufferedImage image, BufferedImage mask, Double noData) {
            int width = image.getWidth(), height = image.getHeight();
            // 颜色与重采样生成的 alpha 统一使用字节波段，避免合并时混用整型与字节型数组。
            BufferedImage rgba =
                    new BufferedImage(width, height, BufferedImage.TYPE_4BYTE_ABGR_PRE);
            var raster = image.getRaster();
            boolean testSamples =
                    noData != null
                            || raster.getDataBuffer().getDataType() == DataBuffer.TYPE_FLOAT
                            || raster.getDataBuffer().getDataType() == DataBuffer.TYPE_DOUBLE;
            if (mask == null && !testSamples) {
                Graphics2D graphics = rgba.createGraphics();
                try {
                    graphics.drawImage(image, 0, 0, null);
                } finally {
                    graphics.dispose();
                }
                return rgba;
            }
            var alpha = image.getAlphaRaster();
            int bands = raster.getNumBands() - (alpha == null ? 0 : 1);
            double[][] samples = testSamples ? new double[bands][width] : null;
            double[] maskValues = mask == null ? null : new double[width];
            for (int y = 0; y < height; y++) {
                int[] colors = image.getRGB(0, y, width, 1, null, 0, width);
                if (mask != null) {
                    mask.getRaster().getSamples(0, y, width, 1, 0, maskValues);
                }
                if (testSamples) {
                    for (int band = 0; band < bands; band++) {
                        raster.getSamples(0, y, width, 1, band, samples[band]);
                    }
                }
                for (int x = 0; x < width; x++) {
                    boolean valid =
                            maskValues == null
                                    || (Double.isFinite(maskValues[x]) && maskValues[x] > 0);
                    if (valid && testSamples) {
                        valid = false;
                        for (int band = 0; band < bands; band++) {
                            double value = samples[band][x];
                            if (Double.isFinite(value) && (noData == null || value != noData)) {
                                valid = true;
                                break;
                            }
                        }
                    }
                    if (!valid) {
                        colors[x] = 0;
                    }
                }
                rgba.setRGB(0, y, width, 1, colors, 0, width);
            }
            return rgba;
        }

        @Override
        public void close() throws IOException {
            try {
                if (maskReader != null) {
                    maskReader.dispose();
                }
                if (maskInput != null) {
                    maskInput.close();
                }
            } finally {
                reader.dispose();
                input.close();
            }
        }
    }

    public record PreparedRaster(
            List<PreparedPart> parts,
            ReferencedEnvelope bounds,
            int sourceWidth,
            int sourceHeight,
            boolean optimized,
            boolean cacheHit,
            boolean singleSource) {

        public PreparedRaster {
            parts = List.copyOf(parts);
            if (parts.isEmpty()) {
                throw new IllegalArgumentException("预处理影像分块不能为空");
            }
        }

        /**
         * 将单个源栅格文件（Path source）直接映射到指定的地理范围（ReferencedEnvelope bounds）和像素尺寸（width, height）
         * @param source 源栅格文件
         * @param bounds 地理范围
         * @param width 像素尺寸宽度
         * @param height 像素尺寸高度
         * @return 构造好的栅格信息
         */
        public static PreparedRaster direct(
                Path source, ReferencedEnvelope bounds, int width, int height) {
            return new PreparedRaster(
                    List.of(new PreparedPart(source, bounds, 0, width, height, 0)),
                    bounds,
                    width,
                    height,
                    false,
                    false,
                    true);
        }
    }

    public record PreparedPart(
            Path path,
            ReferencedEnvelope bounds,
            int order,
            int width,
            int height,
            int overviewCount) {}

    private record RasterInspection(
            int width,
            int height,
            CoordinateReferenceSystem sourceCrs,
            CoordinateReferenceSystem targetCrs,
            ReferencedEnvelope sourceBounds,
            ReferencedEnvelope targetBounds,
            GridGeometry2D sourceGrid,
            boolean northUp,
            int blockWidth,
            int blockHeight,
            Double noData,
            Path maskPath) {}

    private record ReadPlan(GridGeometry2D globalTargetGrid, List<ReadWindow> windows) {}

    private record ReadWindow(
            GridEnvelope2D sourceCore,
            GridEnvelope2D sourceRead,
            GridGeometry2D targetGrid,
            ReferencedEnvelope targetBounds,
            int sequence,
            int total) {}

    private record ReadWindowSeed(
            GridEnvelope2D sourceCore,
            GridEnvelope2D sourceRead,
            GridGeometry2D targetGrid,
            ReferencedEnvelope targetBounds) {}
}
