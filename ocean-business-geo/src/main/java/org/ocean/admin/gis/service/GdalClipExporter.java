package org.ocean.admin.gis.service;

import org.gdal.gdal.Band;
import org.gdal.gdal.Dataset;
import org.gdal.gdal.ProgressCallback;
import org.gdal.gdal.TranslateOptions;
import org.gdal.gdal.WarpOptions;
import org.gdal.gdal.gdal;
import org.gdal.gdalconst.gdalconstConstants;
import org.gdal.ogr.Feature;
import org.gdal.ogr.Geometry;
import org.gdal.ogr.ogr;
import org.gdal.osr.CoordinateTransformation;
import org.gdal.osr.SpatialReference;
import org.gdal.osr.osrConstants;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.geom.util.AffineTransformation;
import org.locationtech.jts.geom.util.GeometryFixer;
import org.locationtech.jts.io.ParseException;
import org.locationtech.jts.io.WKBReader;
import org.locationtech.jts.io.WKBWriter;
import org.locationtech.jts.operation.linemerge.LineMerger;
import org.locationtech.jts.operation.overlayng.OverlayNGRobust;
import org.locationtech.jts.operation.polygonize.Polygonizer;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressUnit;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Vector;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 在隔离 GDAL 进程中镶嵌栅格，按边界和有效像元裁剪为 GeoTIFF。 */
public final class GdalClipExporter {
    private static final GeometryFactory GEOMETRY_FACTORY = new GeometryFactory();
    private static final int SCAN_BLOCK = 512;
    private static final List<String> TIFF_OPTIONS =
            List.of(
                    "-of",
                    "GTiff",
                    "-co",
                    "TILED=YES",
                    "-co",
                    "BLOCKXSIZE=256",
                    "-co",
                    "BLOCKYSIZE=256",
                    "-co",
                    "COMPRESS=DEFLATE",
                    "-co",
                    "BIGTIFF=IF_SAFER");

    private GdalClipExporter() {}

    /** 只读定位和波段描述，按图幅与实际裁剪几何的重叠面积判断命中。 */
    static ObjectNode preview(JsonNode request, Path directory, ObjectMapper json)
            throws IOException {
        ObjectNode result = json.createObjectNode();
        ArrayNode matched = result.putArray("matched");
        ArrayNode skipped = result.putArray("skipped");
        SpatialReference geographic = new SpatialReference();
        Geometry cutline = null;
        try {
            check(geographic.ImportFromEPSG(4326), "无法解析裁剪边界坐标系");
            geographic.SetAxisMappingStrategy(osrConstants.OAMS_TRADITIONAL_GIS_ORDER);
            cutline = buildCutline(request.path("cutline"), directory, json);
            PreparedGeometry boundary =
                    PreparedGeometryFactory.prepare(new WKBReader().read(cutline.ExportToWkb()));
            for (JsonNode input : request.path("inputs")) {
                String id = input.path("fileId").asText();
                try (Source source = openSource(input, directory, json)) {
                    if (overlaps(boundary, footprint(source, geographic))) {
                        matched.add(id);
                    }
                } catch (RuntimeException ex) {
                    String reason =
                            ex instanceof IllegalArgumentException
                                    ? ex.getMessage()
                                    : "无法读取或转换 GeoTIFF 图幅范围";
                    skipped.addObject().put("id", id).put("reason", reason);
                } finally {
                    gdal.ErrorReset();
                }
            }
            return result;
        } catch (ParseException ex) {
            throw new IllegalArgumentException("无法读取裁剪边界", ex);
        } finally {
            if (cutline != null) {
                cutline.delete();
            }
            geographic.delete();
        }
    }

    /** 沿四条像元边界采样，保留旋转图幅及投影变换后的弯曲边线。 */
    private static org.locationtech.jts.geom.Geometry footprint(
            Source source, SpatialReference geographic) {
        double[] grid = source.grid();
        int width = source.raster().GetRasterXSize(), height = source.raster().GetRasterYSize();
        boolean sameCrs = source.crs().IsSame(geographic) != 0;
        int samples = sameCrs ? 1 : 128;
        double[][] pixels = {{0, 0}, {width, 0}, {width, height}, {0, height}, {0, 0}};
        double[][] points = new double[samples * 4 + 1][3];
        for (int edge = 0; edge < 4; edge++) {
            for (int sample = 0; sample < samples; sample++) {
                double fraction = (double) sample / samples;
                double column =
                        pixels[edge][0] + fraction * (pixels[edge + 1][0] - pixels[edge][0]);
                double row = pixels[edge][1] + fraction * (pixels[edge + 1][1] - pixels[edge][1]);
                double[] point = points[edge * samples + sample];
                point[0] = grid[0] + grid[1] * column + grid[2] * row;
                point[1] = grid[3] + grid[4] * column + grid[5] * row;
            }
        }
        points[points.length - 1] = points[0].clone();
        CoordinateTransformation conversion =
                sameCrs ? null : new CoordinateTransformation(source.crs(), geographic);
        try {
            if (conversion != null) {
                for (int error : conversion.TransformPointsWithErrorCodes(points)) {
                    if (error != 0) {
                        throw new IllegalArgumentException("源栅格图幅边线无法转换到经纬度");
                    }
                }
            }
            double longitudeOffset = 360 * Math.floor((points[0][0] + 180) / 360);
            List<Coordinate> ring = new ArrayList<>(points.length + 3);
            for (double[] point : points) {
                double longitude = point[0] - longitudeOffset;
                if (!sameCrs && !ring.isEmpty()) {
                    // 逐点展开经度，跨线图幅可在两个标准经度区间内分别匹配。
                    longitude += 360 * Math.rint((ring.getLast().x - longitude) / 360);
                }
                if (!Double.isFinite(longitude)
                        || !Double.isFinite(point[1])
                        || Math.abs(longitude) > 1080) {
                    throw new IllegalArgumentException("源栅格图幅的经纬度无效");
                }
                ring.add(new Coordinate(longitude, point[1]));
            }
            Coordinate first = ring.getFirst(), last = ring.getLast();
            if (Math.abs(last.x - first.x) > 180) {
                double pole = enclosingPole(source, conversion, width, height);
                ring.add(new Coordinate(last.x, pole));
                ring.add(new Coordinate(first.x, pole));
                ring.add(first.copy());
            } else {
                ring.set(ring.size() - 1, first.copy());
            }
            var polygon = GEOMETRY_FACTORY.createPolygon(ring.toArray(Coordinate[]::new));
            return polygon.isValid() ? polygon : GeometryFixer.fix(polygon);
        } finally {
            if (conversion != null) {
                conversion.delete();
            }
        }
    }

    /** 经度环绕一圈时，用逆变换判定环内的极点。 */
    private static double enclosingPole(
            Source source, CoordinateTransformation conversion, int width, int height) {
        CoordinateTransformation inverse = conversion.GetInverse();
        if (inverse == null) {
            throw new IllegalArgumentException("无法确定源栅格覆盖的极点");
        }
        try {
            double[] grid = source.inverse(), point = new double[4];
            for (double latitude : new double[] {90, -90}) {
                if (inverse.TransformPointWithErrorCode(point, 0, latitude, 0, 0) != 0) {
                    continue;
                }
                double column = grid[0] + grid[1] * point[0] + grid[2] * point[1];
                double row = grid[3] + grid[4] * point[0] + grid[5] * point[1];
                if (column >= 0 && column <= width && row >= 0 && row <= height) {
                    return latitude;
                }
            }
        } finally {
            inverse.delete();
        }
        throw new IllegalArgumentException("无法确定源栅格覆盖的极点");
    }

