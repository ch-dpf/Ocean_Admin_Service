package org.ocean.admin.gis.service;

import org.gdal.gdal.gdal;
import org.gdal.ogr.Geometry;
import org.gdal.ogr.GeomTransformer;
import org.gdal.ogr.Layer;
import org.gdal.ogr.PreparedGeometry;
import org.gdal.ogr.ogr;
import org.gdal.osr.CoordinateTransformation;
import org.gdal.osr.SpatialReference;
import org.gdal.osr.osrConstants;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.ocean.admin.gis.util.GeoJsonFeatureReader;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Vector;
import java.util.function.Consumer;

/** 在隔离进程中裁剪各格式导入时生成的矢量快照，逐要素写出同一个 GeoJSON。 */
final class GdalVectorClipExporter {
    private static final int ANY_DIMENSION = -1;
    private static final int LINE_DIMENSION = 1;
    private static final int AREA_DIMENSION = 2;

    private GdalVectorClipExporter() {}

    /** 边界持有几何本体，须先释放空间索引，再释放原生几何。 */
    private record Boundary(Geometry geometry, PreparedGeometry prepared, int dimension)
            implements AutoCloseable {
        @Override
        public void close() {
            prepared.delete();
            geometry.delete();
        }
    }

    static ObjectNode execute(
            JsonNode request, Path directory, ObjectMapper json, Consumer<ProgressStage> progress)
            throws IOException {
        boolean preview = "VECTOR_CLIP_PREVIEW".equals(request.path("packageOperation").asText());
        JsonNode inputs = request.path("inputs");
        if (!inputs.isArray()) {
            throw new IllegalArgumentException("裁剪输入源无效");
        }
        progress.accept(ProgressStage.indeterminate("CLIP_CUTLINE", "整理裁剪边界"));
        boolean rectangle = request.path("rectangle").asBoolean();
        List<Boundary> boundaries = new ArrayList<>(2);
        SpatialReference geographic = new SpatialReference();
        try {
            JsonNode cutline = request.path("cutline");
            if (rectangle) {
                boundaries.add(
                        prepareBoundary(
                                GdalClipExporter.buildCutline(cutline, directory, json),
                                ANY_DIMENSION));
            } else {
                readUploadedBoundaries(cutline, directory, json, boundaries);
            }
            if (geographic.ImportFromEPSG(4326) != 0) {
                throw new IllegalStateException("无法初始化 WGS84 坐标系");
            }
            geographic.SetAxisMappingStrategy(osrConstants.OAMS_TRADITIONAL_GIS_ORDER);
            double[] extent = extentOf(boundaries);
            if (preview) {
                ObjectNode result = json.createObjectNode();
                ArrayNode matched = result.putArray("matched");
                ArrayNode skipped = result.putArray("skipped");
                for (JsonNode input : inputs) {
                    String id = input.path("fileId").asText();
                    try {
                        if (readSource(input, directory, boundaries, extent, geographic, null, json)
                                > 0) {
                            matched.add(id);
                        }
                    } catch (RuntimeException ex) {
                        String reason =
                                ex instanceof IllegalArgumentException
                                        ? ex.getMessage()
                                        : "无法读取或转换原始矢量快照";
                        skipped.addObject().put("id", id).put("reason", reason);
                    } finally {
                        gdal.ErrorReset();
                    }
                }
                return result;
            }

            Path output = Path.of(request.path("output").asText()).toAbsolutePath().normalize();
            if (!directory.equals(output.getParent())
                    || !"clip-output.geojson".equals(output.getFileName().toString())) {
                throw new IllegalArgumentException("裁剪输出路径无效");
            }
            long featureCount = 0;
            int sourceCount = 0;
            try (var stream = Files.newOutputStream(output, StandardOpenOption.CREATE_NEW);
                    JsonGenerator writer = json.createGenerator(stream)) {
                writer.writeStartObject().writeStringProperty("type", "FeatureCollection");
                writer.writeName("features").writeStartArray();
                int processed = 0;
                for (JsonNode input : inputs) {
                    long count =
                            readSource(
                                    input, directory, boundaries, extent, geographic, writer, json);
                    featureCount += count;
                    if (count > 0) {
                        sourceCount++;
                    }
                    progress.accept(
                            ProgressStage.determinate(
                                    "VECTOR_CLIP",
                                    "裁剪原始矢量要素",
                                    ++processed,
                                    inputs.size(),
                                    ProgressUnit.FILE));
                }
                writer.writeEndArray().writeEndObject();
            }
            if (featureCount == 0) {
                throw new IllegalArgumentException(rectangle ? "裁剪范围内没有矢量要素" : "没有与上传边界重合的线段或相交的面");
            }
            return json.createObjectNode()
                    .put("sourceCount", sourceCount)
                    .put("featureCount", featureCount);
        } finally {
            boundaries.forEach(Boundary::close);
            geographic.delete();
        }
    }

