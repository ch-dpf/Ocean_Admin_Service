package org.ocean.admin.gis.service;

import it.geosolutions.imageioimpl.plugins.tiff.TIFFImageReaderSpi;
import it.geosolutions.imageioimpl.plugins.tiff.TIFFStreamMetadata;
import lombok.RequiredArgsConstructor;
import org.geotools.api.referencing.crs.CoordinateReferenceSystem;
import org.geotools.api.referencing.crs.GeographicCRS;
import org.geotools.api.referencing.crs.ProjectedCRS;
import org.geotools.api.referencing.cs.AxisDirection;
import org.geotools.api.referencing.datum.PixelInCell;
import org.geotools.api.referencing.operation.ConcatenatedOperation;
import org.geotools.api.referencing.operation.CoordinateOperation;
import org.geotools.api.referencing.operation.MathTransform;
import org.geotools.gce.geotiff.GeoTiffReader;
import org.geotools.geometry.jts.JTS;
import org.geotools.measure.Units;
import org.geotools.metadata.iso.quality.PositionalAccuracyImpl;
import org.geotools.referencing.CRS;
import org.geotools.referencing.crs.DefaultGeographicCRS;
import org.geotools.referencing.operation.transform.AffineTransform2D;
import org.geotools.referencing.operation.transform.ConcatenatedTransform;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.geom.util.AffineTransformation;
import org.locationtech.jts.io.WKTWriter;
import org.ocean.admin.gis.entity.GisFileSpatialMetadata;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.ocean.admin.gis.imagery.ImageryTileOptions;
import org.ocean.admin.gis.processing.config.GisProcessingProperties;
import org.ocean.admin.gis.terrain.engine.TerrainOptions;
import org.ocean.admin.gis.util.RasterFootprintBuilder;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.FileImageInputStream;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.awt.image.DataBuffer;
import java.awt.image.Raster;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/** 仅使用现有 Java TIFF 解码器提取源参考、米制分辨率及有效像元覆盖区。 */
@Component
@RequiredArgsConstructor
public class RasterSpatialMetadataExtractor {
    private static final double MAX_MERCATOR_LATITUDE = 85.0511287798066;
    private static final double WORLD_METERS = ImageryTileOptions.WEB_MERCATOR_WORLD_SPAN;
    private static final long WINDOW_CACHE_BYTES = 64 * 1024 * 1024;
    private static final GeometryFactory GEOMETRIES = new GeometryFactory(new PrecisionModel(), 4326);
    private final ObjectMapper objectMapper;
    private final GisProcessingProperties properties;