    private static boolean overlaps(
            PreparedGeometry boundary, org.locationtech.jts.geom.Geometry footprint) {
        var bounds = boundary.getGeometry().getEnvelopeInternal();
        var extent = footprint.getEnvelopeInternal();
        if (extent.isNull()
                || extent.getMinY() >= bounds.getMaxY()
                || extent.getMaxY() <= bounds.getMinY()) {
            return false;
        }
        int first = (int) Math.ceil((bounds.getMinX() - extent.getMaxX()) / 360);
        int last = (int) Math.floor((bounds.getMaxX() - extent.getMinX()) / 360);
        for (int cycle = first; cycle <= last; cycle++) {
            var shifted =
                    cycle == 0
                            ? footprint
                            : AffineTransformation.translationInstance(cycle * 360.0, 0)
                                    .transform(footprint);
            if (boundary.covers(shifted)) {
                return shifted.getArea() > 0;
            }
            if (boundary.intersects(shifted)
                    && OverlayNGRobust.overlay(
                                            boundary.getGeometry(),
                                            shifted,
                                            org.locationtech.jts.operation.overlayng.OverlayNG
                                                    .INTERSECTION)
                                    .getArea()
                            > 0) {
                return true;
            }
        }
        return false;
    }

    static ObjectNode execute(
            JsonNode request, Path directory, ObjectMapper json, Consumer<ProgressStage> progress)
            throws IOException {
        JsonNode inputs = request.path("inputs");
        if (!inputs.isArray() || inputs.isEmpty()) {
            throw new IllegalArgumentException("所选范围内没有有效栅格数据");
        }
        Path output = Path.of(request.path("output").asText()).toAbsolutePath().normalize();
        if (!directory.equals(output.getParent())) {
            throw new IllegalArgumentException("裁剪输出路径无效");
        }

        String targetCode = request.path("targetCrs").asText();
        if (!targetCode.matches("EPSG:[1-9][0-9]{0,8}")) {
            throw new IllegalArgumentException("请选择有效的输出 EPSG 坐标系");
        }
        progress.accept(ProgressStage.indeterminate("CLIP_CUTLINE", "整理裁剪边界"));
        SpatialReference targetCrs = new SpatialReference();
        SpatialReference geographic = new SpatialReference();
        Geometry cutline = null;
        List<Source> sources = new ArrayList<>();
        try {
            check(targetCrs.SetFromUserInput(targetCode), "无法解析输出坐标系");
            if (targetCrs.GetAxesCount() != 2
                    || (targetCrs.IsProjected() == 0 && targetCrs.IsGeographic() == 0)) {
                throw new IllegalArgumentException("栅格输出需要二维地理或投影坐标系");
            }
            check(geographic.ImportFromEPSG(4326), "无法解析裁剪边界坐标系");
            targetCrs.SetAxisMappingStrategy(osrConstants.OAMS_TRADITIONAL_GIS_ORDER);
            geographic.SetAxisMappingStrategy(osrConstants.OAMS_TRADITIONAL_GIS_ORDER);
            cutline = buildCutline(request.path("cutline"), directory, json);
            Geometry world = ogr.CreateGeometryFromEnvelope(-180, -90, 180, 90, null);
            boolean wholeWorld;
            try {
                wholeWorld = cutline.Contains(world);
            } finally {
                world.delete();
            }

            List<List<Source>> groups = new ArrayList<>();
            for (JsonNode input : inputs) {
                Source source = openSource(input, directory, json);
                sources.add(source);
                List<Source> group = null;
                for (List<Source> candidate : groups) {
                    Source anchor = candidate.getFirst();
                    if (anchor.bands().equals(source.bands())
                            && gridOffset(anchor, source) != null) {
                        group = candidate;
                        break;
                    }
                }
                if (group == null) {
                    group = new ArrayList<>();
                    groups.add(group);
                }
                group.add(source);
            }

            List<Path> files = new ArrayList<>();
            ObjectNode single = null;
            int sourceCount = 0;
            for (int index = 0; index < groups.size(); index++) {
                List<Source> group = groups.get(index);
                Source anchor = group.getFirst();
                double[] grid = anchor.grid();
                String units =
                        anchor.crs().IsGeographic() != 0
                                ? "deg"
                                : anchor.crs().GetLinearUnitsName();
                String name =
                        String.format(
                                Locale.ROOT,
                                "group-%03d_src-%.10g-x-%.10g-%s_%s.tif",
                                index + 1,
                                Math.hypot(grid[1], grid[4]),
                                Math.hypot(grid[2], grid[5]),
                                units == null ? "unit" : units.replaceAll("[^A-Za-z0-9_-]", "_"),
                                targetCode.replace(':', '-'));
                Path file = directory.resolve(name);
                ObjectNode result;
                if (anchor.crs().IsSame(targetCrs) != 0) {
                    result =
                            copyNativeGrid(
                                    group, cutline, wholeWorld, geographic, file, json, progress);
                } else {
                    result =
                            warpGroup(
                                    group,
                                    targetCode,
                                    targetCrs,
                                    geographic,
                                    cutline,
                                    wholeWorld,
                                    file,
                                    json,
                                    progress);
                }
                if (result != null) {
                    files.add(file);
                    single = result;
                    sourceCount += result.path("sourceCount").asInt();
                }
            }
            if (files.isEmpty()) {
                throw new IllegalArgumentException("所选范围内没有有效栅格数据");
            }
            if (files.size() == 1) {
                Files.move(files.getFirst(), output);
                return single.put("rasterCount", 1);
            }
            try (var zip = new ZipOutputStream(Files.newOutputStream(output))) {
                // TIFF 已使用无损压缩，打包时不重复压缩像元数据。
                zip.setLevel(java.util.zip.Deflater.NO_COMPRESSION);
                for (Path file : files) {
                    zip.putNextEntry(new ZipEntry(file.getFileName().toString()));
                    Files.copy(file, zip);
                    zip.closeEntry();
                    Files.delete(file);
                }
            }
            return json.createObjectNode()
                    .put("rasterCount", files.size())
                    .put("sourceCount", sourceCount);
        } finally {
            for (Source source : sources) {
                source.close();
            }
            if (cutline != null) {
                cutline.delete();
            }
            geographic.delete();
            targetCrs.delete();
        }
    }

    private record BandLayout(
            int type,
            int interpretation,
            Double noData,
            Double scale,
            Double offset,
            String unit,
            List<Integer> palette) {}

    private record Source(
            Dataset raster,
            SpatialReference crs,
            double[] grid,
            double[] inverse,
            List<BandLayout> bands,
            int alpha,
            String pixelInterpretation)
            implements AutoCloseable {
        @Override
        public void close() {
            crs.delete();
            raster.delete();
        }
    }

    private record Window(int x, int y, int width, int height) {}

