package org.ocean.admin.gis.service;

import org.ocean.admin.gis.storage.VectorFeatureStore;
import org.ocean.admin.gis.mapper.GisVectorFeatureMapper;
import org.ocean.admin.gis.mapper.GisVectorResourceMapper;
import org.ocean.admin.gis.mapper.GisVectorStyleMapper;
import org.ocean.admin.gis.mapper.GisVectorTileMapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import lombok.RequiredArgsConstructor;
import org.ocean.admin.gis.entity.*;
import org.ocean.admin.gis.progress.ProgressStage;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** 原始集合、工作存储转换与发布快照的生命周期；文件安装完成后才登记可读资源。 */
@Service
@RequiredArgsConstructor
public class VectorResourceService {
    private final List<VectorFeatureStore> featureStores;

    private final org.springframework.context.ApplicationEventPublisher events;

    public record ResourceRetired() {}

    private final GisVectorFeatureMapper gisVectorFeatureMapper;
    private final GisVectorResourceMapper gisVectorResourceMapper;
    private final GisVectorStyleMapper gisVectorStyleMapper;
    private final GisVectorTileMapper gisVectorTileMapper;
    private final GdalDatasetReader reader;
    private final GeoPackageStore store;
    private final GisStorageService storage;
    private final ObjectMapper json;
    private final TransactionTemplate transactions;
    private final VectorDataSetStyleService styles;
    private final VectorRenderPlanner planner;
    private final org.ocean.admin.gis.util.VectorTileEncoder encoder;

    public Path workingInput(long dataSetId, long id) throws IOException {
        return store.path(storage.vectorKey(dataSetId, id, "ndjson"));
    }

    public void buildWorkingPackage(
            long id,
            GisFileMeta source,
            GisFileGroup group,
            List<GisVectorLayer> layers,
            VectorLayerService.VectorExtraction summary,
            Runnable guard,
            Runnable heartbeat,
            Runnable verifySources,
            java.util.function.Consumer<ProgressStage> progress)
            throws IOException {
        ObjectNode definition = workingDefinition(source.getDataSetId());
        definition.set("layers", json.valueToTree(layers));
        boolean registered = false;
        try {
            JsonNode result =
                    store.build(
                            source.getDataSetId(),
                            id,
                            definition,
                            summary.parts(),
                            heartbeat,
                            progress);
            verifySources.run();
            definition.set("ingestionSummary", json.valueToTree(summary));
            var resource =
                    resource(id, source.getDataSetId(), source.getId(), "WORKING", definition);
            resource.setFileGroupId(group.getId());
            resource.setInputRevision(group.getInputRevision());
            transactions.executeWithoutResult(
                    tx -> {
                        guard.run();
                        rollbackCleanup(source.getDataSetId(), id);
                        gisVectorResourceMapper.insertResource(resource);
                        layers.forEach(
                                layer -> gisVectorFeatureMapper.assignResource(layer.getId(), id));
                        updateStatistics(result);
                    });
            registered = true;
        } finally {
            Files.deleteIfExists(
                    store.path(storage.vectorKey(source.getDataSetId(), id, "ndjson")));
            Files.deleteIfExists(
                    store.path(storage.vectorKey(source.getDataSetId(), id, "partial")));
            if (!registered) {
                Files.deleteIfExists(
                        store.path(storage.vectorKey(source.getDataSetId(), id, "gpkg")));
            }
        }
    }

    /** 工作包和待发布图层安全落库后，可绕过转换直接完成同一修订的发布。 */
    public VectorLayerService.VectorExtraction resumeWorkingPackage(GisFileGroup group) throws IOException {
        var resource = gisVectorResourceMapper.unpublishedWorkingPackage(group.getId(), group.getInputRevision());
        if (resource == null) {
            return null;
        }
        Path path = store.path(resource.getStorageKey());
        if (!Files.isRegularFile(path) || Files.size(path) != resource.getSizeBytes()) {
            return null;
        }
        var summary = json.treeToValue(
                json.readTree(resource.getDefinitionJson()).path("ingestionSummary"),
                VectorLayerService.VectorExtraction.class);
        Set<Long> layers = gisVectorFeatureMapper.layersBySource(group.getEntryFileId()).stream()
                .filter(layer -> "IMPORTING".equals(layer.getLayerStatus()))
                .filter(layer -> Objects.equals(layer.getResourceId(), resource.getId()))
                .map(GisVectorLayer::getId)
                .collect(Collectors.toSet());
        if (layers.isEmpty() || !layers.equals(Set.copyOf(summary.layerIds()))) {
            return null;
        }
        return summary;
    }

