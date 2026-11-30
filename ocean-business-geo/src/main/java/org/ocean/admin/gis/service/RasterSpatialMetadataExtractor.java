package org.ocean.admin.gis.service;

import lombok.RequiredArgsConstructor;
import org.geotools.api.referencing.crs.CoordinateReferenceSystem;
import org.geotools.api.referencing.crs.GeographicCRS;
import org.geotools.api.referencing.crs.ProjectedCRS;
import org.geotools.api.referencing.operation.ConcatenatedOperation;
import org.geotools.api.referencing.operation.CoordinateOperation;
import org.geotools.api.referencing.operation.MathTransform;
import org.geotools.measure.Units;
import org.geotools.metadata.iso.quality.PositionalAccuracyImpl;
import org.geotools.referencing.CRS;
import org.geotools.referencing.crs.DefaultGeographicCRS;
import org.geotools.referencing.operation.transform.AffineTransform2D;
import org.geotools.referencing.operation.transform.ConcatenatedTransform;
import org.ocean.admin.gis.entity.GisFileSpatialMetadata;
import org.ocean.admin.gis.imagery.ImageryTileOptions;
import org.ocean.admin.gis.terrain.engine.TerrainOptions;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.*;

/** 根据 GDAL 的栅格描述计算尺寸、分辨率和推荐层级。 */
@Component
@RequiredArgsConstructor
public class RasterSpatialMetadataExtractor {
    private static final double MAX_MERCATOR_LATITUDE = 85.0511287798066;
    private static final double WORLD_METERS = ImageryTileOptions.WEB_MERCATOR_WORLD_SPAN;
    private final ObjectMapper objectMapper;