    private static Source openSource(JsonNode input, Path directory, ObjectMapper json) {
        Path path = Path.of(input.path("path").asText()).toAbsolutePath().normalize();
        if (!path.startsWith(directory.resolve("source"))
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("裁剪输入源不在受控目录或不可读取");
        }
        Dataset raster =
                gdal.OpenEx(
                        path.toString(),
                        gdalconstConstants.OF_RASTER | gdalconstConstants.OF_READONLY,
                        new Vector<>(List.of("GTiff")));
        if (raster == null) {
            throw new IllegalArgumentException("无法打开裁剪源 GeoTIFF");
        }
        SpatialReference crs = null;
        try {
            String configuredCrs = GdalDatasetReader.explicitCrs(input.path("options"));
            if (configuredCrs == null) {
                crs = raster.GetSpatialRef();
                if (crs == null) {
                    throw new IllegalArgumentException("源栅格缺少坐标系，无法裁剪");
                }
            } else {
                crs = new SpatialReference();
                check(crs.SetFromUserInput(configuredCrs), "无法读取文件组配置的源坐标系");
            }
            crs.SetAxisMappingStrategy(osrConstants.OAMS_TRADITIONAL_GIS_ORDER);
            double[] grid = raster.GetGeoTransform();
            double[] inverse = gdal.InvGeoTransform(grid);
            if (inverse == null || !Arrays.stream(inverse).allMatch(Double::isFinite)) {
                throw new IllegalArgumentException("源栅格的像元网格无效");
            }
            if (Arrays.equals(grid, new double[] {0, 1, 0, 0, 0, 1})) {
                // GDAL 缺少仿射定位时也返回单位矩阵，通过数据集描述区分真实定位。
                var info =
                        new org.gdal.gdal.InfoOptions(
                                new Vector<>(List.of("-json", "-nomd", "-noct", "-norat")));
                try {
                    if (!json.readTree(gdal.GDALInfo(raster, info))
                            .path("geoTransform")
                            .isArray()) {
                        throw new IllegalArgumentException("源栅格缺少仿射定位，无法按原网格裁剪");
                    }
                } finally {
                    info.delete();
                }
            }
            List<BandLayout> bands = new ArrayList<>();
            for (int index = 1; index <= raster.GetRasterCount(); index++) {
                Band band = raster.GetRasterBand(index);
                try {
                    Double[] noData = new Double[1], scale = new Double[1], offset = new Double[1];
                    band.GetNoDataValue(noData);
                    band.GetScale(scale);
                    band.GetOffset(offset);
                    List<Integer> palette = new ArrayList<>();
                    var table = band.GetColorTable();
                    if (table != null) {
                        try {
                            palette.add(table.GetPaletteInterpretation());
                            for (int color = 0; color < table.GetCount(); color++) {
                                palette.add(table.GetColorEntry(color).getRGB());
                            }
                        } finally {
                            table.delete();
                        }
                    }
                    bands.add(
                            new BandLayout(
                                    band.GetRasterDataType(),
                                    band.GetColorInterpretation(),
                                    noData[0],
                                    scale[0],
                                    offset[0],
                                    band.GetUnitType(),
                                    palette));
                } finally {
                    band.delete();
                }
            }
            int alpha = alphaBand(raster);
            if (bands.size() <= (alpha == 0 ? 0 : 1)) {
                throw new IllegalArgumentException("源栅格没有数据波段");
            }
            int type = bands.getFirst().type();
            if (bands.stream().anyMatch(band -> band.type() != type)) {
                throw new IllegalArgumentException("源栅格波段的数据类型不一致，无法原样写入 GeoTIFF");
            }
            return new Source(
                    raster,
                    crs,
                    grid,
                    inverse,
                    bands,
                    alpha,
                    raster.GetMetadataItem("AREA_OR_POINT"));
        } catch (RuntimeException ex) {
            if (crs != null) {
                crs.delete();
            }
            raster.delete();
            throw ex;
        }
    }

    /** 将图幅两个基向量和原点换算为基准像元坐标，允许存储浮点尾差。 */
    private static long[] gridOffset(Source anchor, Source source) {
        if (anchor.crs().IsSame(source.crs()) == 0
                || !java.util.Objects.equals(
                        anchor.pixelInterpretation(), source.pixelInterpretation())) {
            return null;
        }
        double[] inverse = anchor.inverse(), grid = source.grid();
        double dx = grid[0] - anchor.grid()[0], dy = grid[3] - anchor.grid()[3];
        double col = inverse[1] * dx + inverse[2] * dy;
        double row = inverse[4] * dx + inverse[5] * dy;
        double width = source.raster().GetRasterXSize(), height = source.raster().GetRasterYSize();
        double error = 1e-6;
        if (!Double.isFinite(col)
                || !Double.isFinite(row)
                || Math.abs(col) > Integer.MAX_VALUE
                || Math.abs(row) > Integer.MAX_VALUE
                || Math.abs(col - Math.rint(col)) > error
                || Math.abs(row - Math.rint(row)) > error
                || Math.abs(inverse[1] * grid[1] + inverse[2] * grid[4] - 1) * width > error
                || Math.abs(inverse[4] * grid[1] + inverse[5] * grid[4]) * width > error
                || Math.abs(inverse[1] * grid[2] + inverse[2] * grid[5]) * height > error
                || Math.abs(inverse[4] * grid[2] + inverse[5] * grid[5] - 1) * height > error) {
            return null;
        }
        return new long[] {Math.round(col), Math.round(row)};
    }

    /** 原网格路径只转换裁剪边界。数据波段使用相同类型的原生缓冲区逐块复制。 */
    private static ObjectNode copyNativeGrid(
            List<Source> group,
            Geometry cutline,
            boolean wholeWorld,
            SpatialReference geographic,
            Path output,
            ObjectMapper json,
            Consumer<ProgressStage> progress)
            throws IOException {
        Source anchor = group.getFirst();
        boolean useSourceEnvelope = wholeWorld && anchor.crs().IsProjected() != 0;
        Geometry projected;
        if (useSourceEnvelope) {
            // 全球选区覆盖所有已命中的图幅，避免把极点和背向区域投影到局部坐标系。
            Envelope extent = sourceEnvelope(group);
            projected =
                    ogr.CreateGeometryFromEnvelope(
                            extent.getMinX(),
                            extent.getMinY(),
                            extent.getMaxX(),
                            extent.getMaxY(),
                            null);
        } else {
            projected = projectBoundary(cutline, geographic, anchor.crs());
        }
        try {
            if (anchor.crs().IsGeographic() != 0) {
                Geometry aligned = alignLongitude(projected, group);
                if (aligned != projected) {
                    projected.delete();
                    projected = aligned;
                }
            }
            if (projected.IsEmpty()) {
                return null;
            }
            double[] envelope = new double[4];
            projected.GetEnvelope(envelope);
            double[] inverse = anchor.inverse();
            double left = Double.POSITIVE_INFINITY, top = Double.POSITIVE_INFINITY;
            double right = Double.NEGATIVE_INFINITY, bottom = Double.NEGATIVE_INFINITY;
            for (double x : new double[] {envelope[0], envelope[1]}) {
                for (double y : new double[] {envelope[2], envelope[3]}) {
                    double col = inverse[0] + inverse[1] * x + inverse[2] * y;
                    double row = inverse[3] + inverse[4] * x + inverse[5] * y;
                    if (!Double.isFinite(col) || !Double.isFinite(row)) {
                        throw new IllegalArgumentException("裁剪边界无法定位到源像元网格");
                    }
                    left = Math.min(left, col);
                    right = Math.max(right, col);
                    top = Math.min(top, row);
                    bottom = Math.max(bottom, row);
                }
            }
            List<Window> sourceWindows = new ArrayList<>();
            long minX = Long.MAX_VALUE,
                    minY = Long.MAX_VALUE,
                    maxX = Long.MIN_VALUE,
                    maxY = Long.MIN_VALUE;
            for (Source source : group) {
                long[] shift = gridOffset(anchor, source);
                int width = source.raster().GetRasterXSize(),
                        height = source.raster().GetRasterYSize();
                int x = (int) Math.max(0, Math.min(width, Math.floor(left - shift[0])));
                int y = (int) Math.max(0, Math.min(height, Math.floor(top - shift[1])));
                int endX = (int) Math.max(0, Math.min(width, Math.ceil(right - shift[0])));
                int endY = (int) Math.max(0, Math.min(height, Math.ceil(bottom - shift[1])));
                Window window = new Window(x, y, endX - x, endY - y);
                sourceWindows.add(window);
                if (window.width() <= 0 || window.height() <= 0) {
                    continue;
                }
                minX = Math.min(minX, shift[0] + x);
                minY = Math.min(minY, shift[1] + y);
                maxX = Math.max(maxX, shift[0] + endX);
                maxY = Math.max(maxY, shift[1] + endY);
            }
            if (minX == Long.MAX_VALUE) {
                return null;
            }
            if (maxX - minX > Integer.MAX_VALUE || maxY - minY > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("选区跨越的原网格过大，请缩小裁剪范围");
            }
            int width = (int) (maxX - minX), height = (int) (maxY - minY);
            double[] grid = anchor.grid().clone();
            grid[0] += minX * grid[1] + minY * grid[2];
            grid[3] += minX * grid[4] + minY * grid[5];
            String maskSetting = gdal.GetThreadLocalConfigOption("GDAL_TIFF_INTERNAL_MASK", null);
            gdal.SetThreadLocalConfigOption("GDAL_TIFF_INTERNAL_MASK", "YES");
            Path coveragePath = output.resolveSibling(output.getFileName() + ".coverage.tif");
            Dataset raster = null, coverage = null;
            try {
                progress.accept(ProgressStage.indeterminate("CLIP_NATIVE_GRID", "按源像元网格复制有效数据"));
                coverage =
                        createTiff(
                                coveragePath,
                                width,
                                height,
                                1,
                                gdalconstConstants.GDT_Byte,
                                grid,
                                anchor.crs());
                rasterizeBoundary(coverage, projected, anchor.crs());
                raster =
                        createTiff(
                                output,
                                width,
                                height,
                                anchor.bands().size(),
                                anchor.bands().getFirst().type(),
                                grid,
                                anchor.crs());
                copyBandMetadata(anchor, raster);
                check(
                        raster.CreateMaskBand(gdalconstConstants.GMF_PER_DATASET),
                        "无法创建 GeoTIFF 内部掩膜");
                Band coverageBand = coverage.GetRasterBand(1), firstBand = raster.GetRasterBand(1);
                Band mask = firstBand.GetMaskBand();
                int contributors = 0;
                Window valid;
                try {
                    for (int index = 0; index < group.size(); index++) {
                        Window sourceWindow = sourceWindows.get(index);
                        if (sourceWindow.width() <= 0 || sourceWindow.height() <= 0) {
                            continue;
                        }
                        Source source = group.get(index);
                        long[] shift = gridOffset(anchor, source);
                        int x = Math.toIntExact(shift[0] + sourceWindow.x() - minX);
                        int y = Math.toIntExact(shift[1] + sourceWindow.y() - minY);
                        if (copySourceWindow(
                                source, sourceWindow, x, y, raster, coverageBand, mask)) {
                            contributors++;
                        }
                    }
                    valid = validWindow(mask, width, height);
                } finally {
                    mask.delete();
                    firstBand.delete();
                    coverageBand.delete();
                }
                if (valid == null) {
                    check(raster.Close(), "关闭空裁剪结果失败");
                    raster.delete();
                    raster = null;
                    Files.delete(output);
                    return null;
                }
                return trimResult(raster, valid, output, contributors, json);
            } finally {
                if (raster != null) {
                    raster.delete();
                }
                if (coverage != null) {
                    coverage.delete();
                }
                Files.deleteIfExists(coveragePath);
                gdal.SetThreadLocalConfigOption("GDAL_TIFF_INTERNAL_MASK", maskSetting);
            }
        } finally {
            projected.delete();
        }
    }

