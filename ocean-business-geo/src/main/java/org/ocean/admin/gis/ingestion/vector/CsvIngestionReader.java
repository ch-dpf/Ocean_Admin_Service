package org.ocean.admin.gis.ingestion.vector;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.VectorIngestionReader;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** CSV 保留普通属性表，并在启用坐标列模式时限制 OGR 的字段选择。 */
public final class CsvIngestionReader implements VectorIngestionReader {
    @Override
    public GisFileFormat format() {
        return GisFileFormat.CSV;
    }

    @Override
    public ReadOptions readOptions(JsonNode options, String explicitSourceCrs) {
        if (!options.hasNonNull("xField")) {
            return new ReadOptions(explicitSourceCrs);
        }
        String x = coordinateField(options, "xField");
        String y = coordinateField(options, "yField");
        return new ReadOptions(
                explicitSourceCrs,
                List.of(
                        "X_POSSIBLE_NAMES=" + x,
                        "Y_POSSIBLE_NAMES=" + y,
                        "KEEP_GEOM_COLUMNS=YES",
                        "AUTODETECT_TYPE=NO"),
                x,
                y);
    }

    @Override
    public void validateLayer(JsonNode description, ReadOptions options) {
        if (options.xField() == null) {
            return;
        }
        Set<String> names = new HashSet<>();
        for (JsonNode field : description.path("fields")) {
            names.add(field.path("name").asString());
        }
        if (options.xField().equals(options.yField())
                || !names.contains(options.xField())
                || !names.contains(options.yField())) {
            throw new ReadException("INVALID_COORDINATE_FIELDS", "CSV 配置的坐标字段缺失或重复");
        }
    }

    private static String coordinateField(JsonNode options, String name) {
        JsonNode field = options.path(name);
        String value = field.isString() ? field.asString() : null;
        if (value == null
                || value.isBlank()
                || value.length() > 256
                || value.indexOf(',') >= 0
                || value.chars().anyMatch(c -> c < 32 || c == '*')) {
            throw new ReadException("MISSING_COORDINATE_FIELDS", "CSV 必须明确提供有效的 xField 和 yField");
        }
        return value;
    }
}