    /** 上传边界已由服务端校验为 WGS84，经纬度直接参与求交。 */
    private static void readUploadedBoundaries(
            JsonNode cutline, Path directory, ObjectMapper json, List<Boundary> boundaries) {
        Path path = Path.of(cutline.path("file").asText()).toAbsolutePath().normalize();
        if (!directory.equals(path.getParent())
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("裁剪边界文件无效");
        }
        Geometry lines = new Geometry(ogr.wkbMultiLineString);
        Geometry areas = new Geometry(ogr.wkbMultiPolygon);
        try {
            try (var parser = GeoJsonFeatureReader.openImport(path)) {
                JsonNode collection = json.readTree(parser);
                for (JsonNode feature : collection.path("features")) {
                    JsonNode node = feature.path("geometry");
                    Geometry geometry = ogr.CreateGeometryFromJson(json.writeValueAsString(node));
                    if (geometry == null) {
                        throw new IllegalArgumentException("无法读取裁剪边界的几何");
                    }
                    Geometry repaired = null;
                    try {
                        switch (ogr.GT_Flatten(geometry.GetGeometryType())) {
                            case ogr.wkbLineString, ogr.wkbMultiLineString ->
                                    collectDimension(geometry, lines, LINE_DIMENSION);
                            case ogr.wkbPolygon, ogr.wkbMultiPolygon -> {
                                repaired = repair(geometry);
                                collectDimension(repaired, areas, AREA_DIMENSION);
                            }
                            default -> throw new IllegalArgumentException("请使用线或面作为裁剪边界");
                        }
                    } finally {
                        if (repaired != null && repaired != geometry) {
                            repaired.delete();
                        }
                        geometry.delete();
                    }
                }
            }
            // 同类边界先联合，避免重叠的上传要素重复导出同一段或同一片面。
            if (!lines.IsEmpty()) {
                boundaries.add(prepareBoundary(lines.UnaryUnion(), LINE_DIMENSION));
            }
            if (!areas.IsEmpty()) {
                boundaries.add(prepareBoundary(areas.UnaryUnion(), AREA_DIMENSION));
            }
            if (boundaries.isEmpty()) {
                throw new IllegalArgumentException("裁剪边界没有有效的线或面");
            }
        } finally {
            lines.delete();
            areas.delete();
        }
    }

    private static Boundary prepareBoundary(Geometry geometry, int dimension) {
        if (geometry == null) {
            throw new IllegalArgumentException("无法合并裁剪边界");
        }
        try {
            if (geometry.IsEmpty()) {
                throw new IllegalArgumentException("裁剪边界为空");
            }
            PreparedGeometry prepared = geometry.CreatePreparedGeometry();
            if (prepared == null) {
                throw new IllegalStateException("无法准备裁剪边界");
            }
            return new Boundary(geometry, prepared, dimension);
        } catch (RuntimeException ex) {
            geometry.delete();
            throw ex;
        }
    }

