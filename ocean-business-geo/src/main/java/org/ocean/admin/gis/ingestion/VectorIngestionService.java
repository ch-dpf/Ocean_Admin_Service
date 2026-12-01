package org.ocean.admin.gis.ingestion;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import lombok.RequiredArgsConstructor;
import org.ocean.admin.gis.entity.GisFileGroup;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.entity.GisVectorLayer;
import org.ocean.admin.gis.entity.GisVectorResource;
import org.ocean.admin.gis.entity.GisVectorSourceLayer;
import org.ocean.admin.gis.ingestion.vector.GeoJsonIngestionReader;
import org.ocean.admin.gis.mapper.GisVectorFeatureMapper;
import org.ocean.admin.gis.mapper.GisVectorResourceMapper;
import org.ocean.admin.gis.mapper.GisVectorStyleMapper;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.ocean.admin.gis.processing.input.ControlledWorkspaceResolver;
import org.ocean.admin.gis.service.GdalDatasetReader;
import org.ocean.admin.gis.service.VectorDataSetStyleService;
import org.ocean.admin.gis.service.VectorLayerService;
import org.ocean.admin.gis.service.VectorResourceService;
import org.ocean.admin.gis.util.GeoJsonFeatureReader;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Consumer;
import java.util.stream.Collectors;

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
    private final TransactionTemplate transactions;
    private final ControlledWorkspaceResolver sourceResolver;

    public VectorLayerService.VectorExtraction importFeatures(
            GisFileMeta claim,
            GisFileGroup group,
            List<GisFileMeta> members,
            Runnable guard,
            Runnable heartbeat,
            Consumer<ProgressStage> progress)
            throws Exception {
        saveSourceLayerMetadata(group, members, guard, heartbeat, progress);
        if (resources.sourceResource(claim.getId()) == null) {
            Consumer<ProgressStage> sourcePackage =
                    phase("BUILDING_SOURCE_PACKAGE", "生成源 GPKG", progress);
            sourcePackage.accept(ProgressStage.indeterminate("BUILDING_SOURCE_PACKAGE", "生成源 GPKG"));
            vectorResources.buildSourcePackage(claim, group, members, guard, heartbeat, sourcePackage);
        }
        var resumed = vectorResources.resumeWorkingPackage(group);
        if (resumed != null) {
            members.forEach(sourceResolver::resolveFile);
            return resumed;
        }

        Consumer<ProgressStage> workingPackage =
                phase("BUILDING_WORKING_PACKAGE", "生成工作 GPKG", progress);
        workingPackage.accept(ProgressStage.indeterminate("BUILDING_WORKING_PACKAGE", "生成工作 GPKG"));
        try (var context =
                datasetReader.prepareVectorIngestion(group, members, heartbeat, workingPackage)) {
            List<VectorLayerService.ImportLayer> inputs = new ArrayList<>();
            for (var source : context.vectors()) {
                heartbeat.run();
                long count;
                if (source.metadata() == null) {
                    count = resources.sourceLayerMetadata(group.getId(), group.getInputRevision())
                            .getFirst().getFeatureCount();
                } else {
                    count = GeoJsonIngestionReader.describeSource(
                            source.geoJsonPath(), heartbeat, workingPackage, geoJsonReader, objectMapper)
                            .path("featureCount").asLong();
                }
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
                result = vectorLayers.importSource(
                        claim, group, inputs, guard, heartbeat, context::verifySources, workingPackage);
            }
            context.verifySources();
            return result;
        }
    }

    private void saveSourceLayerMetadata(
            GisFileGroup group,
            List<GisFileMeta> members,
            Runnable guard,
            Runnable heartbeat,
            Consumer<ProgressStage> progress)
            throws Exception {
        if (!resources.sourceLayerMetadata(group.getId(), group.getInputRevision()).isEmpty()) {
            return;
        }
        Consumer<ProgressStage> layerProgress = phase("VECTOR_LAYER_METADATA", "提取矢量源图层空间信息", progress);
        layerProgress.accept(ProgressStage.indeterminate("VECTOR_LAYER_METADATA", "提取矢量源图层空间信息"));
        try (var context = datasetReader.prepareVectorMetadata(group, members, heartbeat, layerProgress)) {
            List<GisVectorSourceLayer> layers = new ArrayList<>();
            for (var source : context.vectors()) {
                heartbeat.run();
                JsonNode description = source.metadata();
                JsonNode bounds = source.sourceExtent();
                if (description == null) {
                    description = GeoJsonIngestionReader.describeSource(
                            source.geoJsonPath(), heartbeat, layerProgress, geoJsonReader, objectMapper);
                    bounds = description.path("sourceExtent");
                }
                var layer = new GisVectorSourceLayer();
                layer.setId(IdWorker.getId());
                layer.setFileGroupId(group.getId());
                layer.setInputRevision(group.getInputRevision());
                layer.setLayerKey(source.key());
                layer.setLayerName(source.name());
                layer.setSourceCrs(source.sourceCrs());
                if (bounds != null && bounds.isArray()) {
                    layer.setSourceExtent(objectMapper.writeValueAsString(bounds));
                    if (source.metadata() == null && bounds.size() == 4) {
                        var envelope = new org.locationtech.jts.geom.Envelope(
                                bounds.path(0).asDouble(), bounds.path(2).asDouble(),
                                bounds.path(1).asDouble(), bounds.path(3).asDouble());
                        layer.setGeographicExtent(
                                new org.locationtech.jts.geom.GeometryFactory().toGeometry(envelope).toText());
                    }
                }
                long featureCount = description.path("featureCount").asLong(-1);
                if (featureCount >= 0) {
                    layer.setFeatureCount(featureCount);
                }
                layer.setSchemaJson(objectMapper.writeValueAsString(description));
                layers.add(layer);
            }
            context.verifySources();
            transactions.executeWithoutResult(status -> {
                guard.run();
                layers.forEach(resources::saveSourceLayer);
            });
        }
    }

    private Consumer<ProgressStage> phase(String code, String message, Consumer<ProgressStage> progress) {
        return ProgressStage.throttled(value -> {
            if (value.unit() == ProgressUnit.FEATURE || value.unit() == ProgressUnit.BYTE) {
                progress.accept(new ProgressStage(code, message, value.completed(), value.total(), value.unit()));
            } else {
                progress.accept(ProgressStage.indeterminate(code, message));
            }
        });
    }

    /** 由接入提交事务清理本次失败的矢量工作结果。 */
    public void discardIncompleteLayers(Long fileId) {
        vectorFeatures.deleteExtractingLayersBySource(fileId);
        resources.retireUnusedWorkingResources(fileId);
    }

    /** 由接入提交事务生效图层，并更新数据集展示版本。 */
    public void publishWorkingLayers(
            GisFileMeta claim, GisFileGroup group, VectorLayerService.VectorExtraction result) {
        dataSetStyles.require(claim.getDataSetId(), true);
        Map<Long, GisVectorLayer> layers = vectorFeatures.layersBySource(claim.getId()).stream()
                .collect(Collectors.toMap(GisVectorLayer::getId, Function.identity()));
        Map<Long, GisVectorResource> packages = new HashMap<>();
        for (Long layerId : result.layerIds()) {
            GisVectorLayer layer = layers.get(layerId);
            var resource = layer == null || layer.getResourceId() == null
                    ? null : packages.computeIfAbsent(layer.getResourceId(), resources::resource);
            if (resource == null || !"WORKING".equals(resource.getResourceKind())
                    || !"GPKG".equals(resource.getStorageType())
                    || !Objects.equals(resource.getFileGroupId(), group.getId())
                    || !Objects.equals(resource.getInputRevision(), group.getInputRevision())) {
                throw new IllegalStateException("当前输入修订的工作包尚未就绪");
            }
            if (vectorFeatures.setLayerStatus(layerId, "READY") != 1) {
                throw new IllegalStateException("矢量图层提取结果提交失败: " + claim.getId());
            }
        }
        var summary = objectMapper.createObjectNode();
        summary.set("vectorImport", objectMapper.valueToTree(result));
        summary.put("vectorPlacement", claim.getVectorPlacement());
        if (claim.getVectorDatasetStyleId() != null) {
            summary.put("vectorDatasetStyleId", claim.getVectorDatasetStyleId().toString());
        }
        resources.recordWorkingLayerSummary(group.getId(), group.getInputRevision(),
                objectMapper.writeValueAsString(summary));
        styles.bumpDataSetRevision(claim.getDataSetId(), true, true);
    }
}
