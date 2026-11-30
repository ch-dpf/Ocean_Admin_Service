/* SPDX-License-Identifier: MPL-2.0 */
package com.gaia3d.terrain.tile.generation;

import com.gaia3d.terrain.structure.GeographicExtension;
import com.gaia3d.terrain.tile.core.TileRange;
import com.gaia3d.terrain.tile.custom.AvailableTileSet;
import com.gaia3d.terrain.tile.elevation.TerrainElevationData;
import com.gaia3d.terrain.tile.elevation.TerrainElevationModeler;
import com.gaia3d.terrain.tile.layer.TerrainLayer;
import com.gaia3d.terrain.tile.raster.TerrainRasterReader;
import com.gaia3d.terrain.util.GeographicTerrainTileUtils;
import org.geotools.api.referencing.FactoryException;
import org.geotools.api.referencing.operation.TransformException;
import lombok.extern.slf4j.Slf4j;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferUShort;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

/** 为 DigitalEarth 的 osgEarth 2.8 TMS 高程源生成单通道 PNG16。 */
@Slf4j
public final class HeightmapTilesetGenerator implements TerrainTileGenerator {
    public static final int TILE_SIZE = 256;
    public static final int NO_DATA = 32769;
    private final TerrainTilingContext context;
    private final LinkedHashMap<TerrainElevationData, Long> rasterCache =
            new LinkedHashMap<>(16, 0.75F, true);
    private long cachedRasterBytes;
    private long rasterLoads;
    private long cacheHits;
    private long peakRasterBytes;
    private TerrainElevationModeler modeler;

    public HeightmapTilesetGenerator(TerrainTilingContext context) {
        this.context = context;
    }

    @Override
    public void generate() throws IOException, FactoryException, TransformException {
        Path output = Path.of(context.getOutputPath());
        int maximumDepth = Math.min(context.getMaximumTileDepth(), 22);
        if (maximumDepth < context.getMinimumTileDepth()) {
            throw new IllegalArgumentException("源数据推荐层级低于最小输出层级，请指定最大输出层级");
        }
        TerrainRasterPreprocessor preprocessor = new TerrainRasterPreprocessor(context);
        long totalTiles = 0;
        context.beginWork(
                "planning",
                "计算高程瓦片总量",
                maximumDepth - context.getMinimumTileDepth() + 1,
                "OPERATION");
        for (int depth = context.getMinimumTileDepth(); depth <= maximumDepth; depth++) {
            List<TileRange> ranges = new ArrayList<>();
            int rows = 1 << depth;
            for (var file : preprocessor.resolveRasterFilesForDepth(depth)) {
                context.checkCancelled();
                var metadata = new TerrainRasterReader(context).readMetadata(file.toPath());
                TileRange range = new TileRange();
                GeographicTerrainTileUtils.selectTileIndicesArray(
                        depth,
                        metadata.minLongitude(),
                        metadata.maxLongitude(),
                        metadata.minLatitude(),
                        metadata.maxLatitude(),
                        range,
                        false);
                range.setMinTileX(Math.max(0, range.getMinTileX()));
                range.setMaxTileX(Math.min(rows * 2 - 1, range.getMaxTileX()));
                range.setMinTileY(Math.max(0, range.getMinTileY()));
                range.setMaxTileY(Math.min(rows - 1, range.getMaxTileY()));
                ranges.add(range);
            }
            totalTiles = Math.addExact(totalTiles, TileRange.countUnion(ranges));
            context.advanceWork();
        }
        context.beginWork("generating", "生成 PNG16 高程瓦片", totalTiles, "TILE");
        TerrainLayer layer = new TerrainLayer(context.getObjectMapper());
        layer.setName(output.getFileName().toString());
        layer.setDescription("DigitalEarth PNG16 高程，Int16 米值以补码保存");
        layer.setFormat("heightmap-png16");
        layer.setTemplate("png");
        layer.setTiles(new String[] {"{z}/{x}/{y}.png"});
        boolean hasElevation = false;
        for (int depth = context.getMinimumTileDepth(); depth <= maximumDepth; depth++) {
            context.checkCancelled();
            long startedNanos = System.nanoTime();
            long tileCount = 0;
            rasterLoads = 0;
            cacheHits = 0;
            peakRasterBytes = 0;
            modeler = new TerrainElevationModeler(context);
            try {
                modeler.setTerrainElevationDataFiles(
                        preprocessor.resolveRasterFilesForDepth(depth));
                modeler.generateTerrainQuadTree(depth);
                GeographicExtension extent = modeler.getRootGeographicExtension();
                List<TerrainElevationData> sources =
                        modeler.collectTerrainElevationData(extent, new ArrayList<>());
                if (sources.isEmpty()) {
                    throw new IOException("没有可采样的高程栅格");
                }
                layer.setBounds(
                        new double[] {
                            extent.getMinLongitudeDeg(),
                            extent.getMinLatitudeDeg(),
                            extent.getMaxLongitudeDeg(),
                            extent.getMaxLatitudeDeg()
                        });

                // 使用每个源的范围，避免多个离散数据源间生成整片无效瓦片。
                int rows = 1 << depth;
                for (TerrainElevationData source : sources) {
                    GeographicExtension sourceExtent = source.getGeographicExtension();
                    TileRange range = new TileRange();
                    GeographicTerrainTileUtils.selectTileIndicesArray(
                            depth,
                            sourceExtent.getMinLongitudeDeg(),
                            sourceExtent.getMaxLongitudeDeg(),
                            sourceExtent.getMinLatitudeDeg(),
                            sourceExtent.getMaxLatitudeDeg(),
                            range,
                            false);
                    for (int x = Math.max(0, range.getMinTileX());
                            x <= Math.min(rows * 2 - 1, range.getMaxTileX());
                            x++) {
                        for (int y = Math.max(0, range.getMinTileY());
                                y <= Math.min(rows - 1, range.getMaxTileY());
                                y++) {
                            context.checkCancelled();
                            Path tile = output.resolve(depth + "/" + x + "/" + y + ".png");
                            if (Files.exists(tile)) {
                                continue;
                            }
                            hasElevation |= writeTile(depth, x, y, tile);
                            tileCount++;
                        }
                    }
                }
                log.info(
                        "[Heightmap][Depth {}] tiles={}, elapsedMs={}, rasterLoads={},"
                            + " cacheHits={}, peakRasterBytes={}",
                        depth,
                        tileCount,
                        (System.nanoTime() - startedNanos) / 1_000_000,
                        rasterLoads,
                        cacheHits,
                        peakRasterBytes);
            } finally {
                close();
            }
        }
        if (!hasElevation) {
            throw new IOException("输出范围内全部为 NoData，未生成有效高程");
        }
        layer.saveJsonFileCustom(output.toString(), "layer.json", new AvailableTileSet());
        layer.saveFinalJson(output, context);
    }