    private ObjectNode workingDefinition(Long dataSetId) {
        var definition = json.createObjectNode();
        definition.set("tilePolicy", planner.policy(styles.require(dataSetId, false)));
        definition.set("groups", json.valueToTree(gisVectorStyleMapper.groups(dataSetId)));
        definition.set("layers", json.valueToTree(gisVectorFeatureMapper.dataSetLayers(dataSetId)));
        return definition;
    }

    private void updateStatistics(JsonNode result) {
        for (JsonNode layer : result.path("layers")) {
            JsonNode extent = layer.get("extent");
            gisVectorFeatureMapper.updatePackageLayer(
                    layer.path("id").asLong(),
                    layer.path("count").asLong(),
                    extent == null ? null : json.writeValueAsString(extent),
                    json.writeValueAsString(layer.path("types")));
        }
    }

    /** 写入意图先随 PostgreSQL 事务提交，工作包以操作号幂等应用；失败记录留待重试。 */
    public void edit(GisVectorLayer source, GisVectorFeature before, GisVectorFeature after) {
        requireEditable(source);
        boolean packaged =
                source.getResourceId() != null
                        && "GPKG".equals(require(source.getResourceId()).getStorageType());
        ObjectNode request = null;
        if (packaged) {
            request =
                    json.createObjectNode()
                            .put("sourceLayerId", source.getId())
                            .put("featureId", after == null ? before.getId() : after.getId())
                            .put("expectedVersion", before == null ? 0 : before.getVersion())
                            .put("delete", after == null);
            request.set("definition", workingDefinition(source.getDataSetId()));
            if (after != null) {
                request.set("feature", json.valueToTree(after));
            }
        }
        gisVectorTileMapper.recordFeatureChange(
                source.getDataSetId(),
                packaged ? source.getResourceId() : null,
                request == null ? null : json.writeValueAsString(request),
                !packaged,
                before == null ? null : before.getGeometryJson(),
                after == null ? null : after.getGeometryJson());
        if (packaged) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            finishPending(source.getDataSetId(), true);
                        }
                    });
        }
    }

    /** 改挂分类会改变层级过滤和保边规则，显示表必须与新分类一起修订。 */
    public void rebuildLayer(GisVectorLayer layer) {
        if (layer.getResourceId() == null
                || !"GPKG".equals(require(layer.getResourceId()).getStorageType())) {
            return;
        }
        ObjectNode request = json.createObjectNode().put("refreshLayerId", layer.getId());
        request.set("definition", workingDefinition(layer.getDataSetId()));
        gisVectorTileMapper.recordFeatureChange(
                layer.getDataSetId(),
                layer.getResourceId(),
                json.writeValueAsString(request),
                false,
                layer.getGeographicExtent(),
                null);
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        finishPending(layer.getDataSetId(), true);
                    }
                });
    }

    public void finishPending(Long dataSetId) {
        finishPending(dataSetId, false);
    }

    private void finishPending(Long dataSetId, boolean afterCommit) {
        if (!afterCommit && gisVectorTileMapper.pendingChanges(dataSetId).isEmpty()) {
            return;
        }
        var tx = new TransactionTemplate(transactions.getTransactionManager());
        if (afterCommit || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            tx.setPropagationBehavior(
                    org.springframework.transaction.TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
        tx.executeWithoutResult(
                status -> {
                    if (gisVectorStyleMapper.lockDataSetStyle(dataSetId) == null) {
                        return;
                    }
                    for (var change : gisVectorTileMapper.pendingChanges(dataSetId)) {
                        var resource = require(change.resourceId());
                        try {
                            JsonNode result =
                                    store.edit(
                                            resource.getStorageKey(),
                                            change.id(),
                                            json.readTree(change.requestJson()));
                            updateStatistics(result);
                            gisVectorResourceMapper.touchWorkingResource(
                                    resource.getId(),
                                    Files.size(store.path(resource.getStorageKey())));
                            gisVectorTileMapper.completeChange(change.id());
                        } catch (IOException | RuntimeException ex) {
                            throw new ResponseStatusException(
                                    HttpStatus.SERVICE_UNAVAILABLE,
                                    "要素修改已登记，工作包写入尚未完成，请稍后重试读取",
                                    ex);
                        }
                    }
                });
    }

    public byte[] tile(Long dataSetId, GisVectorResource frozen, int z, int x, int y, int maxBytes)
            throws IOException {
        JsonNode definition = frozen == null ? null : json.readTree(frozen.getDefinitionJson());
        if (frozen != null) {
            return store.tile(frozen.getStorageKey(), definition, z, x, y, maxBytes);
        }
        JsonNode policy = planner.policy(styles.require(dataSetId, false));
        var tile = encoder.begin(z, x, y, policy, maxBytes);
        List<GisVectorLayer> layers = gisVectorTileMapper.tileLayers(dataSetId, tile.bbox());
        if (layers.isEmpty()) {
            return tile.finish();
        }
        var resourceMap =
                gisVectorResourceMapper.resources(dataSetId).stream()
                        .collect(
                                java.util.stream.Collectors.toMap(
                                        GisVectorResource::getId, value -> value));
        var packages = new java.util.LinkedHashMap<Long, java.util.List<GisVectorLayer>>();
        boolean allPackaged = !layers.isEmpty();
        for (var layer : layers) {
            if (layer.getResourceId() == null
                    || !"GPKG".equals(resourceMap.get(layer.getResourceId()).getStorageType())) {
                allPackaged = false;
                break;
            }
            packages.computeIfAbsent(layer.getResourceId(), ignored -> new java.util.ArrayList<>())
                    .add(layer);
        }
        if (allPackaged) {
            var sources = json.createArrayNode();
            for (var entry : packages.entrySet()) {
                var source =
                        sources.addObject()
                                .put(
                                        "input",
                                        store.path(resourceMap.get(entry.getKey()).getStorageKey())
                                                .toString());
                source.set("layers", json.valueToTree(entry.getValue()));
            }
            ObjectNode current = json.createObjectNode();
            current.set("tilePolicy", policy);
            current.set("groups", json.valueToTree(gisVectorStyleMapper.groups(dataSetId)));
            return store.tile(sources, current, z, x, y, maxBytes);
        }
        var groups = new java.util.HashMap<Long, String>();
        gisVectorStyleMapper
                .groups(dataSetId)
                .forEach(group -> groups.put(group.getId(), group.getGroupKey()));
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        for (var layer : layers) {
            long after = 0;
            while (true) {
                if (System.nanoTime() > deadline) {
                    throw new ResponseStatusException(
                            HttpStatus.SERVICE_UNAVAILABLE, "文件瓦片生成超时，请缩小数据层级范围");
                }
                List<GisVectorFeature> batch;
                if (layer.getResourceId() != null
                        && "GPKG".equals(require(layer.getResourceId()).getStorageType())) {
                    batch = features(layer, after, 100, tile.bbox(), null);
                } else {
                    batch = gisVectorTileMapper.tileFeatures(layer.getId(), after, tile.bbox());
                }
                if (batch.isEmpty()) {
                    break;
                }
                for (var feature : batch) {
                    tile.add(feature, layer, groups.get(layer.getGroupId()));
                }
                after = batch.getLast().getId();
            }
        }
        return tile.finish();
    }

    public void buildSourcePackage(
            GisFileMeta source,
            GisFileGroup group,
            List<GisFileMeta> members,
            Runnable guard,
            Runnable heartbeat,
            Consumer<ProgressStage> progress)
            throws IOException {
        if (gisVectorResourceMapper.sourceResource(source.getId()) != null) {
            return;
        }
        try (var context = reader.prepareSnapshot(group, members, heartbeat, progress)) {
            context.verifySources();
            long id = IdWorker.getId();
            store.install(context.snapshotPath(), source.getDataSetId(), id);
            GisVectorResource resource =
                    resource(
                            id,
                            source.getDataSetId(),
                            source.getId(),
                            "SOURCE",
                            context.packageResult());
            resource.setFileGroupId(group.getId());
            resource.setInputRevision(group.getInputRevision());
            try {
                transactions.executeWithoutResult(
                        tx -> {
                            guard.run();
                            if (gisVectorResourceMapper.sourceResource(source.getId()) != null) {
                                throw new IllegalStateException("原始快照已创建");
                            }
                            rollbackCleanup(source.getDataSetId(), id);
                            gisVectorResourceMapper.insertResource(resource);
                            for (JsonNode node : context.packageResult().path("layers")) {
                                var layer = new GisVectorSourceLayer();
                                layer.setId(IdWorker.getId());
                                layer.setFileGroupId(group.getId());
                                layer.setInputRevision(group.getInputRevision());
                                layer.setResourceId(id);
                                layer.setLayerKey(node.path("key").asText());
                                layer.setLayerName(node.path("name").asText());
                                layer.setTableName(node.path("table").asText());
                                layer.setFeatureCount(node.path("featureCount").asLong());
                                layer.setSourceCrs(node.path("sourceCrs").asText(null));
                                layer.setSchemaJson(json.writeValueAsString(node));
                                gisVectorResourceMapper.saveSourceLayer(layer);
                            }
                        });
            } catch (RuntimeException ex) {
                Files.deleteIfExists(
                        store.path(storage.vectorKey(source.getDataSetId(), id, "gpkg")));
                throw ex;
            }
        }
    }

    /** 只登记当前数据集的原始快照，工作图层和发布版本不参与裁剪。 */
    List<GisVectorResource> clipSources(Long dataSetId) {
        return gisVectorResourceMapper.clipSources(dataSetId);
    }

    public List<GisVectorResource> list(Long dataSetId) {
        styles.require(dataSetId, false);
        return gisVectorResourceMapper.resources(dataSetId);
    }

    public List<GisVectorSourceLayer> sourceLayers(Long fileId) {
        var resource = gisVectorResourceMapper.sourceResource(fileId);
        if (resource == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "原始快照尚未生成");
        }
        return gisVectorResourceMapper.sourceLayers(resource.getId());
    }

    public JsonNode sourceFeatures(Long sourceLayerId, long after, int limit, Long fid)
            throws IOException {
        var layer = gisVectorResourceMapper.sourceLayer(sourceLayerId);
        if (layer == null || layer.getResourceId() == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "原始要素集合不存在");
        }
        var resource = require(layer.getResourceId());
        if (!"SOURCE".equals(resource.getResourceKind())) {
            throw new IllegalArgumentException("非原始要素集合");
        }
        if (limit < 1 || limit > 1000 || after < 0 || fid != null && fid < 1) {
            throw new IllegalArgumentException("分页参数无效");
        }
        JsonNode rows =
                store.query(
                        resource.getStorageKey(),
                        layer.getTableName(),
                        after,
                        limit + 1,
                        null,
                        fid);
        ObjectNode result =
                json.createObjectNode()
                        .put("sourceLayerId", sourceLayerId.toString())
                        .put("sourceCrs", layer.getSourceCrs())
                        .put("dataVersion", resource.getDataVersion())
                        .put("hasMore", rows.path("items").size() > limit);
        var features = result.putArray("features");
        long last = after;
        for (JsonNode row : rows.path("items")) {
            if (features.size() == limit) {
                break;
            }
            last = row.path("fid").asLong();
            // 文本供浏览器无损查看原始属性中的大整数，避免 JavaScript 数值精度截断。
            features.addObject()
                    .put("sourceRowId", Long.toString(last))
                    .put(
                            "featureJson",
                            json.writerWithDefaultPrettyPrinter()
                                    .writeValueAsString(row.path("value")))
                    .set("feature", row.path("value"));
        }
        if (rows.path("items").size() > limit) {
            result.put("nextAfter", Long.toString(last));
        }
        return result;
    }

    public GisVectorResource require(Long id) {
        var resource = gisVectorResourceMapper.resource(id);
        if (resource == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "矢量资源版本不存在");
        }
        return resource;
    }

    /** 一次读取主文件快照中各集合的图形范围和可验证地图能力。 */
    public JsonNode describePreview(Long fileId) throws IOException {
        var resource = gisVectorResourceMapper.sourceResource(fileId);
        if (resource == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "原始快照尚未生成");
        }
        return store.preview(resource.getStorageKey(), "", 0, 0, "describe");
    }

    /** 同一页同时返回属性、原坐标图形和地图图形，数量取当前冻结快照的统计。 */
    public JsonNode previewSource(Long sourceLayerId, long after, int limit) throws IOException {
        var layer = gisVectorResourceMapper.sourceLayer(sourceLayerId);
        if (layer == null || layer.getResourceId() == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "原始集合不存在");
        }
        var resource = require(layer.getResourceId());
        if (!"SOURCE".equals(resource.getResourceKind())) {
            throw new IllegalArgumentException("不是原始集合快照");
        }
        if (after < 0 || limit < 1 || limit > 50) {
            throw new IllegalArgumentException("预览每页须为1至50条");
        }
        if (layer.getFeatureCount() == null || layer.getFeatureCount() < 0) {
            throw new IllegalArgumentException("来源集合统计不可用，请重新生成快照");
        }
        ObjectNode page =
                (ObjectNode)
                        store.preview(
                                resource.getStorageKey(),
                                layer.getTableName(),
                                after,
                                limit,
                                "page");
        page.put("total", layer.getFeatureCount().toString());
        return page;
    }

    public void verifySourceSnapshot(Long fileId) throws IOException {
        var resource = gisVectorResourceMapper.sourceResource(fileId);
        if (resource == null
                || !resource.getChecksum().equals(store.checksum(resource.getStorageKey()))) {
            throw new IllegalStateException("原始快照缺失或校验失败，禁止释放原文件");
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void retire(Long id) {
        var resource = require(id);
        styles.require(resource.getDataSetId(), true);
        if ("SOURCE".equals(resource.getResourceKind())) {
            throw new IllegalArgumentException("原始快照保留来源追溯，不通过工作资源接口删除");
        }
        if (gisVectorResourceMapper.resourceReferences(id) > 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "资源仍被工作图层或发布记录引用");
        }
        gisVectorResourceMapper.retireResource(id);
        events.publishEvent(new ResourceRetired());
    }

    public void cleanupRetired() {
        for (var resource : gisVectorResourceMapper.retiredResources()) {
            if (gisVectorResourceMapper.resourceReferences(resource.getId()) > 0) {
                continue;
            }
            try {
                Files.deleteIfExists(store.path(resource.getStorageKey()));
                gisVectorResourceMapper.markResourceCleaned(resource.getId());
            } catch (IOException ex) {
                org.slf4j.LoggerFactory.getLogger(VectorResourceService.class)
                        .warn("矢量旧版本清理待重试: {}", resource.getId(), ex);
            }
        }
    }

    public List<GisVectorFeature> features(
            GisVectorLayer layer, long after, int limit, double[] bbox, Long fid)
            throws IOException {
        finishPending(layer.getDataSetId());
        var resource = layer.getResourceId() == null ? null : require(layer.getResourceId());
        return featureStore(resource).features(layer, resource, after, limit, bbox, fid);
    }

    public void requireEditable(GisVectorLayer layer) {
        if (layer.getResourceId() != null
                && !"WORKING".equals(require(layer.getResourceId()).getResourceKind())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "原始快照与发布快照不可编辑");
        }
    }

    /** 所有编辑与转换均持有数据集样式行锁，复制期间不会混入不同的数据版本。 */
    @Transactional(rollbackFor = Exception.class)
    public GisVectorResource convert(Long dataSetId, String target, String ifMatch)
            throws IOException {
        if (!"GPKG".equals(target)) {
            throw new IllegalArgumentException("工作要素仅支持转存至 GPKG");
        }
        var state = styles.require(dataSetId, true);
        finishPending(dataSetId);
        VectorDataSetStyleService.requireMatch(
                ifMatch, "\"storage-" + dataSetId + "-" + state.getDataRevision() + "\"");
        List<GisVectorLayer> layers = gisVectorFeatureMapper.dataSetLayers(dataSetId);
        if (layers.isEmpty()) {
            throw new IllegalArgumentException("没有可转换的工作图层");
        }
        // 要素覆盖采用独立样式方案后才能移出外键约束的 PostGIS 要素表。
        if (gisVectorStyleMapper.hasFeatureCartography(dataSetId)) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT, "请先将要素配图保存为独立样式方案并移除工作区要素覆盖，再转换存储");
        }
        GisVectorResource resource = freeze(dataSetId, "WORKING");
        for (var layer : layers) {
            gisVectorFeatureMapper.assignResource(layer.getId(), resource.getId());
            gisVectorFeatureMapper.purgeLayerFeatures(layer.getId());
        }
        gisVectorStyleMapper.bumpDataSetRevision(dataSetId, true, false);
        for (var layer : layers) {
            if (layer.getResourceId() != null
                    && gisVectorResourceMapper.resourceReferences(layer.getResourceId()) == 0) {
                gisVectorResourceMapper.retireResource(layer.getResourceId());
            }
        }
        return require(resource.getId());
    }

    /** 固定整个数据集的要素及分类契约；样式单独保存在发布绑定中。 */
    @Transactional(rollbackFor = Exception.class)
    public GisVectorResource freeze(Long dataSetId, String kind) throws IOException {
        return freeze(dataSetId, kind, () -> {}, stage -> {});
    }

    @Transactional(rollbackFor = Exception.class)
    public GisVectorResource freeze(
            Long dataSetId, String kind, Runnable heartbeat, Consumer<ProgressStage> progress)
            throws IOException {
        var state = styles.require(dataSetId, true);
        finishPending(dataSetId);
        var definition = json.createObjectNode();
        definition.set("map", json.valueToTree(planner.definition(state)));
        definition.set("tilePolicy", planner.policy(state));
        definition.set("groups", json.valueToTree(gisVectorStyleMapper.groups(dataSetId)));
        var layers = gisVectorFeatureMapper.dataSetLayers(dataSetId);
        if (layers.isEmpty()) {
            throw new IllegalArgumentException("数据集没有可发布的图层");
        }
        var layerNodes = definition.putArray("layers");
        for (var layer : layers) {
            var node = (ObjectNode) json.valueToTree(layer);
            node.put("table", "l_" + layer.getId());
            layerNodes.add(node);
        }
        long id = IdWorker.getId();
        rollbackCleanup(dataSetId, id);
        // 单个工作包已具备完整显示表和 RTree；分类与显示契约一致时不再逐要素导出、重建。
        GisVectorResource source =
                layers.getFirst().getResourceId() == null
                        ? null
                        : require(layers.getFirst().getResourceId());
        boolean copyPackage =
                source != null
                        && "GPKG".equals(source.getStorageType())
                        && layers.stream()
                                .allMatch(layer -> source.getId().equals(layer.getResourceId()));
        if (copyPackage) {
            JsonNode sourceDefinition = json.readTree(source.getDefinitionJson());
            copyPackage = definition.path("tilePolicy").equals(sourceDefinition.path("tilePolicy"));
            for (var layer : layers) {
                boolean sameLayer = false;
                for (JsonNode original : sourceDefinition.path("layers")) {
                    if (original.path("id").asLong() == layer.getId()
                            && original.path("groupId").asLong() == layer.getGroupId()
                            && original.path("geometryType")
                                    .asText()
                                    .equals(layer.getGeometryType())) {
                        sameLayer = true;
                        break;
                    }
                }
                if (!sameLayer) {
                    copyPackage = false;
                    break;
                }
            }
        }
        if (copyPackage) {
            store.install(store.path(source.getStorageKey()), dataSetId, id, heartbeat, progress);
        } else {
            long[] exported = {0};
            var reporter = ProgressStage.throttled(progress);
            reporter.accept(
                    ProgressStage.counting(
                            "VECTOR_EXPORTING",
                            "读取并合并工作要素",
                            0,
                            org.ocean.admin.gis.progress.ProgressUnit.FEATURE));
            try (var writer =
                    Files.newBufferedWriter(
                            store.path(storage.vectorKey(dataSetId, id, "ndjson")))) {
                forEachBatch(
                        layers,
                        batch -> {
                            heartbeat.run();
                            for (var feature : batch) {
                                writer.write(json.writeValueAsString(feature));
                                writer.newLine();
                            }
                            exported[0] += batch.size();
                            reporter.accept(
                                    ProgressStage.counting(
                                            "VECTOR_EXPORTING",
                                            "读取并合并工作要素",
                                            exported[0],
                                            org.ocean.admin.gis.progress.ProgressUnit.FEATURE));
                        });
            }
            if (exported[0] > 0) {
                reporter.accept(
                        ProgressStage.determinate(
                                "VECTOR_EXPORTING",
                                "工作要素读取完成",
                                exported[0],
                                exported[0],
                                org.ocean.admin.gis.progress.ProgressUnit.FEATURE));
            }
            store.build(dataSetId, id, definition, exported[0], heartbeat, progress);
        }
        var resource = resource(id, dataSetId, null, kind, definition);
        resource.setDataVersion(state.getDataRevision());
        gisVectorResourceMapper.insertResource(resource);
        return require(id);
    }

    /** 按资源合并导出，保持 PostGIS 游标有界读取及 GPKG 单次打开。 */
    private void forEachBatch(
            List<GisVectorLayer> layers, VectorFeatureStore.BatchConsumer consumer)
            throws IOException {
        var packages = new java.util.LinkedHashMap<Long, List<GisVectorLayer>>();
        for (var layer : layers) {
            var resource = layer.getResourceId() == null ? null : require(layer.getResourceId());
            if (resource != null && "GPKG".equals(resource.getStorageType())) {
                packages.computeIfAbsent(resource.getId(), key -> new java.util.ArrayList<>())
                        .add(layer);
            } else {
                featureStore(resource).export(resource, List.of(layer), consumer);
            }
        }
        for (var entry : packages.entrySet()) {
            var resource = require(entry.getKey());
            featureStore(resource).export(resource, entry.getValue(), consumer);
        }
    }

    private VectorFeatureStore featureStore(GisVectorResource resource) {
        String type = resource == null ? "POSTGIS" : resource.getStorageType();
        return featureStores.stream()
                .filter(store -> store.storageType().equals(type))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("不支持的矢量存储类型: " + type));
    }

    private GisVectorResource resource(
            long id, Long dataSetId, Long fileId, String kind, JsonNode definition)
            throws IOException {
        var resource = new GisVectorResource();
        resource.setId(id);
        resource.setDataSetId(dataSetId);
        resource.setSourceFileId(fileId);
        resource.setResourceKind(kind);
        resource.setStorageType("GPKG");
        resource.setStorageKey(storage.vectorKey(dataSetId, id, "gpkg"));
        resource.setDataVersion(1L);
        resource.setStatus("READY");
        resource.setChecksum(store.checksum(resource.getStorageKey()));
        resource.setSizeBytes(Files.size(store.path(resource.getStorageKey())));
        resource.setDefinitionJson(json.writeValueAsString(definition));
        return resource;
    }

    private void rollbackCleanup(long dataSetId, long id) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("资源登记必须在事务中执行");
        }
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status == STATUS_COMMITTED) {
                            return;
                        }
                        for (String suffix : List.of("gpkg", "partial", "ndjson")) {
                            try {
                                Files.deleteIfExists(
                                        store.path(storage.vectorKey(dataSetId, id, suffix)));
                            } catch (IOException ex) {
                                org.slf4j.LoggerFactory.getLogger(VectorResourceService.class)
                                        .warn("回滚后矢量临时资源清理失败: {}", id, ex);
                            }
                        }
                    }
                });
    }
}