    /** 经纬度边界加密后再投影，保留直线变换后的曲率。 */
    private static Geometry projectBoundary(
            Geometry boundary, SpatialReference geographic, SpatialReference target) {
        Geometry projected = boundary.Clone();
        if (geographic.IsSame(target) != 0) {
            return projected;
        }
        CoordinateTransformation transform = null;
        try {
            projected.Segmentize(0.005);
            transform = new CoordinateTransformation(geographic, target);
            check(projected.Transform(transform), "裁剪边界无法转换到目标坐标系");
            return projected;
        } catch (RuntimeException ex) {
            projected.delete();
            throw ex;
        } finally {
            if (transform != null) {
                transform.delete();
            }
        }
    }

    /** 计算源坐标系内的图幅包围范围，包含旋转网格的四个角。 */
    private static Envelope sourceEnvelope(List<Source> group) {
        Envelope extent = new Envelope();
        for (Source source : group) {
            double[] grid = source.grid();
            int width = source.raster().GetRasterXSize(), height = source.raster().GetRasterYSize();
            for (int column : new int[] {0, width}) {
                for (int row : new int[] {0, height}) {
                    extent.expandToInclude(
                            grid[0] + grid[1] * column + grid[2] * row,
                            grid[3] + grid[4] * column + grid[5] * row);
                }
            }
        }
        return extent;
    }

    /** 将选区平移到源图幅的经度域，保持栅格原坐标与像元位置。 */
    private static Geometry alignLongitude(Geometry boundary, List<Source> group) {
        double period = 2 * Math.PI / group.getFirst().crs().GetAngularUnits();
        if (!Double.isFinite(period) || period <= 0) {
            throw new IllegalArgumentException("源坐标系的经度单位无效");
        }
        Envelope source = sourceEnvelope(group);
        double west = source.getMinX(), east = source.getMaxX();
        double[] extent = new double[4];
        boundary.GetEnvelope(extent);
        double tolerance = period * 1e-12;
        double first = Math.floor((west - extent[1] + tolerance) / period) + 1;
        double last = Math.ceil((east - extent[0] - tolerance) / period) - 1;
        if (first == 0 && last == 0) {
            return boundary;
        }
        if (!Double.isFinite(first)
                || !Double.isFinite(last)
                || last - first > 3
                || Math.abs(first) > Integer.MAX_VALUE
                || Math.abs(last) > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("源栅格跨越过多经度周期，无法确定原网格裁剪范围");
        }
        Geometry copies = new Geometry(ogr.wkbGeometryCollection);
        try {
            // 用 JTS 构建平移副本，避免逐点修改时临时打断原生多边形环的闭合状态。
            var shape = new WKBReader().read(boundary.ExportToWkb());
            var writer = new WKBWriter();
            for (long cycle = (long) first; cycle <= (long) last; cycle++) {
                var shifted =
                        AffineTransformation.translationInstance(cycle * period, 0)
                                .transform(shape);
                Geometry copy = ogr.CreateGeometryFromWkb(writer.write(shifted));
                if (copy == null) {
                    throw new IllegalArgumentException("无法平移裁剪边界");
                }
                try {
                    check(copies.AddGeometry(copy), "无法构建源经度域的裁剪边界");
                } finally {
                    copy.delete();
                }
            }
            if (copies.IsEmpty()) {
                return copies.Clone();
            }
            // 多个周期同时命中时，去掉源经度域之外的部分，避免空白副本扩大读取窗口。
            Geometry domain =
                    ogr.CreateGeometryFromEnvelope(west, extent[2], east, extent[3], null);
            try {
                Geometry clipped = copies.Intersection(domain);
                if (clipped == null) {
                    throw new IllegalArgumentException("无法对齐源经度域的裁剪边界");
                }
                return clipped;
            } finally {
                domain.delete();
            }
        } catch (ParseException ex) {
            throw new IllegalArgumentException("无法读取源经度域的裁剪边界", ex);
        } finally {
            copies.delete();
        }
    }

    private static Dataset createTiff(
            Path path,
            int width,
            int height,
            int bands,
            int type,
            double[] grid,
            SpatialReference crs) {
        var driver = gdal.GetDriverByName("GTiff");
        Dataset raster;
        try {
            raster =
                    driver.Create(
                            path.toString(),
                            width,
                            height,
                            bands,
                            type,
                            new String[] {
                                "TILED=YES", "COMPRESS=DEFLATE", "BIGTIFF=IF_SAFER", "SPARSE_OK=YES"
                            });
        } finally {
            driver.delete();
        }
        if (raster == null) {
            throw new IllegalStateException("无法创建原网格裁剪栅格");
        }
        try {
            check(raster.SetSpatialRef(crs), "无法设置裁剪坐标系");
            check(raster.SetGeoTransform(grid), "无法设置裁剪像元网格");
            return raster;
        } catch (RuntimeException ex) {
            raster.delete();
            throw ex;
        }
    }