    public void extract(Path path, GisFileSpatialMetadata metadata, boolean terrain, Runnable heartbeat,
            Consumer<ProgressStage> progress) throws Exception {
        GeoTiffReader reader = new GeoTiffReader(path.toFile());
        try {
            if (reader.getMetadata() == null || !reader.getMetadata().hasGeoKey()) throw failure("MISSING_CRS", "GeoTIFF 缺少源坐标系定义");
            if (reader.getGroundControlPoints() != null) throw failure("UNSUPPORTED_GEOREFERENCING", "暂不支持仅由地面控制点定位的栅格");
            CoordinateReferenceSystem source = reader.getCoordinateReferenceSystem();
            if (source == null) throw failure("MISSING_CRS", "GeoTIFF 缺少源坐标系");
            var grid = reader.getOriginalGridRange();
            if (grid == null || grid.getSpan(0) < 1 || grid.getSpan(1) < 1) throw failure("INVALID_RASTER", "GeoTIFF 栅格尺寸无效");
            int width = grid.getSpan(0), height = grid.getSpan(1);
            double left = grid.getLow(0), top = grid.getLow(1);
            MathTransform gridToSource = reader.getOriginalGridToWorld(PixelInCell.CELL_CORNER);
            GeographicCRS geographic = (GeographicCRS) CRS.decode("EPSG:4326", true);
            CoordinateOperation operation;
            try {
                // 优先使用已知基准转换，并检查是否只能生成省略基准参数的近似操作。
                operation = CRS.getCoordinateOperationFactory(true).createOperation(source, geographic);
            } catch (org.geotools.api.referencing.FactoryException ex) {
                throw failure("UNSUPPORTED_CRS_TRANSFORM", "无法建立源坐标系到展示坐标系的转换: " + ex.getMessage());
            }
            MathTransform toGeographic = operation.getMathTransform();
            boolean omitted = datumShiftOmitted(operation);
            if (omitted) {
                // GDAL/PROJ 的展示近似保留地理经纬度；不能使用宽松模式隐含的椭球形状转换。
                var horizontal = CRS.getHorizontalCRS(source);
                GeographicCRS base;
                if (horizontal instanceof ProjectedCRS projected) base = projected.getBaseCRS();
                else if (horizontal instanceof GeographicCRS geographicSource) base = geographicSource;
                else throw failure("UNSUPPORTED_CRS_TRANSFORM", "无法获取用于展示近似的源地理坐标系");
                GeographicCRS normalized = new DefaultGeographicCRS("Source geographic coordinates",
                        base.getDatum(), geographic.getCoordinateSystem());
                toGeographic = CRS.findMathTransform(source, normalized, false);
                var meridian = base.getDatum().getPrimeMeridian();
                double longitudeOffset = meridian.getAngularUnit().getConverterTo(Units.DEGREE_ANGLE)
                        .convert(meridian.getGreenwichLongitude());
                toGeographic = ConcatenatedTransform.create(toGeographic,
                        new AffineTransform2D(1, 0, 0, 1, longitudeOffset, 0));
            }
            MathTransform toMeters = ConcatenatedTransform.create(toGeographic,
                    CRS.findMathTransform(geographic, CRS.decode("EPSG:3857", true), false));
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("coordinateTransform", Map.of("purpose", "DISPLAY", "targetCrs", "EPSG:4326",
                    "datumShiftOmitted", omitted, "operation", omitted ? "GEOGRAPHIC_BALLPARK" : operation.getName().getCode(),
                    "accuracy", omitted ? "UNKNOWN" : "OPERATION_DEFINED"));
            if (omitted) extra.put("coordinateTransformWarning", "源基准缺少转换参数，展示坐标未施加基准偏移，不适用于精确定位分析");
            Double noData = reader.getMetadata().hasNoData() ? reader.getMetadata().getNoData() : null;
            if (noData != null) extra.put("noData", Double.isFinite(noData) ? noData : noData.toString());
            progress.accept(ProgressStage.determinate("METADATA_READING", "空间参考信息读取完成", 1, 1, ProgressUnit.OPERATION));
            var coverage = readFootprint(path, reader, width, height, noData, heartbeat, extra, progress);
            Geometry footprint;
            while (true) {
                heartbeat.run();
                progress.accept(ProgressStage.determinate("FOOTPRINT_BUILDING", "构建栅格外轮廓", 0, 1, ProgressUnit.OPERATION));
                try {
                    Geometry pixels = coverage.buildGeometry(heartbeat);
                    pixels = clipGeographicPixelEdges(pixels, source, gridToSource, left, top, extra);
                    progress.accept(ProgressStage.determinate("FOOTPRINT_BUILDING", "栅格外轮廓已构建", 1, 1, ProgressUnit.OPERATION));
                    footprint = pixels.isEmpty() ? pixels : RasterFootprintBuilder.toGeographic(pixels, gridToSource, toGeographic,
                            left, top, width, height, properties.getMetadataMaxCoordinates(), heartbeat, progress);
                    break;
                } catch (RasterFootprintBuilder.FootprintException ex) {
                    if (!coverage.coarsenAfterLimit(ex, heartbeat)) throw ex;
                }
            }
            progress.accept(ProgressStage.determinate("SPATIAL_CALCULATING", "计算分辨率与推荐层级", 0, 1, ProgressUnit.OPERATION));
            metadata.setDataKind("RASTER");
            metadata.setExtentKind("RASTER_FOOTPRINT");
            metadata.setGeographicExtent(footprint.isEmpty() ? null : new WKTWriter().write(footprint));
            try { metadata.setSourceCrsCode(CRS.lookupIdentifier(source, true)); }
            catch (Exception ignored) { /* 源 CRS 的完整 WKT 仍会保存。 */ }
            metadata.setSourceCrsWkt(source.toWKT());
            metadata.setSourceUnit(source.getCoordinateSystem().getAxis(0).getUnit().toString());
            metadata.setResolutionUnit("m");
            metadata.setRasterWidth(width);
            metadata.setRasterHeight(height);
            metadata.setBandCount(reader.getImageLayout().getSampleModel(null).getNumBands());
            var envelope = reader.getOriginalEnvelope();
            metadata.setSourceExtent(objectMapper.writeValueAsString(Map.of(
                    "lowerCorner", new double[]{envelope.getMinimum(0), envelope.getMinimum(1)},
                    "upperCorner", new double[]{envelope.getMaximum(0), envelope.getMaximum(1)})));
            Resolution resolution = calculateResolution(gridToSource, toGeographic, toMeters, footprint, left, top, width, height);
            NominalResolution nominal = calculateNominalRasterResolution(
                    source, gridToSource, toGeographic, left, top, width, height);
            double resolutionX = nominal == null ? resolution.x : nominal.x();
            double resolutionY = nominal == null ? resolution.y : nominal.y();
            metadata.setResolutionX(Double.isFinite(resolutionX) && resolutionX > 0 ? resolutionX : null);
            metadata.setResolutionY(Double.isFinite(resolutionY) && resolutionY > 0 ? resolutionY : null);
            extra.put("resolutionCrs", "EPSG:3857");
            extra.put("resolutionMethod", nominal == null
                    ? "MAX_REPRESENTATIVE_PIXEL_SPACING_IN_VALID_MERCATOR_DOMAIN" : nominal.method());
            extra.put("resolutionSampleCount", resolution.samples);
            if (resolution.samples > 0 && nominal != null) {
                extra.put("maxRepresentativeProjectedResolutionXMeters", resolution.x);
                extra.put("maxRepresentativeProjectedResolutionYMeters", resolution.y);
            }
            if (metadata.getResolutionX() == null || metadata.getResolutionY() == null) {
                extra.put("resolutionUnavailableReason", "OUTSIDE_WEB_MERCATOR_OR_INVALID_RESOLUTION");
            }
            boolean sampled = coverage.step() > 1;
            extra.put("footprintMethod", sampled ? "OUTER_BLOCK_BOUNDARY" : "OUTER_PIXEL_BOUNDARY");
            extra.put("footprintCoordinates", footprint.getNumPoints());
            extra.put("geometrySimplified", sampled);
            if (sampled) extra.put("footprintSampleStep", coverage.step());
            if (coverage.validPixel() != null) {
                Coordinate pixel = coverage.validPixel();
                double[] point = transform(toGeographic, transform(gridToSource, new double[]{left + pixel.x, top + pixel.y}));
                double longitude = point[0] - 360 * Math.floor((point[0] + 180) / 360);
                extra.put("validPixelPoint", new double[]{longitude, Math.clamp(point[1], -90, 90)});
            }
            if (terrain) calculateTerrainZoom(metadata, reader, source, width);
            else calculateImageryZoom(metadata, resolution, nominal);
            metadata.setExtraMetadata(objectMapper.writeValueAsString(extra));
            progress.accept(ProgressStage.determinate("SPATIAL_CALCULATING", "分辨率与推荐层级计算完成", 1, 1, ProgressUnit.OPERATION));
        } finally {
            reader.dispose();
        }
    }

