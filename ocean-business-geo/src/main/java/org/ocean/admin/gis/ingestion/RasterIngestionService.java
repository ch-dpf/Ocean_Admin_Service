package org.ocean.admin.gis.ingestion;

import lombok.RequiredArgsConstructor;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import org.geotools.referencing.CRS;
import org.ocean.admin.gis.entity.GisRasterSpatialMetadata;
import org.ocean.admin.gis.entity.GisFileGroup;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.service.GdalDatasetReader;
import org.ocean.admin.gis.service.RasterSpatialMetadataExtractor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 读取栅格文件组的空间元数据，供详情和切片预检使用。 */
@Service
@RequiredArgsConstructor
public class RasterIngestionService {
    private final GdalDatasetReader datasetReader;
    private final RasterSpatialMetadataExtractor rasterExtractor;

    public void extractSpatialMetadata(
            GisFileGroup group,
            List<GisFileMeta> members,
            boolean terrain,
            Runnable heartbeat,
            Consumer<ProgressStage> progress,
            RasterMetadataOutput output)
            throws Exception {
        progress.accept(ProgressStage.indeterminate("RASTER_METADATA", "提取栅格空间信息"));
        try (var context =
                datasetReader.prepareRasterMetadata(group, members, heartbeat,
                        value -> progress.accept(new ProgressStage(
                                "RASTER_METADATA", value.message(), value.completed(), value.total(), value.unit())))) {
            for (var source : context.rasterMetadata()) {
                heartbeat.run();
                var item = output.add(source.key(), source.name());
                rasterExtractor.extract(source.metadata(), item, terrain);
                output.preserveSource(
                        item, source.sourceCrs(), source.sourceExtent(), source.metadata());
            }
            context.verifySources();
        }
    }

    /** 保留栅格集合的待提交记录及原始来源描述。 */
    public static final class RasterMetadataOutput {
        private final GisFileGroup group;
        private final ObjectMapper objectMapper;
        private final List<GisRasterSpatialMetadata> records = new ArrayList<>();

        public RasterMetadataOutput(GisFileGroup group, ObjectMapper objectMapper) {
            this.group = group;
            this.objectMapper = objectMapper;
        }

        public GisRasterSpatialMetadata add(String key, String name) {
            GisRasterSpatialMetadata item = new GisRasterSpatialMetadata();
            item.setId(IdWorker.getId());
            item.setFileMetaId(group.getEntryFileId());
            item.setFileGroupId(group.getId());
            item.setInputRevision(group.getInputRevision());
            item.setLayerKey(key);
            item.setLayerName(name);
            item.setCalculationDetails("{}");
            item.setExtraMetadata("{}");
            records.add(item);
            return item;
        }

        public List<GisRasterSpatialMetadata> records() {
            return List.copyOf(records);
        }

        /** 来源坐标与标准化描述分别保存。 */
        public void preserveSource(
                GisRasterSpatialMetadata metadata,
                String sourceCrs,
                JsonNode sourceExtent,
                JsonNode sourceDetails)
                throws Exception {
            if (sourceDetails == null || sourceDetails.isNull()) {
                return;
            }
            if (sourceCrs != null && !sourceCrs.isBlank()) {
                var crs =
                        sourceCrs.startsWith("EPSG:") || sourceCrs.startsWith("OGC:")
                                ? CRS.decode(sourceCrs, true)
                                : CRS.parseWKT(sourceCrs);
                metadata.setSourceCrsWkt(crs.toWKT());
                try {
                    metadata.setSourceCrsCode(CRS.lookupIdentifier(crs, true));
                } catch (Exception ignored) {
                    metadata.setSourceCrsCode(null);
                }
                metadata.setSourceUnit(crs.getCoordinateSystem().getAxis(0).getUnit().toString());
            } else {
                metadata.setSourceCrsCode(null);
                metadata.setSourceCrsWkt(null);
                metadata.setSourceUnit(null);
            }
            // 未知源范围保存为空，保留源投影字段的原有含义。
            metadata.setSourceExtent(
                    sourceExtent == null ? "null" : objectMapper.writeValueAsString(sourceExtent));
            var extra = (ObjectNode) objectMapper.readTree(metadata.getExtraMetadata());
            extra.put("sourceFormat", group.getFormat());
            extra.set("sourceMetadata", sourceDetails);
            metadata.setExtraMetadata(objectMapper.writeValueAsString(extra));
        }
    }
}