    private boolean writeTile(int depth, int x, int y, Path tile) throws IOException {
        GeographicExtension extent =
                GeographicTerrainTileUtils.getGeographicExtentOfTileLXY(
                        depth, x, y, null, "CRS84", false);
        List<TerrainElevationData> sources =
                modeler.collectTerrainElevationData(extent, new ArrayList<>());
        sources.sort(
                Comparator.comparingDouble(TerrainElevationData::getPixelArea)
                        .thenComparing(TerrainElevationData::getGeotiffFilePath));
        BufferedImage image =
                new BufferedImage(TILE_SIZE, TILE_SIZE, BufferedImage.TYPE_USHORT_GRAY);
        short[] pixels = ((DataBufferUShort) image.getRaster().getDataBuffer()).getData();
        Arrays.fill(pixels, (short) NO_DATA);
        int remaining = pixels.length;
        // 以全局整数网格计算节点位置，保证两侧对共享边界的计算完全一致。
        double step = 180D / ((1L << depth) * (TILE_SIZE - 1));
        // 按相同的源优先级填充尚未命中的像素，一次只需持有一个活动栅格块。
        for (TerrainElevationData source : sources) {
            if (remaining == 0) {
                break;
            }
            context.checkCancelled();
            try {
                prepareRaster(source);
                for (int row = 0; row < TILE_SIZE; row++) {
                    context.checkCancelled();
                    double latitude = -90D + ((long) (y + 1) * (TILE_SIZE - 1) - row) * step;
                    for (int column = 0; column < TILE_SIZE; column++) {
                        int index = row * TILE_SIZE + column;
                        if (pixels[index] != (short) NO_DATA) {
                            continue;
                        }
                        double longitude = -180D + ((long) x * (TILE_SIZE - 1) + column) * step;
                        double elevation = source.getHeightmapElevation(longitude, latitude);
                        if (!Double.isFinite(elevation)) {
                            continue;
                        }
                        // osgEarth 默认有效高程为 [-32000, 32000]，禁止截断或回绕。
                        if (elevation < -32000 || elevation > 32000) {
                            throw new IOException(
                                    "高程超出桌面 PNG16 有效范围 [-32000, 32000] 米: " + elevation);
                        }
                        pixels[index] = (short) (((int) Math.round(elevation)) & 0xffff);
                        remaining--;
                    }
                }
            } finally {
                // 超预算块只服务本次采样，不挤占后续瓦片的缓存。
                if (!rasterCache.containsKey(source)) {
                    source.deleteCoverage();
                }
            }
        }
        // 空瓦片也保留缺测标记，使局部数据的低层级祖先仍可访问。
        Files.createDirectories(tile.getParent());
        Path temporary = tile.resolveSibling(tile.getFileName() + ".tmp");
        try {
            if (!ImageIO.write(image, "PNG", temporary.toFile())) {
                throw new IOException("PNG 编码器不可用");
            }
            context.checkCancelled();
            Files.move(temporary, tile, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
        context.tileWritten();
        return remaining < pixels.length;
    }

    private void prepareRaster(TerrainElevationData source) throws IOException {
        if (rasterCache.get(source) != null) {
            cacheHits++;
            return;
        }
        long bytes = source.estimateRasterBytes();
        long budget = context.getRasterCacheBytes();
        // 在分配新块之前淘汰最久未用的块，避免多 DEM 任务随瓦片数量积累内存。
        while (!rasterCache.isEmpty() && bytes > budget - cachedRasterBytes) {
            var oldest = rasterCache.pollFirstEntry();
            cachedRasterBytes -= oldest.getValue();
            oldest.getKey().deleteCoverage();
        }
        if (!source.preloadRaster()) {
            throw new IOException("无法加载高程栅格: " + source.getGeotiffFilePath());
        }
        rasterLoads++;
        peakRasterBytes = Math.max(peakRasterBytes, cachedRasterBytes + bytes);
        if (bytes <= budget) {
            rasterCache.put(source, bytes);
            cachedRasterBytes += bytes;
        }
    }

    @Override
    public void close() {
        try {
            if (modeler != null) {
                modeler.deleteObjects();
            }
        } finally {
            modeler = null;
            rasterCache.clear();
            cachedRasterBytes = 0;
        }
    }
}
