package org.ocean.admin.gis.ingestion.vector;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.VectorIngestionReader;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.ocean.admin.gis.util.GeoJsonFeatureReader;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import org.locationtech.jts.geom.Envelope;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;

/** 直接流式读取 GeoJSON，OGR 转换所得的 GeoJSON 也使用相同的校验。 */
public final class GeoJsonIngestionReader implements VectorIngestionReader {
    @Override
    public GisFileFormat format() {
        return GisFileFormat.GEOJSON;
    }

    @Override
    public boolean readsGeoJsonDirectly() {
        return true;
    }

    @Override
    public ReadOptions readOptions(JsonNode options, String explicitSourceCrs) {
        return new ReadOptions(explicitSourceCrs);
    }

    public static ObjectNode describeSource(
            Path path,
            Runnable heartbeat,
            Consumer<ProgressStage> progress,
            GeoJsonFeatureReader geoJsonReader,
            ObjectMapper objectMapper)
            throws Exception {
        VectorDescription description = new VectorDescription();
        long totalBytes = Files.size(path);
        progress.accept(
                ProgressStage.determinate(
                        "GEOJSON_PARSING", "检查 GeoJSON 结构和要素", 0, totalBytes, ProgressUnit.BYTE));
        try (JsonParser parser = GeoJsonFeatureReader.openImport(path)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new ReadException("INVALID_GEOJSON", "GeoJSON 根节点必须为对象");
            }
            readGeoJsonObject(
                    parser,
                    description,
                    () -> {
                        heartbeat.run();
                        long offset = parser.currentLocation().getByteOffset();
                        if (offset >= 0) {
                            progress.accept(
                                    ProgressStage.determinate(
                                            "GEOJSON_PARSING",
                                            "检查 GeoJSON 结构和要素",
                                            Math.min(offset, totalBytes - 1),
                                            totalBytes,
                                            ProgressUnit.BYTE));
                        }
                    },
                    0,
                    geoJsonReader);
            if (parser.nextToken() != null) {
                throw new ReadException("INVALID_GEOJSON", "GeoJSON 根节点之后存在额外内容");
            }
        }
        ObjectNode result = objectMapper.createObjectNode();
        result.put("featureCount", description.features);
        result.set("geometryTypes", objectMapper.valueToTree(description.types));
        if (!description.bounds.isNull()) {
            result.putArray("sourceExtent")
                    .add(description.bounds.getMinX())
                    .add(description.bounds.getMinY())
                    .add(description.bounds.getMaxX())
                    .add(description.bounds.getMaxY());
        }
        if (description.declaredCrs != null) {
            result.put("declaredCrs", description.declaredCrs);
        }
        progress.accept(
                ProgressStage.determinate(
                        "GEOJSON_PARSING",
                        "GeoJSON 结构和要素检查完成",
                        totalBytes,
                        totalBytes,
                        ProgressUnit.BYTE));
        return result;
    }

    /** 流式读取几何坐标，跳过属性，不把整个大型 GeoJSON 加载进内存。 */
    private static void readGeoJsonObject(
            JsonParser parser,
            VectorDescription description,
            Runnable heartbeat,
            int depth,
            GeoJsonFeatureReader geoJsonReader)
            throws Exception {
        if (depth > 64) {
            throw new ReadException("INVALID_GEOJSON", "GeoJSON 嵌套层级过深");
        }
        heartbeat.run();
        String type = null;
        Set<String> members = new HashSet<>();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            if (parser.currentToken() != JsonToken.PROPERTY_NAME) {
                throw new ReadException("INVALID_GEOJSON", "GeoJSON 对象结构无效");
            }
            String name = parser.currentName();
            JsonToken value = parser.nextToken();
            switch (name) {
                case "type" -> {
                    if (value != JsonToken.VALUE_STRING) {
                        throw new ReadException("INVALID_GEOJSON", "GeoJSON type 必须为字符串");
                    }
                    type = parser.getString();
                }
                case "crs" -> {
                    try {
                        if (depth == 0 && description.declaredCrs != null) {
                            throw new IllegalArgumentException("文件顶层 crs 不能重复");
                        }
                        description.declaredCrs = geoJsonReader.readSourceCrs(parser, depth);
                    } catch (IllegalArgumentException ex) {
                        throw new ReadException("UNSUPPORTED_CRS", ex.getMessage());
                    }
                }
                case "features", "geometries" -> {
                    members.add(name);
                    if (value != JsonToken.START_ARRAY) {
                        throw new ReadException("INVALID_GEOJSON", name + " 必须为数组");
                    }
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        if (parser.currentToken() != JsonToken.START_OBJECT) {
                            throw new ReadException("INVALID_GEOJSON", "GeoJSON 数组成员必须为对象");
                        }
                        readGeoJsonObject(parser, description, heartbeat, depth + 1, geoJsonReader);
                    }
                }
                case "geometry" -> {
                    members.add(name);
                    if (value == JsonToken.START_OBJECT) {
                        readGeoJsonObject(parser, description, heartbeat, depth + 1, geoJsonReader);
                    } else if (value != JsonToken.VALUE_NULL) {
                        throw new ReadException("INVALID_GEOJSON", "geometry 必须为对象或 null");
                    }
                }
                case "coordinates" -> {
                    members.add(name);
                    if (value != JsonToken.START_ARRAY) {
                        throw new ReadException("INVALID_GEOJSON", "coordinates 必须为数组");
                    }
                    validateCoordinates(parser, heartbeat, description.bounds, 0);
                }
                default -> parser.skipChildren();
            }
        }
        if (type == null) {
            throw new ReadException("INVALID_GEOJSON", "GeoJSON 缺少 type");
        }
        switch (type) {
            case "FeatureCollection" -> requireMember(members, "features");
            case "Feature" -> {
                requireMember(members, "geometry");
                description.features++;
            }
            case "GeometryCollection" -> {
                requireMember(members, "geometries");
                description.types.add(type);
                if (depth == 0) {
                    description.features++;
                }
            }
            case "Point",
                    "MultiPoint",
                    "LineString",
                    "MultiLineString",
                    "Polygon",
                    "MultiPolygon" -> {
                requireMember(members, "coordinates");
                description.types.add(type);
                if (depth == 0) {
                    description.features++;
                }
            }
            default -> throw new ReadException("INVALID_GEOJSON", "未知 GeoJSON 类型: " + type);
        }
    }

    private static void requireMember(Set<String> members, String member) {
        if (members.size() != 1 || !members.contains(member)) {
            throw new ReadException("INVALID_GEOJSON", "GeoJSON 几何成员与 type 不匹配");
        }
    }

    private static void validateCoordinates(JsonParser parser, Runnable heartbeat, Envelope bounds, int depth)
            throws Exception {
        if (depth > 8) {
            throw new ReadException("INVALID_GEOJSON", "坐标数组嵌套过深");
        }
        heartbeat.run();
        int count = 0;
        double longitude = 0;
        double latitude = 0;
        boolean nested = false;
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (parser.currentToken() == JsonToken.START_ARRAY) {
                if (count > 0) {
                    throw new ReadException("INVALID_GEOJSON", "坐标数组结构不一致");
                }
                nested = true;
                validateCoordinates(parser, heartbeat, bounds, depth + 1);
            } else if (parser.currentToken() != null
                    && parser.currentToken().isNumeric()
                    && !nested) {
                double coordinate = parser.getDoubleValue();
                if (!Double.isFinite(coordinate)) {
                    throw new ReadException("INVALID_GEOJSON", "坐标必须为有限数值");
                }
                if (count == 0) {
                    longitude = coordinate;
                }
                if (count == 1) {
                    latitude = coordinate;
                }
                count++;
            } else {
                throw new ReadException("INVALID_GEOJSON", "坐标数组必须只包含坐标或子数组");
            }
        }
        if (count == 0) {
            return;
        }
        if (count < 2 || longitude < -180 || longitude > 180 || latitude < -90 || latitude > 90) {
            throw new ReadException("INVALID_GEOJSON", "GeoJSON 坐标必须为合法的经度/纬度");
        }
        bounds.expandToInclude(longitude, latitude);
    }

    private static final class VectorDescription {
        private final Envelope bounds = new Envelope();
        private final Set<String> types = new TreeSet<>();
        private long features;
        private String declaredCrs;
    }

    public static final class ReadException extends RuntimeException {
        private final String code;

        private ReadException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }
}