    private static void rasterizeBoundary(Dataset raster, Geometry boundary, SpatialReference crs) {
        var driver = ogr.GetDriverByName("MEM");
        var data = driver.CreateDataSource("clip-boundary");
        try {
            var layer = data.CreateLayer("boundary", crs, boundary.GetGeometryType());
            try {
                var definition = layer.GetLayerDefn();
                try {
                    var feature = new Feature(definition);
                    try {
                        check(feature.SetGeometry(boundary), "无法设置原网格裁剪边界");
                        check(layer.CreateFeature(feature), "无法保存原网格裁剪边界");
                    } finally {
                        feature.delete();
                    }
                } finally {
                    definition.delete();
                }
                check(
                        gdal.RasterizeLayer(raster, new int[] {1}, layer, new double[] {255}),
                        "无法栅格化原网格裁剪边界");
            } finally {
                layer.delete();
            }
        } finally {
            data.delete();
            driver.delete();
        }
    }

    private static void copyBandMetadata(Source source, Dataset raster) {
        if (source.pixelInterpretation() != null) {
            raster.SetMetadataItem("AREA_OR_POINT", source.pixelInterpretation());
        }
        // GeoTIFF 只能保存一个通用 NoData，异值由输出的内部有效性掩膜表达。
        Double noData = source.bands().getFirst().noData();
        boolean sharedNoData =
                noData != null
                        && source.bands().stream().allMatch(band -> noData.equals(band.noData()));
        for (int index = 1; index <= source.bands().size(); index++) {
            BandLayout layout = source.bands().get(index - 1);
            Band input = source.raster().GetRasterBand(index), band = raster.GetRasterBand(index);
            try {
                check(band.SetColorInterpretation(layout.interpretation()), "无法保存波段色彩解释");
                if (sharedNoData) {
                    check(band.SetNoDataValue(noData), "无法保存源 NoData");
                }
                if (layout.scale() != null) {
                    check(band.SetScale(layout.scale()), "无法保存源波段比例");
                }
                if (layout.offset() != null) {
                    check(band.SetOffset(layout.offset()), "无法保存源波段偏移");
                }
                if (layout.unit() != null && !layout.unit().isEmpty()) {
                    check(band.SetUnitType(layout.unit()), "无法保存源波段单位");
                }
                band.SetDescription(input.GetDescription());
                var table = input.GetColorTable();
                if (table != null) {
                    try {
                        check(band.SetColorTable(table), "无法保存源色表");
                    } finally {
                        table.delete();
                    }
                }
            } finally {
                input.delete();
                band.delete();
            }
        }
    }

    private static boolean copySourceWindow(
            Source source,
            Window from,
            int targetX,
            int targetY,
            Dataset target,
            Band coverage,
            Band targetMask) {
        int count = source.bands().size(), type = source.bands().getFirst().type();
        int bytesPerPixel = gdal.GetDataTypeSizeBytes(type);
        int maxPixels = SCAN_BLOCK * SCAN_BLOCK;
        ByteBuffer sourceBytes = ByteBuffer.allocateDirect(maxPixels * bytesPerPixel);
        ByteBuffer targetBytes = ByteBuffer.allocateDirect(maxPixels * bytesPerPixel);
        byte[] selected = new byte[maxPixels], valid = new byte[maxPixels];
        byte[] previous = new byte[maxPixels];
        boolean contributed = false;
        Band[] inputs = new Band[count], outputs = new Band[count];
        try (var validity = new PixelValidity(source.raster(), source.alpha())) {
            for (int index = 0; index < count; index++) {
                inputs[index] = source.raster().GetRasterBand(index + 1);
                outputs[index] = target.GetRasterBand(index + 1);
            }
            for (int y = 0; y < from.height(); ) {
                int rows = Math.min(SCAN_BLOCK, from.height() - y);
                for (int x = 0; x < from.width(); ) {
                    int columns = Math.min(SCAN_BLOCK, from.width() - x), pixels = rows * columns;
                    int sx = from.x() + x, sy = from.y() + y, dx = targetX + x, dy = targetY + y;
                    x += columns;
                    check(coverage.ReadRaster(dx, dy, columns, rows, selected), "无法读取选区覆盖掩膜");
                    validity.read(sx, sy, columns, rows, valid);
                    int validCount = 0;
                    for (int pixel = 0; pixel < pixels; pixel++) {
                        if (selected[pixel] == 0) {
                            valid[pixel] = 0;
                        }
                        if (valid[pixel] != 0) {
                            validCount++;
                        }
                    }
                    if (validCount == 0) {
                        continue;
                    }
                    for (int band = 0; band < count; band++) {
                        check(
                                inputs[band].ReadRaster_Direct(
                                        sx, sy, columns, rows, columns, rows, type, sourceBytes),
                                "无法读取源像元");
                        ByteBuffer data = sourceBytes;
                        if (validCount < pixels) {
                            check(
                                    outputs[band].ReadRaster_Direct(
                                            dx,
                                            dy,
                                            columns,
                                            rows,
                                            columns,
                                            rows,
                                            type,
                                            targetBytes),
                                    "无法读取镶嵌像元");
                            for (int pixel = 0; pixel < pixels; pixel++) {
                                if (valid[pixel] != 0) {
                                    int offset = pixel * bytesPerPixel;
                                    targetBytes.put(offset, sourceBytes, offset, bytesPerPixel);
                                }
                            }
                            data = targetBytes;
                        }
                        check(
                                outputs[band].WriteRaster_Direct(
                                        dx, dy, columns, rows, columns, rows, type, data),
                                "无法写入原网格像元");
                    }
                    if (validCount < pixels) {
                        check(targetMask.ReadRaster(dx, dy, columns, rows, previous), "无法读取已有覆盖掩膜");
                        for (int pixel = 0; pixel < pixels; pixel++) {
                            if (valid[pixel] != 0) {
                                previous[pixel] = (byte) 255;
                            }
                        }
                    } else {
                        Arrays.fill(previous, 0, pixels, (byte) 255);
                    }
                    check(targetMask.WriteRaster(dx, dy, columns, rows, previous), "无法写入有效性掩膜");
                    contributed = true;
                }
                y += rows;
            }
        } finally {
            for (Band band : inputs) {
                if (band != null) {
                    band.delete();
                }
            }
            for (Band band : outputs) {
                if (band != null) {
                    band.delete();
                }
            }
        }
        return contributed;
    }

    /** 线必须组成完整环。先合并精确共端点的线段，再构面并保留内环。 */
    static JsonNode polygonizeBoundary(JsonNode collection, ObjectMapper json) {
        JsonNode features = collection.path("features");
        if (!"FeatureCollection".equals(collection.path("type").asText())
                || !features.isArray()
                || features.isEmpty()) {
            throw new IllegalArgumentException("栅格裁剪需要面或闭合线");
        }
        List<LineString> lines = new ArrayList<>();
        for (JsonNode feature : features) {
            JsonNode geometry = feature.path("geometry");
            JsonNode coordinates = geometry.path("coordinates");
            switch (geometry.path("type").asText()) {
                case "LineString" -> lines.add(readLine(coordinates));
                case "MultiLineString" -> {
                    if (!coordinates.isArray() || coordinates.isEmpty()) {
                        throw new IllegalArgumentException("裁剪线边界为空");
                    }
                    for (JsonNode line : coordinates) {
                        lines.add(readLine(line));
                    }
                }
                case "Polygon", "MultiPolygon" -> {}
                default -> throw new IllegalArgumentException("栅格裁剪需要面或闭合线");
            }
        }
        if (lines.isEmpty()) {
            return collection;
        }

        LineMerger merger = new LineMerger();
        merger.add(lines);
        Polygonizer polygonizer = new Polygonizer(true);
        for (Object item : merger.getMergedLineStrings()) {
            LineString ring = (LineString) item;
            if (!ring.isClosed()) {
                throw new IllegalArgumentException("栅格裁剪需要面或闭合线，请闭合边界后重新上传");
            }
            if (ring.getNumPoints() < 4 || !ring.isSimple()) {
                throw new IllegalArgumentException("闭合线无法构成有效裁剪面，请检查边界");
            }
            polygonizer.add(ring);
        }
        var polygons = polygonizer.getPolygons();
        if (polygons.isEmpty()
                || !polygonizer.getDangles().isEmpty()
                || !polygonizer.getCutEdges().isEmpty()
                || !polygonizer.getInvalidRingLines().isEmpty()) {
            throw new IllegalArgumentException("闭合线无法构成有效裁剪面，请检查边界");
        }
        ObjectNode result = json.createObjectNode().put("type", "FeatureCollection");
        ArrayNode output = result.putArray("features");
        for (JsonNode feature : features) {
            String type = feature.path("geometry").path("type").asText();
            if ("Polygon".equals(type) || "MultiPolygon".equals(type)) {
                output.add(feature);
            }
        }
        for (Object item : polygons) {
            Polygon polygon = (Polygon) item;
            if (!polygon.isValid() || polygon.getArea() <= 0) {
                throw new IllegalArgumentException("闭合线无法构成有效裁剪面，请检查边界");
            }
            ObjectNode feature = output.addObject().put("type", "Feature");
            feature.putObject("properties");
            ArrayNode rings =
                    feature.putObject("geometry").put("type", "Polygon").putArray("coordinates");
            writeRing(rings, polygon.getExteriorRing());
            for (int index = 0; index < polygon.getNumInteriorRing(); index++) {
                writeRing(rings, polygon.getInteriorRingN(index));
            }
        }
        return result;
    }