    /** 组合转换中的任一步省略基准偏移，都必须在展示元数据中说明。 */
    private static boolean datumShiftOmitted(CoordinateOperation operation) {
        if (operation.getCoordinateOperationAccuracy().contains(PositionalAccuracyImpl.DATUM_SHIFT_OMITTED)) return true;
        if (operation instanceof ConcatenatedOperation concatenated) {
            for (CoordinateOperation step : concatenated.getOperations()) {
                if (datumShiftOmitted(step)) return true;
            }
        }
        return false;
    }

    /** 极点格点的像元外沿可超出半个像元；仅裁剪这部分物理覆盖，不接受任意越界定位。 */
    private Geometry clipGeographicPixelEdges(Geometry pixels, CoordinateReferenceSystem source,
            MathTransform gridToSource, double left, double top, Map<String, Object> extra) throws Exception {
        if (pixels.isEmpty() || !(source instanceof GeographicCRS)) return pixels;
        var axes = source.getCoordinateSystem();
        int latitudeAxis = -1;
        for (int index = 0; index < axes.getDimension(); index++) {
            var direction = axes.getAxis(index).getDirection();
            if (AxisDirection.NORTH.equals(direction) || AxisDirection.SOUTH.equals(direction)) latitudeAxis = index;
        }
        if (latitudeAxis < 0 || latitudeAxis > 1) throw failure("UNSUPPORTED_CRS", "地理坐标系没有明确的二维纬度轴");
        var degrees = axes.getAxis(latitudeAxis).getUnit().getConverterToAny(Units.DEGREE_ANGLE);
        Geometry absolutePixels = AffineTransformation.translationInstance(left, top).transform(pixels);
        Geometry sourcePixels = JTS.transform(absolutePixels, gridToSource);
        Envelope bounds = sourcePixels.getEnvelopeInternal();
        double minimum = latitudeAxis == 0 ? bounds.getMinX() : bounds.getMinY();
        double maximum = latitudeAxis == 0 ? bounds.getMaxX() : bounds.getMaxY();
        double low = degrees.convert(minimum), high = degrees.convert(maximum);
        if (low >= -90 && high <= 90) return pixels;
        double[] origin = transform(gridToSource, new double[]{left, top});
        double[] xNeighbor = transform(gridToSource, new double[]{left + 1, top});
        double[] yNeighbor = transform(gridToSource, new double[]{left, top + 1});
        double halfPixel = (Math.abs(degrees.convert(xNeighbor[latitudeAxis]) - degrees.convert(origin[latitudeAxis]))
                + Math.abs(degrees.convert(yNeighbor[latitudeAxis]) - degrees.convert(origin[latitudeAxis]))) / 2;
        if (!Double.isFinite(low) || !Double.isFinite(high) || !Double.isFinite(halfPixel)
                || low < -90 - halfPixel - 1e-6 || high > 90 + halfPixel + 1e-6
                || high <= -90 || low >= 90) {
            throw failure("INVALID_EXTENT", "栅格纬度定位超出地球有效范围，且不能由半像元边界解释");
        }
        double clippedLow = degrees.inverse().convert(Math.max(-90, low));
        double clippedHigh = degrees.inverse().convert(Math.min(90, high));
        Envelope domain = latitudeAxis == 0
                ? new Envelope(clippedLow, clippedHigh, bounds.getMinY(), bounds.getMaxY())
                : new Envelope(bounds.getMinX(), bounds.getMaxX(), clippedLow, clippedHigh);
        Geometry clipped = sourcePixels.intersection(GEOMETRIES.toGeometry(domain));
        Geometry gridPixels = JTS.transform(clipped, gridToSource.inverse());
        extra.put("geographicBoundaryClipped", true);
        extra.put("boundaryClipReason", "PIXEL_EDGE_OVER_POLE");
        return AffineTransformation.translationInstance(-left, -top).transform(gridPixels);
    }