    /** 合并边界外包框供原始快照粗筛，实际输出仍由各类边界精确求交。 */
    private static double[] extentOf(List<Boundary> boundaries) {
        double[] extent = {
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY,
            Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY
        };
        double[] bounds = new double[4];
        for (Boundary boundary : boundaries) {
            boundary.geometry().GetEnvelope(bounds);
            extent[0] = Math.min(extent[0], bounds[0]);
            extent[1] = Math.max(extent[1], bounds[1]);
            extent[2] = Math.min(extent[2], bounds[2]);
            extent[3] = Math.max(extent[3], bounds[3]);
        }
        return extent;
    }

    /** 有一条要素能被同一套裁剪规则选中，即可确认整个来源命中。 */
    private static long readSource(
            JsonNode input,
            Path directory,
            List<Boundary> boundaries,
            double[] extent,
            SpatialReference geographic,
            JsonGenerator writer,
            ObjectMapper json) {
        Path path = Path.of(input.path("path").asText()).toAbsolutePath().normalize();
        if (!directory.resolve("source").equals(path.getParent())
                || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("裁剪快照不在受控目录或不可读取");
        }
        var source = ogr.Open(path.toString(), 0);
        if (source == null) {
            throw new IllegalArgumentException("矢量原始快照不可读取");
        }
        long written = 0;
        try {
            if (!input.path("layers").isArray() || input.path("layers").isEmpty()) {
                throw new IllegalArgumentException("矢量原始快照缺少图层信息");
            }
            for (JsonNode description : input.path("layers")) {
                String table = description.path("table").asText();
                Layer layer = source.GetLayerByName(table);
                if (layer == null) {
                    throw new IllegalArgumentException("矢量原始快照缺少已登记图层");
                }
                try {
                    ObjectNode provenance =
                            json.createObjectNode()
                                    .put("fileId", input.path("fileId").asText())
                                    .put("format", input.path("format").asText())
                                    .put("layer", description.path("name").asText())
                                    .put("layerKey", table);
                    written +=
                            readLayer(
                                    layer,
                                    description.path("sourceCrs").asText(null),
                                    provenance,
                                    boundaries,
                                    extent,
                                    geographic,
                                    writer,
                                    json);
                    if (writer == null && written > 0) {
                        return written;
                    }
                } finally {
                    layer.delete();
                }
            }
        } finally {
            source.delete();
        }
        return written;
    }

    private static long readLayer(
            Layer layer,
            String crs,
            ObjectNode provenance,
            List<Boundary> boundaries,
            double[] extent,
            SpatialReference geographic,
            JsonGenerator writer,
            ObjectMapper json) {
        SpatialReference sourceCrs = new SpatialReference();
        CoordinateTransformation transform = null;
        GeomTransformer transformer = null;
        try {
            if (crs != null) {
                if (sourceCrs.SetFromUserInput(crs) != 0) {
                    throw new IllegalArgumentException("原始图层坐标系无法解析");
                }
                sourceCrs.SetAxisMappingStrategy(osrConstants.OAMS_TRADITIONAL_GIS_ORDER);
                if (sourceCrs.IsSame(geographic) == 1) {
                    // 同坐标系可直接使用快照的空间索引。其他投影逐条转换，避免反算外包框遗漏要素。
                    layer.SetSpatialFilterRect(extent[0], extent[2], extent[1], extent[3]);
                } else {
                    transform = new CoordinateTransformation(sourceCrs, geographic);
                    transformer =
                            new GeomTransformer(
                                    transform, new Vector<>(List.of("WRAPDATELINE=YES")));
                }
            }
            long count = 0;
            org.gdal.ogr.Feature row;
            while ((row = layer.GetNextFeature()) != null) {
                try {
                    Geometry shape = row.GetGeometryRef();
                    if (shape == null || shape.IsEmpty()) {
                        continue;
                    }
                    if (crs == null) {
                        throw new IllegalArgumentException(
                                "原始图层缺少坐标系，无法裁剪：" + provenance.path("layer").asText());
                    }
                    JsonNode geometry = clip(shape, boundaries, transformer, json);
                    if (geometry == null) {
                        continue;
                    }
                    if (writer == null) {
                        return 1;
                    }
                    JsonNode original =
                            GeoJsonFeatureReader.readImportedJson(
                                    json, row.GetFieldAsString("feature_json"));
                    ObjectNode feature = json.createObjectNode().put("type", "Feature");
                    feature.set("geometry", geometry);
                    feature.set(
                            "properties",
                            original.path("properties").isObject()
                                    ? original.path("properties")
                                    : json.nullNode());
                    ObjectNode origin =
                            provenance.deepCopy().put("rowId", Long.toString(row.GetFID()));
                    if (original.hasNonNull("id")) {
                        origin.set("featureId", original.get("id"));
                    }
                    feature.set("source", origin);
                    json.writeTree(writer, feature);
                    count++;
                } finally {
                    row.delete();
                }
            }
            return count;
        } finally {
            if (transformer != null) {
                transformer.delete();
            }
            if (transform != null) {
                transform.delete();
            }
            sourceCrs.delete();
        }
    }

