package org.ocean.admin.gis.ingestion;

import lombok.RequiredArgsConstructor;
import org.ocean.admin.gis.entity.GisFileGroup;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.ingestion.vector.GeoJsonIngestionReader;
import org.ocean.admin.gis.mapper.GisVectorFeatureMapper;
import org.ocean.admin.gis.mapper.GisVectorResourceMapper;
import org.ocean.admin.gis.mapper.GisVectorStyleMapper;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.ocean.admin.gis.service.FileSpatialMetadataService.MetadataOutput;
import org.ocean.admin.gis.service.GdalDatasetReader;
import org.ocean.admin.gis.service.VectorDataSetStyleService;
import org.ocean.admin.gis.service.VectorLayerService;
import org.ocean.admin.gis.service.VectorResourceService;
import org.ocean.admin.gis.util.GeoJsonFeatureReader;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** 保存矢量来源快照并导入要素，图层随接入结果提交后生效。 */
@Service
@RequiredArgsConstructor
public class VectorIngestionService {
    private final VectorResourceService vectorResources;
    private final GdalDatasetReader datasetReader;
    private final VectorLayerService vectorLayers;
    private final GeoJsonFeatureReader geoJsonReader;
    private final GisVectorFeatureMapper vectorFeatures;
    private final GisVectorResourceMapper resources;
    private final GisVectorStyleMapper styles;
    private final VectorDataSetStyleService dataSetStyles;
    private final ObjectMapper objectMapper;

    public VectorLayerService.VectorExtraction importFeatures(
            GisFileMeta claim,
            GisFileGroup group,
            List<GisFileMeta> members,
            Runnable guard,
            Runnable heartbeat,
            Consumer<ProgressStage> progress,
            MetadataOutput output)
            throws Exception {
        vectorResources.capture(claim, group, members, guard, heartbeat, progress);
        try (var context =
                datasetReader.prepareVectorIngestion(group, members, heartbeat, progress)) {
            progress.accept(
                    ProgressStage.determinate(
                            "METADATA_READING", "读取文件组空间信息", 0, 1, ProgressUnit.OPERATION));
            List<VectorLayerService.ImportLayer> inputs = new ArrayList<>();
            for (var source : context.vectors()) {
                heartbeat.run();
                var item = output.add(source.key(), source.name());
                GeoJsonIngestionReader.readMetadata(
                        source.geoJsonPath(),
                        item,
                        heartbeat,
                        progress,
                        geoJsonReader,
                        objectMapper);
                output.preserveSource(
                        item, source.sourceCrs(), source.sourceExtent(), source.metadata());
                long count =
                        objectMapper
                                .readTree(item.getExtraMetadata())
                                .path("featureCount")
                                .asLong();
                String collectionKey =
                        source.metadata() == null
                                ? source.key()
                                : source.metadata()
                                        .path("sourceCollectionKey")
                                        .asText(source.key());
                inputs.add(
                        new VectorLayerService.ImportLayer(
                                source.key(),
                                collectionKey,
                                source.name(),
                                source.geoJsonPath(),
                                count));
            }
            VectorLayerService.VectorExtraction result = null;
            if (!inputs.isEmpty()) {
                result = vectorLayers.importSource(claim, inputs, guard, heartbeat, progress);
                for (var item : output.records()) {
                    var extra = (ObjectNode) objectMapper.readTree(item.getExtraMetadata());
                    extra.set("vectorImport", objectMapper.valueToTree(result));
                    extra.put("vectorPlacement", claim.getVectorPlacement());
                    extra.put("vectorDatasetStyleId", claim.getVectorDatasetStyleId().toString());
                    item.setExtraMetadata(objectMapper.writeValueAsString(extra));
                }
            }
            context.verifySources();
            return result;
        }
    }

    /** 由接入提交事务清理本次失败的矢量工作结果。 */
    public void discardIncompleteLayers(Long fileId) {
        vectorFeatures.deleteExtractingLayersBySource(fileId);
        resources.retireUnusedWorkingResources(fileId);
    }

    /** 由接入提交事务生效图层，并更新数据集展示版本。 */
    public void publishLayers(GisFileMeta claim, VectorLayerService.VectorExtraction result) {
        dataSetStyles.require(claim.getDataSetId(), true);
        for (Long layerId : result.layerIds()) {
            // 工作包构建时已登记数量和范围，保留已有汇总。
            if (vectorFeatures.setLayerStatus(layerId, "READY") != 1) {
                throw new IllegalStateException("矢量图层提取结果提交失败: " + claim.getId());
            }
        }
        styles.bumpDataSetRevision(claim.getDataSetId(), true, true);
    }
}