    private RasterFootprintBuilder.Coverage readFootprint(Path path, GeoTiffReader geoReader, int width, int height,
            Double noData, Runnable heartbeat, Map<String, Object> extra,
            Consumer<ProgressStage> progress) throws Exception {
        try (var input = new FileImageInputStream(path.toFile())) {
            ImageReader reader = new TIFFImageReaderSpi().createReaderInstance();
            MaskReader mask = null;
            try {
                reader.setInput(input, false, false);
                reader.getNumImages(true);
                var layout = ((TIFFStreamMetadata) reader.getStreamMetadata()).dtLayout;
                if (layout.getNumInternalMasks() > 0) mask = openMask(path, layout.getInternalMaskImageIndex(0), width, height);
                else if (geoReader.getMaskOverviewProvider().hasExternalMasks()) {
                    Path maskPath = Path.of(geoReader.getMaskOverviewProvider().getMaskURL().toURI());
                    mask = openMask(maskPath, 0, width, height);
                }
                var type = reader.getRawImageType(0);
                boolean alpha = type.getColorModel().hasAlpha();
                int dataType = type.getSampleModel().getDataType();
                boolean testSamples = noData != null || dataType == DataBuffer.TYPE_FLOAT || dataType == DataBuffer.TYPE_DOUBLE;
                extra.put("alphaMask", alpha);
                extra.put("separateMask", mask != null);
                extra.put("validityRule", "MASK_AND_ALPHA_AND_ANY_VALID_DATA_BAND");
                var coverage = new RasterFootprintBuilder.Coverage(width, height, properties.getMetadataMaxBoundarySegments());
                if (!alpha && mask == null && !testSamples) {
                    extra.put("validPixelCount", (long) width * height);
                    coverage.markAllValid();
                    return coverage;
                }
                var probe = new RasterProbe(reader, mask, width, height, noData, testSamples,
                        properties.getMetadataMaxWindowPixels(), heartbeat, progress);
                coverage.traceExterior(probe::findValidPixel, heartbeat);
                if (coverage.validPixel() == null) extra.put("validPixelCount", 0L);
                return coverage;
            } finally {
                if (mask != null) mask.close();
                reader.dispose();
            }
        }
    }