    private static JsonNode clip(
            Geometry shape,
            List<Boundary> boundaries,
            GeomTransformer transformer,
            ObjectMapper json) {
        Geometry linear = shape.GetLinearGeometry(1);
        Geometry projected = null;
        try {
            if (linear == null) {
                throw new IllegalArgumentException("原始要素几何无法线性化");
            }
            projected = transformer == null ? linear : transformer.Transform(linear);
            if (projected == null) {
                throw new IllegalArgumentException("原始要素无法转换到 WGS84");
            }
            if (projected.IsEmpty()) {
                return null;
            }
            if (boundaries.getFirst().dimension() == ANY_DIMENSION) {
                return intersect(projected, boundaries.getFirst(), json);
            }

            boolean mixed =
                    ogr.GT_Flatten(projected.GetGeometryType()) == ogr.wkbGeometryCollection;
            var matches = json.createArrayNode();
            for (Boundary boundary : boundaries) {
                int dimension = boundary.dimension();
                if (!mixed && projected.GetDimension() != dimension) {
                    continue;
                }
                Geometry parts = null;
                try {
                    Geometry candidate = projected;
                    if (mixed) {
                        parts =
                                new Geometry(
                                        dimension == LINE_DIMENSION
                                                ? ogr.wkbMultiLineString
                                                : ogr.wkbMultiPolygon);
                        collectDimension(projected, parts, dimension);
                        if (parts.IsEmpty()) {
                            continue;
                        }
                        candidate = parts;
                    }
                    JsonNode match = intersect(candidate, boundary, json);
                    if (match != null) {
                        matches.add(match);
                    }
                } finally {
                    if (parts != null) {
                        parts.delete();
                    }
                }
            }
            if (matches.isEmpty()) {
                return null;
            }
            if (matches.size() == 1) {
                return matches.get(0);
            }
            return json.createObjectNode()
                    .put("type", "GeometryCollection")
                    .set("geometries", matches);
        } finally {
            if (projected != null && projected != linear) {
                projected.delete();
            }
            if (linear != null) {
                linear.delete();
            }
        }
    }

