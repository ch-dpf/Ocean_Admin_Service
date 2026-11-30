package org.ocean.admin.gis.ingestion;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.vector.CsvIngestionReader;
import org.ocean.admin.gis.ingestion.vector.DwgIngestionReader;
import org.ocean.admin.gis.ingestion.vector.DxfIngestionReader;
import org.ocean.admin.gis.ingestion.vector.GeoJsonIngestionReader;
import org.ocean.admin.gis.ingestion.vector.GpxIngestionReader;
import org.ocean.admin.gis.ingestion.vector.MifIngestionReader;
import org.ocean.admin.gis.ingestion.vector.ShpIngestionReader;
import org.ocean.admin.gis.ingestion.vector.TabIngestionReader;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

/** 为特定矢量格式确定接入所需的配套文件、读取参数和图层校验。 */
public interface VectorIngestionReader {
    static VectorIngestionReader forFormat(GisFileFormat format) {
        return switch (format) {
            case GEOJSON -> new GeoJsonIngestionReader();
            case SHP -> new ShpIngestionReader();
            case DXF -> new DxfIngestionReader();
            case MIF -> new MifIngestionReader();
            case TAB -> new TabIngestionReader();
            case CSV -> new CsvIngestionReader();
            case GPX -> new GpxIngestionReader();
            case DWG -> new DwgIngestionReader();
            default -> throw new ReadException("UNSUPPORTED_FORMAT", "文件组不是矢量格式: " + format.name());
        };
    }

    /**
     * 返回当前读取器支持的矢量格式。
     *
     * @return 支持的矢量文件格式
     */
    GisFileFormat format();

    default boolean readsGeoJsonDirectly() {
        return false;
    }

    default Set<String> requiredCompanions(Path entry) {
        return format().requiredExtensions();
    }

    /**
     * 从接入配置解析坐标参考系和矢量驱动参数。
     *
     * @param options 接入请求中的矢量格式配置
     * @param explicitSourceCrs 调用方指定的来源坐标参考系
     * @return 传给矢量读取器的格式参数
     */
    ReadOptions readOptions(JsonNode options, String explicitSourceCrs);

    default void validateLayer(JsonNode description, ReadOptions options) {}

    record ReadOptions(String sourceCrs, List<String> openOptions, String xField, String yField) {
        public ReadOptions(String sourceCrs) {
            this(sourceCrs, List.of(), null, null);
        }
    }

    final class ReadException extends IllegalArgumentException {
        private final String code;

        public ReadException(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() {
            return code;
        }
    }
}