    /** 在外围探查触及的窗口按需解码，网格中找到首个有效像元即可停止读取。 */
    private static final class RasterProbe {
        private final ImageReader reader;
        private final MaskReader mask;
        private final int width, height, windowWidth, windowHeight, cacheLimit;
        private final Double noData;
        private final boolean testSamples;
        private final Runnable heartbeat;
        private final Consumer<ProgressStage> progress;
        private final LinkedHashMap<Long, Window> cache = new LinkedHashMap<>(16, 0.75f, true);
        private long reads;

        RasterProbe(ImageReader reader, MaskReader mask, int width, int height, Double noData, boolean testSamples,
                int maximumPixels, Runnable heartbeat, Consumer<ProgressStage> progress) throws IOException {
            this.reader = reader;
            this.mask = mask;
            this.width = width;
            this.height = height;
            this.noData = noData;
            this.testSamples = testSamples;
            this.heartbeat = heartbeat;
            this.progress = progress;
            long bytesPerPixel = Arrays.stream(reader.getRawImageType(0).getSampleModel().getSampleSize())
                    .mapToLong(bits -> (bits + 7L) / 8).sum() + (mask == null ? 0 : 8);
            long pixelLimit = Math.min(maximumPixels, WINDOW_CACHE_BYTES / bytesPerPixel);
            windowWidth = (int) Math.min(pixelLimit, Math.min(reader.getTileWidth(0), 256));
            windowHeight = (int) Math.min(pixelLimit / windowWidth, Math.min(reader.getTileHeight(0), 256));
            cacheLimit = (int) Math.clamp(WINDOW_CACHE_BYTES / (bytesPerPixel * windowWidth * windowHeight), 1, 256);
        }

        Coordinate findValidPixel(int left, int top, int cellWidth, int cellHeight) throws IOException {
            int right = left + cellWidth, bottom = top + cellHeight;
            for (int y = top; y < bottom;) {
                int y0 = y - y % windowHeight;
                int y1 = (int) Math.min(bottom, (long) y0 + windowHeight);
                for (int x = left; x < right;) {
                    int x0 = x - x % windowWidth;
                    int x1 = (int) Math.min(right, (long) x0 + windowWidth);
                    Window window = windowAt(x0, y0);
                    for (int py = y; py < y1; py++) {
                        for (int px = x; px < x1; px++) {
                            if (window.valid(px - x0, py - y0, noData, testSamples)) {
                                return new Coordinate(px + 0.5, py + 0.5);
                            }
                        }
                    }
                    x = x1;
                }
                y = y1;
            }
            return null;
        }

        private Window windowAt(int x, int y) throws IOException {
            long key = (long) y * width + x;
            Window window = cache.get(key);
            if (window != null) return window;
            heartbeat.run();
            Rectangle region = new Rectangle(x, y, Math.min(windowWidth, width - x), Math.min(windowHeight, height - y));
            ImageReadParam parameter = reader.getDefaultReadParam();
            parameter.setSourceRegion(region);
            if (cache.size() == cacheLimit) cache.pollFirstEntry();
            BufferedImage image = reader.read(0, parameter);
            window = new Window(image.getRaster(), image.getAlphaRaster(), mask == null ? null : mask.read(region).getRaster());
            cache.put(key, window);
            progress.accept(ProgressStage.counting("RASTER_SCANNING", "探查栅格外边界", ++reads, ProgressUnit.BLOCK));
            return window;
        }
    }