    private static JsonNode intersect(Geometry candidate, Boundary boundary, ObjectMapper json) {
        Geometry repaired = repair(candidate);
        Geometry intersection = null;
        Geometry parts = null;
        try {
            if (!boundary.prepared().Intersects(repaired)) {
                return null;
            }
            Geometry result = repaired;
            if (!boundary.prepared().Contains(repaired)) {
                intersection = repaired.Intersection(boundary.geometry());
                if (intersection == null) {
                    throw new IllegalArgumentException("原始要素与裁剪边界求交失败");
                }
                result = intersection;
            }
            if (result.IsEmpty()) {
                return null;
            }
            int dimension = boundary.dimension();
            if (dimension != ANY_DIMENSION) {
                // 求交可能同时返回重合段和交叉点，或相交面和接触边。
                if (ogr.GT_Flatten(result.GetGeometryType()) == ogr.wkbGeometryCollection) {
                    parts =
                            new Geometry(
                                    dimension == LINE_DIMENSION
                                            ? ogr.wkbMultiLineString
                                            : ogr.wkbMultiPolygon);
                    collectDimension(result, parts, dimension);
                    result = parts;
                }
                if (result.GetDimension() != dimension || !hasMeasure(result, dimension)) {
                    return null;
                }
            }
            result.SetMeasured(0);
            JsonNode geometry =
                    json.readTree(
                            result.ExportToJson(new Vector<>(List.of("SIGNIFICANT_FIGURES=17"))));
            orientPolygonRings(geometry);
            return geometry;
        } finally {
            if (parts != null) {
                parts.delete();
            }
            if (intersection != null) {
                intersection.delete();
            }
            if (repaired != candidate) {
                repaired.delete();
            }
        }
    }

    private static Geometry repair(Geometry geometry) {
        if (geometry.IsValid()) {
            return geometry;
        }
        Geometry repaired = geometry.MakeValid();
        if (repaired == null) {
            throw new IllegalArgumentException("几何无效且无法修复");
        }
        return repaired;
    }

    /** 只收集有长度的线或有面积的面，保留同一源要素的多个相交部分。 */
    private static void collectDimension(Geometry source, Geometry target, int dimension) {
        if (source.IsEmpty()) {
            return;
        }
        switch (ogr.GT_Flatten(source.GetGeometryType())) {
            case ogr.wkbMultiLineString, ogr.wkbMultiPolygon, ogr.wkbGeometryCollection -> {
                for (int index = 0; index < source.GetGeometryCount(); index++) {
                    collectDimension(source.GetGeometryRef(index), target, dimension);
                }
            }
            case ogr.wkbLineString, ogr.wkbPolygon -> {
                if (source.GetDimension() == dimension
                        && hasMeasure(source, dimension)
                        && target.AddGeometry(source) != 0) {
                    throw new IllegalArgumentException("无法组合裁剪几何");
                }
            }
            default -> {}
        }
    }

    private static boolean hasMeasure(Geometry geometry, int dimension) {
        return dimension == LINE_DIMENSION ? geometry.Length() > 0 : geometry.GetArea() > 0;
    }

    /** GeoJSON 外环逆时针、内环顺时针。重排点顺序时保留原坐标值。 */
    private static void orientPolygonRings(JsonNode geometry) {
        switch (geometry.path("type").asText()) {
            case "Polygon" -> orientPolygon(geometry.path("coordinates"));
            case "MultiPolygon" ->
                    geometry.path("coordinates").forEach(GdalVectorClipExporter::orientPolygon);
            case "GeometryCollection" ->
                    geometry.path("geometries").forEach(GdalVectorClipExporter::orientPolygonRings);
            default -> {}
        }
    }

    private static void orientPolygon(JsonNode rings) {
        for (int index = 0; index < rings.size(); index++) {
            ArrayNode ring = (ArrayNode) rings.get(index);
            double area = 0;
            double originX = ring.path(0).path(0).asDouble();
            double originY = ring.path(0).path(1).asDouble();
            for (int point = 1; point < ring.size(); point++) {
                JsonNode a = ring.get(point - 1);
                JsonNode b = ring.get(point);
                area +=
                        (a.get(0).asDouble() - originX) * (b.get(1).asDouble() - originY)
                                - (b.get(0).asDouble() - originX) * (a.get(1).asDouble() - originY);
            }
            if ((index == 0 && area < 0) || (index > 0 && area > 0)) {
                for (int left = 0, right = ring.size() - 1; left < right; left++, right--) {
                    JsonNode first = ring.get(left);
                    ring.set(left, ring.get(right));
                    ring.set(right, first);
                }
            }
        }
    }
}