    private static LineString readLine(JsonNode nodes) {
        if (!nodes.isArray() || nodes.size() < 2) {
            throw new IllegalArgumentException("闭合线无法构成有效裁剪面，请检查边界");
        }
        Coordinate[] points = new Coordinate[nodes.size()];
        for (int index = 0; index < points.length; index++) {
            JsonNode point = nodes.get(index);
            double x = point.path(0).asDouble(Double.NaN);
            double y = point.path(1).asDouble(Double.NaN);
            if (!point.path(0).isNumber()
                    || !point.path(1).isNumber()
                    || !Double.isFinite(x)
                    || !Double.isFinite(y)) {
                throw new IllegalArgumentException("裁剪线包含无效坐标");
            }
            points[index] = new Coordinate(x, y);
        }
        return GEOMETRY_FACTORY.createLineString(points);
    }

    private static void writeRing(ArrayNode rings, LineString ring) {
        ArrayNode coordinates = rings.addArray();
        for (Coordinate point : ring.getCoordinates()) {
            coordinates.addArray().add(point.x).add(point.y);
        }
    }

    /** Worker 接收标准经纬度边界。联合面时保留内部孔洞和分离区域。 */
    static Geometry buildCutline(JsonNode cutline, Path directory, ObjectMapper json)
            throws IOException {
        Path file = Path.of(cutline.path("file").asText()).toAbsolutePath().normalize();
        if (!directory.equals(file.getParent())
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("裁剪边界文件无效");
        }
        JsonNode collection = polygonizeBoundary(json.readTree(file.toFile()), json);
        Geometry polygons = new Geometry(ogr.wkbMultiPolygon);
        try {
            for (JsonNode feature : collection.path("features")) {
                Geometry shape =
                        ogr.CreateGeometryFromJson(
                                json.writeValueAsString(feature.path("geometry")));
                if (shape == null) {
                    throw new IllegalArgumentException("裁剪面无法读取");
                }
                try {
                    shape.FlattenTo2D();
                    if (shape.IsEmpty() || shape.GetArea() <= 0 || !shape.IsValid()) {
                        throw new IllegalArgumentException("栅格裁剪面无效，请检查边界是否闭合或自相交");
                    }
                    if (shape.GetGeometryType() == ogr.wkbPolygon) {
                        check(polygons.AddGeometry(shape), "无法合并裁剪面");
                    } else {
                        for (int index = 0; index < shape.GetGeometryCount(); index++) {
                            Geometry part = shape.GetGeometryRef(index);
                            try {
                                check(polygons.AddGeometry(part), "无法合并裁剪面");
                            } finally {
                                part.delete();
                            }
                        }
                    }
                } finally {
                    shape.delete();
                }
            }
            Geometry merged = polygons.UnionCascaded();
            if (merged == null || merged.IsEmpty()) {
                if (merged != null) {
                    merged.delete();
                }
                throw new IllegalArgumentException("裁剪边界没有有效面积");
            }
            return merged;
        } finally {
            polygons.delete();
        }
    }

    private static int alphaBand(Dataset raster) {
        for (int index = raster.GetRasterCount(); index >= 1; index--) {
            Band band = raster.GetRasterBand(index);
            try {
                if (band.GetColorInterpretation() == gdalconstConstants.GCI_AlphaBand) {
                    return index;
                }
            } finally {
                band.delete();
            }
        }
        return 0;
    }

    /** GDAL 裁剪面有孔洞时也可能忽略独立掩膜，统一以源 Alpha 传递有效性。 */
    private static boolean needsUnifiedAlpha(Dataset source, int alpha) {
        for (int index = 1; index <= source.GetRasterCount(); index++) {
            if (index == alpha) {
                continue;
            }
            Band band = source.GetRasterBand(index);
            try {
                int flags = band.GetMaskFlags();
                boolean explicitMask =
                        (flags
                                        & (gdalconstConstants.GMF_ALL_VALID
                                                | gdalconstConstants.GMF_NODATA
                                                | gdalconstConstants.GMF_ALPHA))
                                == 0;
                if (explicitMask
                        || gdal.GetDataTypeName(band.GetRasterDataType()).contains("Float")) {
                    return true;
                }
            } finally {
                band.delete();
            }
        }
        return false;
    }

    private static Dataset withUnifiedMask(
            Dataset source, int alpha, Path directory, int sourceIndex) {
        String base = "validity-" + sourceIndex;
        Path maskPath = directory.resolve(base + ".tif");
        int width = source.GetRasterXSize();
        int height = source.GetRasterYSize();
        int alphaType = gdalconstConstants.GDT_Byte;
        var driver = gdal.GetDriverByName("GTiff");
        Dataset maskRaster;
        try {
            maskRaster =
                    driver.Create(
                            maskPath.toString(),
                            width,
                            height,
                            1,
                            alphaType,
                            new String[] {"TILED=YES", "COMPRESS=DEFLATE", "BIGTIFF=IF_SAFER"});
        } finally {
            driver.delete();
        }
        if (maskRaster == null) {
            throw new IllegalStateException("无法创建源像元有效性掩膜");
        }
        try {
            writeValidity(source, alpha, maskRaster);
            check(maskRaster.Close(), "关闭源像元有效性掩膜失败");
        } finally {
            maskRaster.delete();
        }

        var arguments = new Vector<>(List.of("-of", "VRT", "-mask", "none", "-a_nodata", "none"));
        for (int index = 1; index <= source.GetRasterCount(); index++) {
            if (index != alpha) {
                arguments.addAll(List.of("-b", Integer.toString(index)));
            }
        }
        var options = new TranslateOptions(arguments);
        Path viewPath = directory.resolve(base + ".vrt");
        Dataset view;
        try {
            view = gdal.Translate(viewPath.toString(), source, options);
        } finally {
            options.delete();
        }
        if (view == null) {
            throw new IllegalStateException("无法准备裁剪栅格波段");
        }
        try {
            check(view.AddBand(alphaType), "无法为裁剪栅格添加有效性 Alpha");
            Band opacity = view.GetRasterBand(view.GetRasterCount());
            try {
                String alphaSource =
                        "<SimpleSource><SourceFilename relativeToVRT=\"1\">"
                                + maskPath.getFileName()
                                + "</SourceFilename><SourceBand>1</SourceBand></SimpleSource>";
                check(
                        opacity.SetColorInterpretation(gdalconstConstants.GCI_AlphaBand),
                        "无法设置裁剪栅格 Alpha");
                check(
                        opacity.SetMetadataItem("source_0", alphaSource, "new_vrt_sources"),
                        "无法关联源有效性 Alpha");
            } finally {
                opacity.delete();
            }
            // 重新打开已保存的 VRT，让 GDAL 以 VRT 所在目录解析掩膜的相对路径。
            check(view.Close(), "无法保存裁剪栅格的有效性定义");
        } finally {
            view.delete();
        }
        Dataset reopened =
                gdal.OpenEx(
                        viewPath.toString(),
                        gdalconstConstants.OF_RASTER | gdalconstConstants.OF_READONLY,
                        new Vector<>(List.of("VRT")));
        if (reopened == null) {
            throw new IllegalStateException("无法读取裁剪栅格的有效性定义");
        }
        return reopened;
    }