    private record Window(Raster data, Raster alpha, Raster mask) {
        boolean valid(int x, int y, Double noData, boolean testSamples) {
            if (alpha != null && !positive(alpha.getSampleDouble(x, y, 0))) return false;
            if (mask != null && !positive(mask.getSampleDouble(x, y, 0))) return false;
            if (!testSamples) return true;
            int bands = data.getNumBands() - (alpha == null ? 0 : 1);
            for (int band = 0; band < bands; band++) {
                double value = data.getSampleDouble(x, y, band);
                if (Double.isFinite(value) && (noData == null || value != noData)) return true;
            }
            return false;
        }

        private static boolean positive(double value) {
            return Double.isFinite(value) && value > 0;
        }
    }

    private MaskReader openMask(Path path, int index, int width, int height) throws Exception {
        MaskReader mask = new MaskReader(path, index);
        try {
            if (mask.reader.getWidth(index) != width || mask.reader.getHeight(index) != height
                    || mask.reader.getRawImageType(index).getSampleModel().getNumBands() != 1) {
                throw failure("INVALID_MASK", "掩膜必须为与源栅格尺寸一致的单波段图像");
            }
            return mask;
        } catch (Exception error) { mask.close(); throw error; }
    }

    private Resolution calculateResolution(MathTransform gridToSource,
            MathTransform toGeographic, MathTransform toMeters, Geometry footprint,
            double left, double top, int width, int height) throws Exception {
        Resolution resolution = new Resolution();
        for (double fx : new double[]{0.1, 0.5, 0.9}) for (double fy : new double[]{0.1, 0.5, 0.9}) {
            sampleResolution(resolution, left + fx * width, top + fy * height, gridToSource, toGeographic, toMeters);
        }
        // 极区边缘可能完全避开九个采样点，使用与有效域相交部分的内部点补充采样。
        if (resolution.samples < 9) {
            Geometry domain = footprint.intersection(GEOMETRIES.toGeometry(new Envelope(-180, 180,
                    -MAX_MERCATOR_LATITUDE, MAX_MERCATOR_LATITUDE)));
            MathTransform toSource = toGeographic.inverse(), toGrid = gridToSource.inverse();
            for (int i = 0; i < domain.getNumGeometries(); i++) {
                Geometry part = domain.getGeometryN(i);
                if (part.isEmpty() || part.getDimension() != 2) continue;
                Coordinate point = part.getInteriorPoint().getCoordinate();
                for (int offset : new int[]{0, -1, 1}) {
                    double[] pixel;
                    try {
                        double[] p = transform(toSource, new double[]{point.x + offset * 360d, point.y});
                        pixel = transform(toGrid, p);
                    } catch (org.geotools.api.referencing.operation.TransformException outsideProjection) {
                        continue;
                    }
                    if (pixel[0] >= left && pixel[0] <= left + width && pixel[1] >= top && pixel[1] <= top + height) {
                        int previousSamples = resolution.samples;
                        sampleResolution(resolution, pixel[0], pixel[1], gridToSource, toGeographic, toMeters);
                        if (resolution.samples > previousSamples) break;
                    }
                }
            }
        }
        return resolution;
    }

    private void sampleResolution(Resolution result, double x, double y, MathTransform gridToSource,
            MathTransform toGeographic, MathTransform toMeters) throws Exception {
        double[] source = transform(gridToSource, new double[]{x, y});
        if (!insideMercator(transform(toGeographic, source))) return;
        double rx = axisSpacing(x, y, true, gridToSource, toGeographic, toMeters);
        double ry = axisSpacing(x, y, false, gridToSource, toGeographic, toMeters);
        if (Double.isFinite(rx) && rx > 0 && Double.isFinite(ry) && ry > 0) {
            result.x = Math.max(result.x, rx);
            result.y = Math.max(result.y, ry);
            result.samples++;
        }
    }