    public void extract(JsonNode description, GisFileSpatialMetadata metadata, boolean terrain)
            throws Exception {
        JsonNode normalized = description.path("normalizedDataset");
        int width = normalized.path("size").path(0).asInt(0);
        int height = normalized.path("size").path(1).asInt(0);
        JsonNode bands = description.path("sourceDataset").path("bands");
        if (width < 1 || height < 1 || !bands.isArray() || bands.isEmpty()) {
            throw failure("INVALID_RASTER", "栅格尺寸或波段信息无效");
        }
        JsonNode grid = normalized.path("geoTransform");
        if (!grid.isArray() || grid.size() != 6) {
            throw failure("INVALID_GEOLOCATION", "标准栅格缺少仿射定位");
        }
        for (JsonNode coefficient : grid) {
            if (!coefficient.isNumber() || !Double.isFinite(coefficient.asDouble())) {
                throw failure("INVALID_GEOLOCATION", "标准栅格定位包含无效数值");
            }
        }
        String crs = description.path("normalizedCrs").asString(null);
        if (crs == null || crs.isBlank()) {
            throw failure("MISSING_CRS", "标准栅格缺少坐标系");
        }
        CoordinateReferenceSystem source =
                crs.startsWith("EPSG:") ? CRS.decode(crs, false) : CRS.parseWKT(crs);
        double x = grid.path(0).asDouble(),
                xColumn = grid.path(1).asDouble(),
                xRow = grid.path(2).asDouble();
        double y = grid.path(3).asDouble(),
                yColumn = grid.path(4).asDouble(),
                yRow = grid.path(5).asDouble();
        double determinant = xColumn * yRow - xRow * yColumn;
        if (!Double.isFinite(determinant) || determinant == 0) {
            throw failure("INVALID_GEOLOCATION", "标准栅格仿射定位不可逆");
        }
        boolean latitudeFirst = CRS.getAxisOrder(source) == CRS.AxisOrder.NORTH_EAST;
        double centerY = y + (yColumn * width + yRow * height) / 2;
        if (source instanceof GeographicCRS) {
            double halfGridHeight = (Math.abs(yColumn) * width + Math.abs(yRow) * height) / 2;
            var degrees =
                    source.getCoordinateSystem()
                            .getAxis(latitudeFirst ? 0 : 1)
                            .getUnit()
                            .getConverterToAny(Units.DEGREE_ANGLE);
            double minLatitude = degrees.convert(centerY - halfGridHeight);
            double maxLatitude = degrees.convert(centerY + halfGridHeight);
            // 允许栅格边缘跨越极点，拒绝网格整体落在有效纬度范围外的来源。
            if (!Double.isFinite(minLatitude)
                    || !Double.isFinite(maxLatitude)
                    || minLatitude >= 90
                    || maxLatitude <= -90) {
                throw failure("INVALID_EXTENT", "栅格纬度定位超出地球有效范围");
            }
        }
        // GeoTransform 采用 GDAL 的东西、南北轴序；转换前按源 CRS 的轴序构造网格变换。
        MathTransform gridToSource =
                latitudeFirst
                        ? new AffineTransform2D(yColumn, xColumn, yRow, xRow, y, x)
                        : new AffineTransform2D(xColumn, yColumn, xRow, yRow, x, y);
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
            if (horizontal instanceof ProjectedCRS projected) {
                base = projected.getBaseCRS();
            } else if (horizontal instanceof GeographicCRS geographicSource) {
                base = geographicSource;
            } else {
                throw failure("UNSUPPORTED_CRS_TRANSFORM", "无法获取用于展示近似的源地理坐标系");
            }
            GeographicCRS normalizedGeographic =
                    new DefaultGeographicCRS(
                            "Source geographic coordinates",
                            base.getDatum(),
                            geographic.getCoordinateSystem());
            toGeographic = CRS.findMathTransform(source, normalizedGeographic, false);
            var meridian = base.getDatum().getPrimeMeridian();
            double longitudeOffset =
                    meridian.getAngularUnit()
                            .getConverterTo(Units.DEGREE_ANGLE)
                            .convert(meridian.getGreenwichLongitude());
            toGeographic =
                    ConcatenatedTransform.create(
                            toGeographic, new AffineTransform2D(1, 0, 0, 1, longitudeOffset, 0));
        }
        MathTransform toMeters =
                ConcatenatedTransform.create(
                        toGeographic,
                        CRS.findMathTransform(geographic, CRS.decode("EPSG:3857", true), false));
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put(
                "coordinateTransform",
                Map.of(
                        "purpose",
                        "DISPLAY",
                        "targetCrs",
                        "EPSG:4326",
                        "datumShiftOmitted",
                        omitted,
                        "operation",
                        omitted ? "GEOGRAPHIC_BALLPARK" : operation.getName().getCode(),
                        "accuracy",
                        omitted ? "UNKNOWN" : "OPERATION_DEFINED"));
        if (omitted) {
            extra.put("coordinateTransformWarning", "源基准缺少转换参数，展示坐标未施加基准偏移，不适用于精确定位分析");
        }
        JsonNode noData = normalized.path("bands").path(0).path("noDataValue");
        if (noData.isNumber()) {
            double value = noData.asDouble();
            extra.put("noData", Double.isFinite(value) ? value : Double.toString(value));
        } else if (noData.isString()) {
            extra.put("noData", noData.asText());
        }
        metadata.setDataKind("RASTER");
        metadata.setExtentKind("RASTER_FOOTPRINT");
        metadata.setResolutionUnit("m");
        metadata.setRasterWidth(width);
        metadata.setRasterHeight(height);
        metadata.setBandCount(bands.size());
        Resolution resolution =
                calculateResolution(gridToSource, toGeographic, toMeters, width, height);
        NominalResolution nominal =
                calculateNominalRasterResolution(source, gridToSource, toGeographic, width, height);
        double resolutionX = nominal == null ? resolution.x : nominal.x();
        double resolutionY = nominal == null ? resolution.y : nominal.y();
        metadata.setResolutionX(
                Double.isFinite(resolutionX) && resolutionX > 0 ? resolutionX : null);
        metadata.setResolutionY(
                Double.isFinite(resolutionY) && resolutionY > 0 ? resolutionY : null);
        extra.put("resolutionCrs", "EPSG:3857");
        extra.put(
                "resolutionMethod",
                nominal == null ? "MAX_GRID_SAMPLE_SPACING_IN_EPSG_3857" : nominal.method());
        extra.put("resolutionSampleCount", resolution.samples);
        if (resolution.samples > 0 && nominal != null) {
            extra.put("maxRepresentativeProjectedResolutionXMeters", resolution.x);
            extra.put("maxRepresentativeProjectedResolutionYMeters", resolution.y);
        }
        if (metadata.getResolutionX() == null || metadata.getResolutionY() == null) {
            extra.put("resolutionUnavailableReason", "OUTSIDE_WEB_MERCATOR_OR_INVALID_RESOLUTION");
        }
        if (terrain) {
            double sourceWidth = Math.abs(xColumn) * width + Math.abs(xRow) * height;
            calculateTerrainZoom(metadata, source, width, sourceWidth, centerY);
        } else {
            calculateImageryZoom(metadata, resolution, nominal);
        }
        metadata.setExtraMetadata(objectMapper.writeValueAsString(extra));
    }

    /** 组合转换中的任一步省略基准偏移，都必须在展示元数据中说明。 */
    private static boolean datumShiftOmitted(CoordinateOperation operation) {
        if (operation
                .getCoordinateOperationAccuracy()
                .contains(PositionalAccuracyImpl.DATUM_SHIFT_OMITTED)) {
            return true;
        }
        if (operation instanceof ConcatenatedOperation concatenated) {
            for (CoordinateOperation step : concatenated.getOperations()) {
                if (datumShiftOmitted(step)) {
                    return true;
                }
            }
        }
        return false;
    }

    private Resolution calculateResolution(
            MathTransform gridToSource,
            MathTransform toGeographic,
            MathTransform toMeters,
            int width,
            int height)
            throws Exception {
        Resolution resolution = new Resolution();
        double[] fractions = {0.1, 0.5, 0.9};
        for (double x : fractions) {
            for (double y : fractions) {
                sampleResolution(
                        resolution, x * width, y * height, gridToSource, toGeographic, toMeters);
            }
        }
        return resolution;
    }

    private void sampleResolution(
            Resolution result,
            double x,
            double y,
            MathTransform gridToSource,
            MathTransform toGeographic,
            MathTransform toMeters)
            throws Exception {
        double[] source = transform(gridToSource, new double[] {x, y});
        if (!insideMercator(transform(toGeographic, source))) {
            return;
        }
        double rx = axisSpacing(x, y, true, gridToSource, toGeographic, toMeters);
        double ry = axisSpacing(x, y, false, gridToSource, toGeographic, toMeters);
        if (Double.isFinite(rx) && rx > 0 && Double.isFinite(ry) && ry > 0) {
            result.x = Math.max(result.x, rx);
            result.y = Math.max(result.y, ry);
            result.samples++;
        }
    }

    private double axisSpacing(
            double x,
            double y,
            boolean horizontal,
            MathTransform gridToSource,
            MathTransform toGeographic,
            MathTransform toMeters)
            throws Exception {
        for (int attempt = 0; attempt < 32; attempt++) {
            double step = Math.scalb(attempt % 2 == 0 ? 1D : -1D, -(attempt / 2));
            double[] previous = transform(toMeters, transform(gridToSource, new double[] {x, y}));
            double dx = 0, dy = 0;
            boolean valid = true;
            for (int sample = 1; sample <= 4; sample++) {
                double offset = step * sample / 4;
                double[] source =
                        transform(
                                gridToSource,
                                new double[] {
                                    x + (horizontal ? offset : 0), y + (horizontal ? 0 : offset)
                                });
                if (!insideMercator(transform(toGeographic, source))) {
                    valid = false;
                    break;
                }
                double[] current = transform(toMeters, source);
                double deltaX = current[0] - previous[0];
                deltaX -= Math.rint(deltaX / WORLD_METERS) * WORLD_METERS;
                dx += deltaX;
                dy += current[1] - previous[1];
                previous = current;
            }
            if (valid) {
                return Math.hypot(dx, dy) / Math.abs(step);
            }
        }
        return Double.NaN;
    }

    private static boolean insideMercator(double[] point) {
        return Double.isFinite(point[0])
                && Double.isFinite(point[1])
                && Math.abs(point[1]) <= MAX_MERCATOR_LATITUDE;
    }

    private NominalResolution calculateNominalRasterResolution(
            CoordinateReferenceSystem source,
            MathTransform gridToSource,
            MathTransform toGeographic,
            int width,
            int height)
            throws Exception {
        double x = width / 2D;
        double y = height / 2D;
        double[] origin = transform(gridToSource, new double[] {x, y});
        double[] xNeighbor = transform(gridToSource, new double[] {x + 1D, y});
        double[] yNeighbor = transform(gridToSource, new double[] {x, y + 1D});
        Integer epsg;
        try {
            epsg = CRS.lookupEpsgCode(source, true);
        } catch (org.geotools.api.referencing.FactoryException ignored) {
            epsg = null;
        }
        if (Integer.valueOf(4326).equals(epsg)
                || CRS.equalsIgnoreMetadata(source, CRS.decode("EPSG:4326", true))
                || CRS.equalsIgnoreMetadata(source, CRS.decode("EPSG:4326", false))) {
            origin = transform(toGeographic, origin);
            xNeighbor = transform(toGeographic, xNeighbor);
            yNeighbor = transform(toGeographic, yNeighbor);
            double resolutionX =
                    angularSpacing(origin, xNeighbor)
                            * ImageryTileOptions.WEB_MERCATOR_METERS_PER_DEGREE;
            double resolutionY =
                    angularSpacing(origin, yNeighbor)
                            * ImageryTileOptions.WEB_MERCATOR_METERS_PER_DEGREE;
            return new NominalResolution(
                    resolutionX, resolutionY, "SOURCE_PIXEL_SIZE_AT_WEB_MERCATOR_EQUATOR");
        }
        if (Integer.valueOf(3857).equals(epsg)
                || CRS.equalsIgnoreMetadata(source, CRS.decode("EPSG:3857", true))) {
            return new NominalResolution(
                    Math.hypot(xNeighbor[0] - origin[0], xNeighbor[1] - origin[1]),
                    Math.hypot(yNeighbor[0] - origin[0], yNeighbor[1] - origin[1]),
                    "SOURCE_PIXEL_SIZE_IN_EPSG_3857");
        }
        return null;
    }

    private double angularSpacing(double[] origin, double[] neighbor) {
        double longitude = neighbor[0] - origin[0];
        longitude -= Math.rint(longitude / 360D) * 360D;
        return Math.hypot(longitude, neighbor[1] - origin[1]);
    }

    private void calculateImageryZoom(
            GisFileSpatialMetadata metadata, Resolution resolution, NominalResolution nominal) {
        double representativeSpacing = Math.max(resolution.x, resolution.y);
        double spacing =
                nominal == null ? representativeSpacing : Math.max(nominal.x(), nominal.y());
        if (!Double.isFinite(spacing) || spacing <= 0) {
            metadata.setCalculationDetails(
                    objectMapper.writeValueAsString(
                            Map.of("reason", "OUTSIDE_WEB_MERCATOR_OR_INVALID_RESOLUTION")));
            return;
        }
        int nativeZoom = ImageryTileOptions.calculateNativeMaxZoom(spacing, WORLD_METERS, 256);
        int recommendedZoom = Math.clamp(nativeZoom, 0, 22);
        metadata.setTileMatrixSetId("WebMercatorQuad");
        metadata.setTileWidth(256);
        metadata.setTileHeight(256);
        metadata.setRecommendedMaxZoom(recommendedZoom);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put(
                "method",
                nominal == null ? "MAX_GRID_SAMPLE_SPACING_IN_EPSG_3857" : nominal.method());
        details.put("sourceNominalResolutionMeters", spacing);
        if (resolution.samples > 0 && Double.isFinite(representativeSpacing)) {
            details.put("maxRepresentativeProjectedSpacingMeters", representativeSpacing);
        }
        details.put("unconstrainedMaxZoom", nativeZoom);
        details.put(
                "recommendedZoomResolutionMeters",
                WORLD_METERS / (256D * Math.scalb(1D, recommendedZoom)));
        details.put("rounding", "FLOOR_WITH_INTEGER_TOLERANCE");
        details.put("zoomBoundaryTolerance", ImageryTileOptions.ZOOM_BOUNDARY_TOLERANCE);
        details.put("systemMaxZoom", 22);
        metadata.setCalculationDetails(objectMapper.writeValueAsString(details));
    }

    private void calculateTerrainZoom(
            GisFileSpatialMetadata metadata,
            CoordinateReferenceSystem source,
            int width,
            double sourceWidth,
            double centerY) {
        double pixelSizeMeters;
        try {
            if (CRS.equalsIgnoreMetadata(source, CRS.decode("EPSG:4326", true))
                    || CRS.equalsIgnoreMetadata(source, CRS.decode("EPSG:4326", false))) {
                double sin = Math.sin(Math.toRadians(centerY));
                double radius = 6378137D / Math.sqrt(1 - 0.0066943799901413165D * sin * sin);
                pixelSizeMeters = Math.toRadians(sourceWidth) * radius / width;
            } else {
                String unit = source.getCoordinateSystem().getAxis(0).getUnit().toString();
                if (!Set.of("m", "metre", "meter").contains(unit)) {
                    metadata.setCalculationDetails(
                            objectMapper.writeValueAsString(
                                    Map.of("reason", "TERRAIN_SOURCE_UNIT_NOT_SUPPORTED")));
                    return;
                }
                pixelSizeMeters = sourceWidth / width;
            }
        } catch (org.geotools.api.referencing.FactoryException error) {
            throw new IllegalStateException(error);
        }
        metadata.setTileMatrixSetId("WorldCRS84Quad");
        metadata.setTileWidth(256);
        metadata.setTileHeight(256);
        metadata.setRecommendedMaxZoom(TerrainOptions.calculateRecommendedMaxZoom(pixelSizeMeters));
        metadata.setCalculationDetails(
                objectMapper.writeValueAsString(
                        Map.of(
                                "method",
                                "MAGO_DEFAULT_AVAILABLE_DEPTH",
                                "engine",
                                "mago-3d-terrainer-1.14.2-release",
                                "resolutionMeters",
                                pixelSizeMeters,
                                "includesFinalSubdivision",
                                true,
                                "systemMaxZoom",
                                22)));
    }

    private static double[] transform(MathTransform transform, double[] point) throws Exception {
        double[] result = new double[2];
        transform.transform(point, 0, result, 0, 1);
        return result;
    }

    private static final class Resolution {
        private double x, y;
        private int samples;
    }

    private record NominalResolution(double x, double y, String method) {}

    private static ExtractionException failure(String code, String message) {
        return new ExtractionException(code, message);
    }

    public static final class ExtractionException extends IllegalArgumentException {
        private final String code;

        private ExtractionException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }
}