    /** 分块合并波段 NoData、独立掩膜和源 Alpha，供两条裁剪路径复用。 */
    private static final class PixelValidity implements AutoCloseable {
        private final Band[] data;
        private final Band[] masks;
        private final Double[] noData;
        private final int[] sampleTypes;
        private final Band alpha;
        private final byte[] maskValues = new byte[SCAN_BLOCK * SCAN_BLOCK];
        private final double[] samples = new double[SCAN_BLOCK * SCAN_BLOCK * 2];

        PixelValidity(Dataset source, int alphaIndex) {
            int count = source.GetRasterCount();
            data = new Band[count];
            masks = new Band[count];
            noData = new Double[count];
            sampleTypes = new int[count];
            alpha = alphaIndex == 0 ? null : source.GetRasterBand(alphaIndex);
            try {
                for (int index = 0; index < count; index++) {
                    if (index + 1 == alphaIndex) {
                        continue;
                    }
                    Band band = source.GetRasterBand(index + 1);
                    data[index] = band;
                    int flags = band.GetMaskFlags();
                    if ((flags & gdalconstConstants.GMF_ALL_VALID) == 0) {
                        masks[index] = band.GetMaskBand();
                    }
                    if ((flags & gdalconstConstants.GMF_NODATA) == 0) {
                        Double[] value = new Double[1];
                        band.GetNoDataValue(value);
                        noData[index] = value[0];
                    }
                    int type = band.GetRasterDataType();
                    if (noData[index] != null
                            && (type == gdalconstConstants.GDT_Int64
                                    || type == gdalconstConstants.GDT_UInt64)) {
                        throw new IllegalArgumentException("64 位整数栅格同时含独立掩膜和 NoData，无法精确判定有效像元");
                    }
                    if (noData[index] != null || gdal.GetDataTypeName(type).contains("Float")) {
                        sampleTypes[index] =
                                gdal.DataTypeIsComplex(type) != 0
                                        ? gdalconstConstants.GDT_CFloat64
                                        : gdalconstConstants.GDT_Float64;
                    }
                }
            } catch (RuntimeException ex) {
                close();
                throw ex;
            }
        }

        void read(int x, int y, int columns, int rows, byte[] valid) {
            int pixels = columns * rows;
            Arrays.fill(valid, 0, pixels, (byte) 0);
            for (int index = 0; index < data.length; index++) {
                Band band = data[index], mask = masks[index];
                if (band == null) {
                    continue;
                }
                if (mask != null) {
                    check(mask.ReadRaster(x, y, columns, rows, maskValues), "无法读取栅格有效性掩膜");
                }
                int sampleType = sampleTypes[index];
                if (sampleType != 0) {
                    check(
                            band.ReadRaster(
                                    x, y, columns, rows, columns, rows, sampleType, samples),
                            "无法读取栅格有效性数值");
                }
                boolean complex = sampleType == gdalconstConstants.GDT_CFloat64;
                Double missing = noData[index];
                for (int pixel = 0; pixel < pixels; pixel++) {
                    if (mask != null && maskValues[pixel] == 0) {
                        continue;
                    }
                    int component = complex ? pixel * 2 : pixel;
                    if (sampleType != 0
                            && (!Double.isFinite(samples[component])
                                    || (complex && !Double.isFinite(samples[component + 1]))
                                    || (missing != null && samples[component] == missing))) {
                        continue;
                    }
                    valid[pixel] = (byte) 255;
                }
            }
            if (alpha != null) {
                check(alpha.ReadRaster(x, y, columns, rows, samples), "无法读取源 Alpha");
                for (int pixel = 0; pixel < pixels; pixel++) {
                    if (valid[pixel] == 0
                            || !Double.isFinite(samples[pixel])
                            || samples[pixel] <= 0) {
                        valid[pixel] = 0;
                        samples[pixel] = 0;
                    }
                }
            }
        }

        @Override
        public void close() {
            if (alpha != null) {
                alpha.delete();
            }
            for (Band mask : masks) {
                if (mask != null) {
                    mask.delete();
                }
            }
            for (Band band : data) {
                if (band != null) {
                    band.delete();
                }
            }
        }
    }

    private static void writeValidity(Dataset source, int alpha, Dataset maskRaster) {
        Band target = maskRaster.GetRasterBand(1);
        int width = source.GetRasterXSize(), height = source.GetRasterYSize();
        byte[] valid = new byte[SCAN_BLOCK * SCAN_BLOCK];
        try (var validity = new PixelValidity(source, alpha)) {
            for (int y = 0; y < height; ) {
                int rows = Math.min(SCAN_BLOCK, height - y);
                for (int x = 0; x < width; ) {
                    int columns = Math.min(SCAN_BLOCK, width - x);
                    validity.read(x, y, columns, rows, valid);
                    check(target.WriteRaster(x, y, columns, rows, valid), "无法写入统一有效性 Alpha");
                    x += columns;
                }
                y += rows;
            }
        } finally {
            target.delete();
        }
    }