    private double axisSpacing(double x, double y, boolean horizontal, MathTransform gridToSource,
            MathTransform toGeographic, MathTransform toMeters) throws Exception {
        for (int attempt = 0; attempt < 32; attempt++) {
            double step = Math.scalb(attempt % 2 == 0 ? 1d : -1d, -(attempt / 2));
            double[] previous = transform(toMeters, transform(gridToSource, new double[]{x, y}));
            double dx = 0, dy = 0;
            boolean valid = true;
            for (int sample = 1; sample <= 4; sample++) {
                double offset = step * sample / 4;
                double[] source = transform(gridToSource, new double[]{x + (horizontal ? offset : 0), y + (horizontal ? 0 : offset)});
                if (!insideMercator(transform(toGeographic, source))) { valid = false; break; }
                double[] current = transform(toMeters, source);
                double deltaX = current[0] - previous[0];
                deltaX -= Math.rint(deltaX / WORLD_METERS) * WORLD_METERS;
                dx += deltaX;
                dy += current[1] - previous[1];
                previous = current;
            }
            if (valid) return Math.hypot(dx, dy) / Math.abs(step);
        }
        return Double.NaN;
    }

    private static boolean insideMercator(double[] point) {
        return Double.isFinite(point[0]) && Double.isFinite(point[1]) && Math.abs(point[1]) <= MAX_MERCATOR_LATITUDE;
    }

    private NominalResolution calculateNominalRasterResolution(
            CoordinateReferenceSystem source, MathTransform gridToSource,
            MathTransform toGeographic, double left, double top, int width, int height) throws Exception {
        double x = left + width / 2d;
        double y = top + height / 2d;
        double[] origin = transform(gridToSource, new double[]{x, y});
        double[] xNeighbor = transform(gridToSource, new double[]{x + 1d, y});
        double[] yNeighbor = transform(gridToSource, new double[]{x, y + 1d});
        Integer epsg;
        try {
            epsg = CRS.lookupEpsgCode(source, true);
        } catch (org.geotools.api.referencing.FactoryException ignored) {
            epsg = null;
        }
        if (Integer.valueOf(4326).equals(epsg)
                || CRS.equalsIgnoreMetadata(source, CRS.decode("EPSG:4326", true))) {
            origin = transform(toGeographic, origin);
            xNeighbor = transform(toGeographic, xNeighbor);
            yNeighbor = transform(toGeographic, yNeighbor);
            double resolutionX = angularSpacing(origin, xNeighbor)
                    * ImageryTileOptions.WEB_MERCATOR_METERS_PER_DEGREE;
            double resolutionY = angularSpacing(origin, yNeighbor)
                    * ImageryTileOptions.WEB_MERCATOR_METERS_PER_DEGREE;
            return new NominalResolution(resolutionX, resolutionY,
                    "SOURCE_PIXEL_SIZE_AT_WEB_MERCATOR_EQUATOR");
        }
        if (Integer.valueOf(3857).equals(epsg)
                || CRS.equalsIgnoreMetadata(source, CRS.decode("EPSG:3857", true))) {
            return new NominalResolution(Math.hypot(
                    xNeighbor[0] - origin[0], xNeighbor[1] - origin[1]), Math.hypot(
                    yNeighbor[0] - origin[0], yNeighbor[1] - origin[1]),
                    "SOURCE_PIXEL_SIZE_IN_EPSG_3857");
        }
        return null;
    }

    private double angularSpacing(double[] origin, double[] neighbor) {
        double longitude = neighbor[0] - origin[0];
        longitude -= Math.rint(longitude / 360d) * 360d;
        return Math.hypot(longitude, neighbor[1] - origin[1]);
    }