    /** 每个原网格组由 GDAL 按该组像元尺寸估算目标网格，并用最近邻取样。 */
    private static ObjectNode warpGroup(
            List<Source> group,
            String targetCode,
            SpatialReference targetCrs,
            SpatialReference geographic,
            Geometry boundary,
            boolean wholeWorld,
            Path output,
            ObjectMapper json,
            Consumer<ProgressStage> progress)
            throws IOException {
        double[] selected = {
            Double.NEGATIVE_INFINITY,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
            Double.POSITIVE_INFINITY
        };
        if (!wholeWorld) {
            Geometry projected = projectBoundary(boundary, geographic, targetCrs);
            try {
                projected.GetEnvelope(selected);
            } finally {
                projected.delete();
            }
            if (!Arrays.stream(selected).allMatch(Double::isFinite)) {
                throw new IllegalArgumentException("裁剪边界在输出坐标系内没有有效范围");
            }
        }
        List<Source> contributors = new ArrayList<>();
        double west = Double.POSITIVE_INFINITY, south = Double.POSITIVE_INFINITY;
        double east = Double.NEGATIVE_INFINITY, north = Double.NEGATIVE_INFINITY;
        double[] targetGrid = null;
        String sourceWkt = group.getFirst().crs().ExportToWkt();
        for (Source source : group) {
            Dataset suggested =
                    gdal.AutoCreateWarpedVRT(
                            source.raster(),
                            sourceWkt,
                            targetCode,
                            gdalconstConstants.GRA_NearestNeighbour);
            if (suggested == null) {
                throw new IllegalArgumentException("无法推算所选坐标系的像元网格");
            }
            try {
                double[] grid = suggested.GetGeoTransform();
                double left = Math.max(selected[0], grid[0]);
                double right =
                        Math.min(selected[1], grid[0] + grid[1] * suggested.GetRasterXSize());
                double top = Math.min(selected[3], grid[3]);
                double bottom =
                        Math.max(selected[2], grid[3] + grid[5] * suggested.GetRasterYSize());
                if (!(left < right && bottom < top)) {
                    continue;
                }
                if (targetGrid == null) {
                    targetGrid = grid;
                }
                contributors.add(source);
                west = Math.min(west, left);
                south = Math.min(south, bottom);
                east = Math.max(east, right);
                north = Math.max(north, top);
            } finally {
                suggested.delete();
            }
        }
        if (contributors.isEmpty()) {
            return null;
        }
        group = contributors;
        Path cutline = output.resolveSibling(output.getFileName() + ".geojson");
        if (!wholeWorld) {
            Geometry aligned = boundary;
            try {
                // GDAL 会将裁剪边界反算到源网格，先对齐 WGS84 图幅使用的经度域。
                if (geographic.IsSame(group.getFirst().crs()) != 0) {
                    aligned = alignLongitude(boundary, group);
                }
                if (aligned.IsEmpty() || aligned.GetArea() <= 0) {
                    return null;
                }
                Files.writeString(
                        cutline,
                        aligned.ExportToJson(new Vector<>(List.of("SIGNIFICANT_FIGURES=17"))));
            } finally {
                if (aligned != boundary) {
                    aligned.delete();
                }
            }
        }
        Dataset[] sources = new Dataset[group.size()];
        boolean useAlpha =
                group.getFirst().alpha() != 0
                        || group.stream()
                                .anyMatch(
                                        source ->
                                                needsUnifiedAlpha(source.raster(), source.alpha()));
        try {
            for (int index = 0; index < group.size(); index++) {
                Source source = group.get(index);
                // 重投影使用二值有效性，避免在重叠区域混合数据值。
                sources[index] =
                        useAlpha
                                ? withUnifiedMask(
                                        source.raster(), source.alpha(), output.getParent(), index)
                                : source.raster();
            }
            var arguments = new Vector<>(TIFF_OPTIONS);
            // 以组内首个源的建议网格为基准，移动选区时保持像元尺寸和网格原点对齐。
            double originX = targetGrid[0], originY = targetGrid[3];
            double resolutionX = targetGrid[1], resolutionY = -targetGrid[5];
            if (!(resolutionX > 0 && resolutionY > 0)
                    || !Double.isFinite(resolutionX + resolutionY)) {
                throw new IllegalArgumentException("无法推算所选坐标系的像元尺寸");
            }
            west = originX + Math.floor((west - originX) / resolutionX) * resolutionX;
            east = originX + Math.ceil((east - originX) / resolutionX) * resolutionX;
            north = originY - Math.floor((originY - north) / resolutionY) * resolutionY;
            south = originY - Math.ceil((originY - south) / resolutionY) * resolutionY;
            if (!wholeWorld) {
                arguments.addAll(
                        List.of("-cutline", cutline.toString(), "-cutline_srs", "EPSG:4326"));
            }
            arguments.addAll(
                    List.of(
                            "-s_srs",
                            sourceWkt,
                            "-t_srs",
                            targetCode,
                            "-r",
                            "near",
                            "-te",
                            Double.toString(west),
                            Double.toString(south),
                            Double.toString(east),
                            Double.toString(north),
                            "-tr",
                            Double.toString(resolutionX),
                            Double.toString(resolutionY),
                            "-dstalpha",
                            "-dstnodata",
                            "None",
                            "-wo",
                            "INIT_DEST=0",
                            "-ovr",
                            "NONE",
                            "-novshift",
                            "-et",
                            "0"));
            if (useAlpha) {
                arguments.add("-srcalpha");
            }
            var options = new WarpOptions(arguments);
            var callback =
                    new ProgressCallback() {
                        @Override
                        public int run(double completed, String detail) {
                            if (Double.isFinite(completed)) {
                                progress.accept(
                                        ProgressStage.determinate(
                                                "CLIP_WARP",
                                                "按分辨率组重投影并裁剪",
                                                Math.max(
                                                        0,
                                                        Math.min(
                                                                1000,
                                                                Math.round(completed * 1000))),
                                                1000,
                                                ProgressUnit.OPERATION));
                            }
                            return 1;
                        }
                    };
            try {
                Dataset warped = gdal.Warp(output.toString(), sources, options, callback);
                if (warped == null) {
                    throw new IllegalStateException("GDAL 没有生成裁剪输出：" + gdal.GetLastErrorMsg());
                }
                try {
                    Band alpha = warped.GetRasterBand(warped.GetRasterCount());
                    Window window;
                    try {
                        if (alpha.GetColorInterpretation() != gdalconstConstants.GCI_AlphaBand) {
                            throw new IllegalStateException("裁剪输出缺少有效性 Alpha");
                        }
                        window =
                                validWindow(
                                        alpha, warped.GetRasterXSize(), warped.GetRasterYSize());
                    } finally {
                        alpha.delete();
                    }
                    if (window != null) {
                        return trimResult(warped, window, output, sources.length, json);
                    }
                    check(warped.Close(), "关闭空裁剪结果失败");
                } finally {
                    warped.delete();
                }
                Files.delete(output);
                return null;
            } finally {
                callback.delete();
                options.delete();
            }
        } finally {
            if (useAlpha) {
                for (Dataset source : sources) {
                    if (source != null) {
                        source.delete();
                    }
                }
                for (int index = 0; index < sources.length; index++) {
                    Files.deleteIfExists(output.resolveSibling("validity-" + index + ".vrt"));
                    Files.deleteIfExists(output.resolveSibling("validity-" + index + ".tif"));
                }
            }
        }
    }

    /** 使用整数像元窗口移除外部空白，保留网格、波段和内部掩膜。 */
    private static ObjectNode trimResult(
            Dataset raster, Window window, Path output, int sources, ObjectMapper json)
            throws IOException {
        if (window.width() == raster.GetRasterXSize()
                && window.height() == raster.GetRasterYSize()) {
            check(raster.Close(), "关闭裁剪 GeoTIFF 失败");
        } else {
            Path trimmed = output.resolveSibling(output.getFileName() + ".trimmed.tif");
            var arguments = new Vector<>(TIFF_OPTIONS);
            arguments.addAll(
                    List.of(
                            "-srcwin",
                            Integer.toString(window.x()),
                            Integer.toString(window.y()),
                            Integer.toString(window.width()),
                            Integer.toString(window.height())));
            var options = new TranslateOptions(arguments);
            try {
                Dataset result = gdal.Translate(trimmed.toString(), raster, options);
                if (result == null) {
                    throw new IllegalStateException("无法收紧栅格有效范围");
                }
                try {
                    check(result.Close(), "关闭收紧后的 GeoTIFF 失败");
                } finally {
                    result.delete();
                }
            } finally {
                options.delete();
            }
            check(raster.Close(), "关闭裁剪 GeoTIFF 失败");
            Files.move(trimmed, output, StandardCopyOption.REPLACE_EXISTING);
        }
        return json.createObjectNode()
                .put("sourceCount", sources)
                .put("width", window.width())
                .put("height", window.height());
    }

    private static Window validWindow(Band mask, int width, int height) {
        int left = width, top = height, right = -1, bottom = -1;
        double[] values = new double[SCAN_BLOCK * SCAN_BLOCK];
        for (int y = 0; y < height; ) {
            int rows = Math.min(SCAN_BLOCK, height - y);
            for (int x = 0; x < width; ) {
                int columns = Math.min(SCAN_BLOCK, width - x);
                check(mask.ReadRaster(x, y, columns, rows, values), "无法读取输出有效性掩膜");
                for (int row = 0; row < rows; row++) {
                    for (int column = 0; column < columns; column++) {
                        if (!(values[row * columns + column] > 0)) {
                            continue;
                        }
                        left = Math.min(left, x + column);
                        right = Math.max(right, x + column);
                        top = Math.min(top, y + row);
                        bottom = Math.max(bottom, y + row);
                    }
                }
                x += columns;
            }
            y += rows;
        }
        if (right < 0) {
            return null;
        }
        return new Window(left, top, right - left + 1, bottom - top + 1);
    }

    private static void check(int status, String message) {
        if (status != gdalconstConstants.CE_None) {
            throw new IllegalStateException(message);
        }
    }
}