    private void calculateImageryZoom(GisFileSpatialMetadata metadata, Resolution resolution,
            NominalResolution nominal) {
        double representativeSpacing = Math.max(resolution.x, resolution.y);
        double spacing = nominal == null ? representativeSpacing : Math.max(nominal.x(), nominal.y());
        if (!Double.isFinite(spacing) || spacing <= 0) {
            metadata.setCalculationDetails(objectMapper.writeValueAsString(Map.of("reason", "OUTSIDE_WEB_MERCATOR_OR_INVALID_RESOLUTION")));
            return;
        }
        int nativeZoom = ImageryTileOptions.calculateNativeMaxZoom(spacing, WORLD_METERS, 256);
        int recommendedZoom = Math.clamp(nativeZoom, 0, 22);
        metadata.setTileMatrixSetId("WebMercatorQuad");
        metadata.setTileWidth(256);
        metadata.setTileHeight(256);
        metadata.setRecommendedMaxZoom(recommendedZoom);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("method", nominal == null
                ? "MAX_REPRESENTATIVE_PIXEL_SPACING_IN_EPSG_3857" : nominal.method());
        details.put("sourceNominalResolutionMeters", spacing);
        if (resolution.samples > 0 && Double.isFinite(representativeSpacing)) {
            details.put("maxRepresentativeProjectedSpacingMeters", representativeSpacing);
        }
        details.put("unconstrainedMaxZoom", nativeZoom);
        details.put("recommendedZoomResolutionMeters",
                WORLD_METERS / (256d * Math.scalb(1d, recommendedZoom)));
        details.put("rounding", "FLOOR_WITH_INTEGER_TOLERANCE");
        details.put("zoomBoundaryTolerance", ImageryTileOptions.ZOOM_BOUNDARY_TOLERANCE);
        details.put("systemMaxZoom", 22);
        metadata.setCalculationDetails(objectMapper.writeValueAsString(details));
    }

    private void calculateTerrainZoom(GisFileSpatialMetadata metadata, GeoTiffReader reader,
            CoordinateReferenceSystem source, int width) {
        var bounds = reader.getOriginalEnvelope();
        double pixelSizeMeters;
        try {
            if (CRS.equalsIgnoreMetadata(source, CRS.decode("EPSG:4326", true))) {
                double latitude = (bounds.getMinimum(1) + bounds.getMaximum(1)) / 2;
                double sin = Math.sin(Math.toRadians(latitude));
                double radius = 6378137d / Math.sqrt(1 - 0.0066943799901413165d * sin * sin);
                pixelSizeMeters = Math.toRadians(bounds.getSpan(0)) * radius / width;
            } else {
                String unit = source.getCoordinateSystem().getAxis(0).getUnit().toString();
                if (!Set.of("m", "metre", "meter").contains(unit)) {
                    metadata.setCalculationDetails(objectMapper.writeValueAsString(Map.of("reason", "TERRAIN_SOURCE_UNIT_NOT_SUPPORTED")));
                    return;
                }
                pixelSizeMeters = bounds.getSpan(0) / width;
            }
        } catch (org.geotools.api.referencing.FactoryException error) { throw new IllegalStateException(error); }
        metadata.setTileMatrixSetId("WorldCRS84Quad");
        metadata.setTileWidth(256);
        metadata.setTileHeight(256);
        metadata.setRecommendedMaxZoom(TerrainOptions.calculateRecommendedMaxZoom(pixelSizeMeters));
        metadata.setCalculationDetails(objectMapper.writeValueAsString(Map.of(
                "method", "MAGO_DEFAULT_AVAILABLE_DEPTH", "engine", "mago-3d-terrainer-1.14.2-release",
                "resolutionMeters", pixelSizeMeters, "includesFinalSubdivision", true, "systemMaxZoom", 22)));
    }

    private static double[] transform(MathTransform transform, double[] point) throws Exception {
        double[] result = new double[2];
        transform.transform(point, 0, result, 0, 1);
        return result;
    }

    private static final class Resolution { private double x, y; private int samples; }

    private record NominalResolution(double x, double y, String method) { }

    private static final class MaskReader implements AutoCloseable {
        private final FileImageInputStream input;
        private final ImageReader reader;
        private final int index;
        private MaskReader(Path path, int index) throws Exception {
            this.index = index;
            input = new FileImageInputStream(path.toFile());
            reader = new TIFFImageReaderSpi().createReaderInstance();
            reader.setInput(input, false, false);
        }
        private BufferedImage read(Rectangle region) throws IOException {
            ImageReadParam parameter = reader.getDefaultReadParam();
            parameter.setSourceRegion(region);
            return reader.read(index, parameter);
        }
        @Override public void close() throws Exception { try { reader.dispose(); } finally { input.close(); } }
    }

    private static ExtractionException failure(String code, String message) { return new ExtractionException(code, message); }
    public static final class ExtractionException extends IllegalArgumentException {
        private final String code;
        private ExtractionException(String code, String message) { super(message); this.code = code; }
        public String code() { return code; }
    }
}
