package org.ocean.admin.gis.service;
import java.io.IOException;

import org.ocean.admin.gis.mapper.GisVectorFeatureMapper;
import org.ocean.admin.gis.mapper.GisVectorResourceMapper;
import org.ocean.admin.gis.mapper.GisVectorStyleMapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.geotools.referencing.CRS;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.entity.GisFileGroup;
import org.ocean.admin.gis.entity.GisDataSet;
import org.ocean.admin.gis.entity.GisFileSpatialMetadata;
import org.ocean.admin.gis.mapper.GisFileMetaMapper;
import org.ocean.admin.gis.mapper.GisFileGroupMapper;
import org.ocean.admin.gis.mapper.GisDataSetMapper;
import org.ocean.admin.gis.mapper.GisFileSpatialMetadataMapper;
import org.ocean.admin.gis.processing.input.ControlledWorkspaceResolver;
import org.ocean.admin.gis.util.GeoJsonFeatureReader;
import org.ocean.admin.gis.vo.GisFileMetaVO;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;
import java.util.*;
import java.util.stream.Collectors;
import java.util.function.Consumer;

/** 文件空间元数据及矢量内容提取生命周期；文件读取不占用数据库事务。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class FileSpatialMetadataService {
    private final VectorResourceService vectorResources;
    private final GisFileSpatialMetadataMapper spatialMapper;
    private final RasterSpatialMetadataExtractor rasterExtractor;
    private final FileGroupService fileGroups;
    private final FileGroupAssemblyService groupAssembly;
    private final GdalDatasetReader datasetReader;
    private final VectorLayerService vectorLayers;
    private final GeoJsonFeatureReader geoJsonReader;
    private final GisFileMetaMapper fileMapper;
    private final GisFileGroupMapper groupMapper;
    private final GisDataSetMapper dataSetMapper;
    private final ControlledWorkspaceResolver sources;
    private final GisVectorFeatureMapper gisVectorFeatureMapper;
    private final GisVectorResourceMapper gisVectorResourceMapper;
    private final GisVectorStyleMapper gisVectorStyleMapper;
    private final VectorDataSetStyleService vectorDataSetStyles;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;
    private final ApplicationEventPublisher events;

    /** null表示领取或心跳，true/false表示已提交的解析或删除结果。事件不创建业务任务。 */
    public record MetadataProgress(List<Long> fileIds, Boolean succeeded) {
        public MetadataProgress { fileIds = List.copyOf(fileIds); }
    }

    public record MetadataReady(List<Long> fileIds) {
        public MetadataReady { fileIds = List.copyOf(fileIds); }
    }

    public record MetadataWork(Long fileId, long version, ProgressStage stage) { }

    /** 扫描结束后一次放行；过期或已被删除的等待文件不再获得执行资格。 */
    public void releaseIngestion(String progressId) {
        wakeMetadataWorker(groupAssembly.assembleIngestion(progressId));
    }

    /** 已确认配套范围的成员可以先放行；完整批次仍由来源端收口。 */
    public void releaseIngestionFiles(String progressId, List<Long> fileIds) {
        if (!fileIds.isEmpty()) wakeMetadataWorker(groupAssembly.assembleIngestion(progressId, Set.copyOf(fileIds)));
    }

    private void wakeMetadataWorker(List<Long> released) {
        if (released.isEmpty()) return;
        try { events.publishEvent(new MetadataReady(released)); }
        catch (RuntimeException ex) {
            // 待办已经提交，通知失败时由数据库轮询重新发现。
            log.warn("已放行的文件组等待轮询领取: fileCount={}", released.size(), ex);
        }
    }

    private void notifyMetadataResult(List<Long> fileIds, Boolean succeeded) {
        try { events.publishEvent(new MetadataProgress(fileIds, succeeded)); }
        catch (RuntimeException ex) { log.debug("文件解析结果通知不可用: fileCount={}", fileIds.size(), ex); }
    }

    public void renewIngestionWaiting(String progressId) {
        spatialMapper.renewIngestionWaiting(progressId, LocalDateTime.now().plusMinutes(15));
    }

    /** 接入前置阶段失去活动后明确失败，保留文件供删除后重新录入。 */
    public void expireIngestionWaiting() {
        transactions.executeWithoutResult(status -> {
            List<Long> expired = spatialMapper.expireIngestionWaiting();
            if (!expired.isEmpty()) notifyMetadataResult(expired, false);
        });
    }

    public void extract(Long fileId) {
        GisFileMeta claim = transactions.execute(status -> spatialMapper.claim(fileId, LocalDateTime.now().plusMinutes(15)));
        if (claim == null) return;
        GisFileGroup group = fileGroups.startExtraction(claim);
        if (group == null) return;
        List<GisFileMeta> members = fileGroups.members(group.getId());
        List<Long> memberIds = members.stream().map(GisFileMeta::getId).toList();
        notifyMetadataResult(memberIds, null);
        Consumer<ProgressStage> progress = metadataProgress(claim);
        Runnable heartbeat = leaseHeartbeat(claim);
        Runnable claimGuard = () -> {
            // 与删除和任务提交保持同一锁顺序，避免建层外键回锁数据集时形成环路。
            if (dataSetMapper.selectActiveByIdForUpdate(claim.getDataSetId()) == null
                    || !fileGroups.lockCurrent(group) || spatialMapper.lockClaim(fileId, claim.getMetadataVersion()) == null)
                throw new MetadataException("LEASE_LOST", "文件组输入版本或解析租约已失效");
        };
        List<GisFileSpatialMetadata> metadata = new ArrayList<>();
        VectorLayerService.VectorExtraction vectorResult = null;
        String errorCode = null;
        String errorMessage = null;
        try (var context = prepareWithSnapshot(claim, group, members, claimGuard, heartbeat, progress)) {
            progress.accept(ProgressStage.determinate("METADATA_READING", "读取文件组空间信息", 0, 1, ProgressUnit.OPERATION));
            List<VectorLayerService.ImportLayer> vectorInputs = new ArrayList<>();
            for (var source : context.vectors()) {
                heartbeat.run();
                GisFileSpatialMetadata item = newMetadata(claim, source.key(), source.name());
                vector(source.geoJsonPath(), item, heartbeat, progress);
                preserveSource(item, source.sourceCrs(), source.sourceExtent(), source.metadata(), group.getFormat());
                metadata.add(item);
                long count = objectMapper.readTree(item.getExtraMetadata()).path("featureCount").asLong();
                String collectionKey = source.metadata() == null ? source.key()
                        : source.metadata().path("sourceCollectionKey").asText(source.key());
                vectorInputs.add(new VectorLayerService.ImportLayer(source.key(), collectionKey, source.name(), source.geoJsonPath(), count));
            }
            if (!vectorInputs.isEmpty()) {
                vectorResult = vectorLayers.importSource(claim, vectorInputs, claimGuard, heartbeat, progress);
                for (GisFileSpatialMetadata item : metadata) {
                    var extra = (tools.jackson.databind.node.ObjectNode) objectMapper.readTree(item.getExtraMetadata());
                    extra.set("vectorImport", objectMapper.valueToTree(vectorResult));
                    extra.put("vectorPlacement", claim.getVectorPlacement());
                    extra.put("vectorDatasetStyleId", claim.getVectorDatasetStyleId().toString());
                    item.setExtraMetadata(objectMapper.writeValueAsString(extra));
                }
            }
            GisDataSet dataSet = dataSetMapper.selectById(claim.getDataSetId());
            if (dataSet == null) throw new MetadataException("MISSING_DATASET", "文件所属数据集不存在");
            for (var source : context.rasters()) {
                heartbeat.run();
                GisFileSpatialMetadata item = newMetadata(claim, source.key(), source.name());
                rasterExtractor.extract(source.metadata(), item, Long.valueOf(1).equals(dataSet.getCategoryId()));
                preserveSource(item, source.sourceCrs(), source.sourceExtent(), source.metadata(), group.getFormat());
                metadata.add(item);
            }
            if (metadata.isEmpty() && vectorResult == null)
                throw new MetadataException("EMPTY_DATASET", "文件组中没有可读取的数据集合");
            context.verifySources();
        } catch (ControlledWorkspaceResolver.SourceException ex) {
            errorCode = ex.code(); errorMessage = ex.getMessage();
        } catch (GdalDatasetReader.ReaderException ex) {
            errorCode = ex.code(); errorMessage = ex.getMessage();
        } catch (VectorLayerService.ImportException ex) {
            errorCode = ex.code(); errorMessage = ex.getMessage();
        } catch (MetadataException ex) {
            if ("LEASE_LOST".equals(ex.code)) return;
            errorCode = ex.code; errorMessage = ex.getMessage();
        } catch (RasterSpatialMetadataExtractor.ExtractionException ex) {
            errorCode = ex.code(); errorMessage = ex.getMessage();
        } catch (Exception ex) {
            errorCode = "EXTRACTION_FAILED"; errorMessage = ex.getMessage();
            log.warn("文件组空间元数据提取失败: groupId={}, fileId={}", group.getId(), fileId, ex);
        }
        List<GisFileSpatialMetadata> extracted = errorCode == null ? List.copyOf(metadata) : List.of();
        VectorLayerService.VectorExtraction extractedVector = errorCode == null ? vectorResult : null;
        String code = errorCode;
        String message = errorMessage;
        if (code == null) progress.accept(ProgressStage.determinate("COMMITTING", "提交文件组空间信息与导入结果", 0, 1, ProgressUnit.OPERATION));
        transactions.executeWithoutResult(status -> {
            if (dataSetMapper.selectActiveByIdForUpdate(claim.getDataSetId()) == null || !fileGroups.lockCurrent(group)) return;
            GisFileMeta locked = spatialMapper.lockClaim(fileId, claim.getMetadataVersion());
            if (locked == null) return;
            if (code != null) {
                gisVectorFeatureMapper.deleteExtractingLayersBySource(fileId);
                gisVectorResourceMapper.retireUnusedWorkingResources(fileId);
            }
            spatialMapper.deleteByFileId(fileId);
            for (GisFileSpatialMetadata item : extracted) spatialMapper.insert(item);
            if (extractedVector != null) {
                vectorDataSetStyles.require(claim.getDataSetId(), true);
                for (Long layerId : extractedVector.layerIds()) {
                    // 工作包构建时已校验并登记数量和范围，不能再从 PostGIS 空表覆盖汇总。
                    if (gisVectorFeatureMapper.setLayerStatus(layerId, "READY") != 1)
                        throw new IllegalStateException("矢量图层提取结果提交失败: " + fileId);
                }
                gisVectorStyleMapper.bumpDataSetRevision(claim.getDataSetId(), true, true);
            }
            String result = code == null ? "COMPLETED" : "FAILED";
            fileMapper.update(null, new LambdaUpdateWrapper<GisFileMeta>()
                    .eq(GisFileMeta::getId, fileId)
                    .set(GisFileMeta::getMetadataStatus, result)
                    .set(GisFileMeta::getMetadataLeaseExpiresAt, null)
                    .set(GisFileMeta::getMetadataErrorCode, code)
                    .set(GisFileMeta::getMetadataErrorMessage, abbreviate(message))
                    .set(GisFileMeta::getMetadataExtractedAt, LocalDateTime.now())
                    .set(GisFileMeta::getRepresentativeLongitude, null)
                    .set(GisFileMeta::getRepresentativeLatitude, null)
                    .set(GisFileMeta::getRepresentativeLayerKey, null)
                    .set(GisFileMeta::getRepresentativeExtentKind, null)
                    .set(GisFileMeta::getUpdateTime, LocalDateTime.now()));
            fileGroups.finishExtraction(group, result, code, message);
            notifyMetadataResult(memberIds, code == null);
        });
        progress.accept(code == null ? ProgressStage.determinate("COMMITTING", "文件组导入完成", 1, 1, ProgressUnit.OPERATION)
                : ProgressStage.indeterminate("FAILED", message));
    }

    private GdalDatasetReader.ReadContext prepareWithSnapshot(GisFileMeta claim, GisFileGroup group,
            List<GisFileMeta> members, Runnable guard, Runnable heartbeat, Consumer<ProgressStage> progress) throws IOException {
        if (org.ocean.admin.gis.entity.GisFileFormat.valueOf(group.getFormat()).isVector())
            vectorResources.capture(claim, group, members, guard, heartbeat, progress);
        return datasetReader.prepare(group, members, heartbeat, progress);
    }

    private GisFileSpatialMetadata newMetadata(GisFileMeta source, String key, String name) {
        GisFileSpatialMetadata result = new GisFileSpatialMetadata();
        result.setId(IdWorker.getId()); result.setFileMetaId(source.getId());
        result.setLayerKey(key); result.setLayerName(name);
        result.setCalculationDetails("{}"); result.setExtraMetadata("{}");
        return result;
    }

    /** 标准化输入仅用于执行，来源坐标与原始描述必须单独保留。 */
    private void preserveSource(GisFileSpatialMetadata metadata, String sourceCrs,
            JsonNode sourceExtent, JsonNode sourceDetails, String format) throws Exception {
        if (sourceDetails == null || sourceDetails.isNull()) return;
        if (sourceCrs != null && !sourceCrs.isBlank()) {
            var crs = sourceCrs.startsWith("EPSG:") || sourceCrs.startsWith("OGC:")
                    ? CRS.decode(sourceCrs, true) : CRS.parseWKT(sourceCrs);
            metadata.setSourceCrsWkt(crs.toWKT());
            try { metadata.setSourceCrsCode(CRS.lookupIdentifier(crs, true)); }
            catch (Exception ignored) { metadata.setSourceCrsCode(null); }
            metadata.setSourceUnit(crs.getCoordinateSystem().getAxis(0).getUnit().toString());
        } else {
            metadata.setSourceCrsCode(null);
            metadata.setSourceCrsWkt(null);
            metadata.setSourceUnit(null);
        }
        // 未知源范围用 JSON null 表示，不能保留标准化数据的经纬度范围并标成源投影。
        metadata.setSourceExtent(sourceExtent == null ? "null" : objectMapper.writeValueAsString(sourceExtent));
        var extra = (tools.jackson.databind.node.ObjectNode) objectMapper.readTree(metadata.getExtraMetadata());
        extra.put("sourceFormat", format);
        extra.set("sourceMetadata", sourceDetails);
        metadata.setExtraMetadata(objectMapper.writeValueAsString(extra));
    }
    /** 按文件来源发现不可用时立即使空间查询失效，同时撤销旧提取任务的提交资格。 */
    public void markSourceUnavailable(Long fileId, String code, String message) {
        transactions.executeWithoutResult(status -> {
            GisFileMeta located = fileMapper.selectById(fileId);
            if (located == null || !"WORKSPACE".equals(located.getSourceType())) return;
            if (dataSetMapper.selectActiveByIdForUpdate(located.getDataSetId()) == null) return;
            located = fileMapper.selectById(fileId);
            if (located == null) return;
            GisFileGroup group = located.getFileGroupId() == null ? null : groupMapper.lock(located.getFileGroupId());
            Long entryId = group == null || group.getEntryFileId() == null ? fileId : group.getEntryFileId();
            GisFileMeta source = fileMapper.selectActiveByIdForUpdate(entryId);
            if (source == null) return;
            if (group != null) {
                boolean hadSuccess = "COMPLETED".equals(group.getParseStatus())
                        || "REIMPORT_REQUIRED".equals(group.getParseStatus()) || gisVectorResourceMapper.countSourceReferences(entryId) > 0;
                group.setInputRevision(group.getInputRevision() + 1);
                group.setFingerprint(null);
                group.setAssemblyStatus("BLOCKED");
                group.setParseStatus(hadSuccess ? "REIMPORT_REQUIRED" : "PARKED");
                group.setErrorCode(code); group.setErrorMessage(abbreviate(message));
                groupMapper.updateState(group);
            }
            fileMapper.update(null, new LambdaUpdateWrapper<GisFileMeta>()
                    .eq(GisFileMeta::getId, entryId)
                    .set(GisFileMeta::getMetadataStatus, "FAILED")
                    .setSql("metadata_version = metadata_version + 1")
                    .set(GisFileMeta::getMetadataLeaseExpiresAt, null)
                    .set(GisFileMeta::getRepresentativeLongitude, null)
                    .set(GisFileMeta::getRepresentativeLatitude, null)
                    .set(GisFileMeta::getRepresentativeLayerKey, null)
                    .set(GisFileMeta::getRepresentativeExtentKind, null)
                    .set(GisFileMeta::getMetadataErrorCode, code)
                    .set(GisFileMeta::getMetadataErrorMessage, abbreviate(message))
                    .set(GisFileMeta::getUpdateTime, LocalDateTime.now()));
            List<Long> affected = group == null ? List.of(fileId)
                    : fileGroups.members(group.getId()).stream().map(GisFileMeta::getId).toList();
            notifyMetadataResult(affected, false);
        });
    }
    private Consumer<ProgressStage> metadataProgress(GisFileMeta claim) {
        return ProgressStage.throttled(work -> {
            try {
                events.publishEvent(new MetadataWork(claim.getId(), claim.getMetadataVersion(), work));
            } catch (RuntimeException ex) {
                log.warn("文件解析进度通知失败: fileId={}, reason={}", claim.getId(), ex.getMessage());
            }
        });
    }

    public void populate(List<GisFileMetaVO> records, boolean includeGeometry) {
        if (records.isEmpty()) return;
        Map<Long, List<GisFileSpatialMetadata>> grouped = spatialMapper.selectByFileIds(
                        records.stream().map(GisFileMetaVO::getId).toList(), includeGeometry).stream()
                .collect(Collectors.groupingBy(GisFileSpatialMetadata::getFileMetaId));
        for (GisFileMetaVO record : records) {
            record.setSpatialReferences(grouped.getOrDefault(record.getId(), List.of()).stream()
                    .map(item -> new GisFileMetaVO.SpatialReference(item.getLayerKey(), item.getLayerName(),
                            item.getDataKind(), item.getSourceCrsCode(), item.getSourceCrsWkt(), item.getSourceUnit(),
                            json(item.getSourceExtent()), item.getGeographicExtent(), item.getExtentKind(),
                            item.getWest(), item.getSouth(), item.getEast(), item.getNorth(),
                            item.getRasterWidth(), item.getRasterHeight(), item.getBandCount(),
                            item.getResolutionX(), item.getResolutionY(), item.getResolutionUnit(),
                            item.getTileMatrixSetId(), item.getTileWidth(), item.getTileHeight(),
                            item.getRecommendedMaxZoom(), json(item.getCalculationDetails()), json(item.getExtraMetadata())))
                    .toList());
        }
    }

    private JsonNode json(String value) {
        return value == null ? null : objectMapper.readTree(value);
    }

    private Runnable leaseHeartbeat(GisFileMeta claim) {
        return new Runnable() {
            private long renewedAt = System.nanoTime();

            @Override public synchronized void run() {
                long now = System.nanoTime();
                if (now - renewedAt < TimeUnit.SECONDS.toNanos(30)) return;
                if (spatialMapper.renewLease(claim.getId(), claim.getMetadataVersion(), LocalDateTime.now().plusMinutes(15)) != 1) {
                    throw new MetadataException("LEASE_LOST", "解析任务租约已失效");
                }
                renewedAt = now;
                events.publishEvent(new MetadataProgress(List.of(claim.getId()), null));
            }
        };
    }

    private void vector(Path path, GisFileSpatialMetadata metadata, Runnable heartbeat, Consumer<ProgressStage> progress) throws Exception {
        VectorDescription description = new VectorDescription();
        long totalBytes = Files.size(path);
        progress.accept(ProgressStage.determinate("GEOJSON_PARSING", "检查 GeoJSON 结构和要素", 0, totalBytes, ProgressUnit.BYTE));
        try (JsonParser parser = GeoJsonFeatureReader.openImport(path)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new MetadataException("INVALID_GEOJSON", "GeoJSON 根节点必须为对象");
            readGeoJsonObject(parser, description, () -> {
                heartbeat.run();
                long offset = parser.currentLocation().getByteOffset();
                if (offset >= 0) progress.accept(ProgressStage.determinate("GEOJSON_PARSING", "检查 GeoJSON 结构和要素",
                        Math.min(offset, totalBytes - 1), totalBytes, ProgressUnit.BYTE));
            }, 0);
            if (parser.nextToken() != null) throw new MetadataException("INVALID_GEOJSON", "GeoJSON 根节点之后存在额外内容");
        }
        metadata.setDataKind("VECTOR");
        metadata.setExtentKind("VECTOR_ENVELOPE");
        metadata.setSourceCrsCode("OGC:CRS84");
        metadata.setSourceCrsWkt(CRS.decode("EPSG:4326", true).toWKT());
        metadata.setSourceUnit("degree");
        metadata.setSourceExtent("null");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("featureCount", description.features);
        extra.put("geometryTypes", description.types);
        if (description.declaredCrs != null) extra.put("declaredCrs", description.declaredCrs);
        metadata.setExtraMetadata(objectMapper.writeValueAsString(extra));
        progress.accept(ProgressStage.determinate("GEOJSON_PARSING", "GeoJSON 结构和要素检查完成", totalBytes, totalBytes, ProgressUnit.BYTE));
    }

    /** 流式读取几何坐标，跳过属性，不把整个大型 GeoJSON 加载进内存。 */
    private void readGeoJsonObject(JsonParser parser, VectorDescription description, Runnable heartbeat, int depth) throws Exception {
        if (depth > 64) throw new MetadataException("INVALID_GEOJSON", "GeoJSON 嵌套层级过深");
        heartbeat.run();
        String type = null;
        Set<String> members = new HashSet<>();
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            if (parser.currentToken() != JsonToken.PROPERTY_NAME) throw new MetadataException("INVALID_GEOJSON", "GeoJSON 对象结构无效");
            String name = parser.currentName();
            JsonToken value = parser.nextToken();
            switch (name) {
                case "type" -> {
                    if (value != JsonToken.VALUE_STRING) throw new MetadataException("INVALID_GEOJSON", "GeoJSON type 必须为字符串");
                    type = parser.getString();
                }
                case "crs" -> {
                    try {
                        if (depth == 0 && description.declaredCrs != null) throw new IllegalArgumentException("文件顶层 crs 不能重复");
                        description.declaredCrs = geoJsonReader.readSourceCrs(parser, depth);
                    } catch (IllegalArgumentException ex) {
                        throw new MetadataException("UNSUPPORTED_CRS", ex.getMessage());
                    }
                }
                case "features", "geometries" -> {
                    members.add(name);
                    if (value != JsonToken.START_ARRAY) throw new MetadataException("INVALID_GEOJSON", name + " 必须为数组");
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        if (parser.currentToken() != JsonToken.START_OBJECT) throw new MetadataException("INVALID_GEOJSON", "GeoJSON 数组成员必须为对象");
                        readGeoJsonObject(parser, description, heartbeat, depth + 1);
                    }
                }
                case "geometry" -> {
                    members.add(name);
                    if (value == JsonToken.START_OBJECT) readGeoJsonObject(parser, description, heartbeat, depth + 1);
                    else if (value != JsonToken.VALUE_NULL) throw new MetadataException("INVALID_GEOJSON", "geometry 必须为对象或 null");
                }
                case "coordinates" -> {
                    members.add(name);
                    if (value != JsonToken.START_ARRAY) throw new MetadataException("INVALID_GEOJSON", "coordinates 必须为数组");
                    validateCoordinates(parser, heartbeat, 0);
                }
                default -> parser.skipChildren();
            }
        }
        if (type == null) throw new MetadataException("INVALID_GEOJSON", "GeoJSON 缺少 type");
        switch (type) {
            case "FeatureCollection" -> requireMember(members, "features");
            case "Feature" -> { requireMember(members, "geometry"); description.features++; }
            case "GeometryCollection" -> { requireMember(members, "geometries"); description.types.add(type); }
            case "Point", "MultiPoint", "LineString", "MultiLineString", "Polygon", "MultiPolygon" -> {
                requireMember(members, "coordinates"); description.types.add(type);
            }
            default -> throw new MetadataException("INVALID_GEOJSON", "未知 GeoJSON 类型: " + type);
        }
    }

    private void requireMember(Set<String> members, String member) {
        if (members.size() != 1 || !members.contains(member)) throw new MetadataException("INVALID_GEOJSON", "GeoJSON 几何成员与 type 不匹配");
    }

    private void validateCoordinates(JsonParser parser, Runnable heartbeat, int depth) throws Exception {
        if (depth > 8) throw new MetadataException("INVALID_GEOJSON", "坐标数组嵌套过深");
        heartbeat.run();
        int count = 0;
        double longitude = 0;
        double latitude = 0;
        boolean nested = false;
        while (parser.nextToken() != JsonToken.END_ARRAY) {
            if (parser.currentToken() == JsonToken.START_ARRAY) {
                if (count > 0) throw new MetadataException("INVALID_GEOJSON", "坐标数组结构不一致");
                nested = true;
                validateCoordinates(parser, heartbeat, depth + 1);
            } else if (parser.currentToken() != null && parser.currentToken().isNumeric() && !nested) {
                double coordinate = parser.getDoubleValue();
                if (!Double.isFinite(coordinate)) throw new MetadataException("INVALID_GEOJSON", "坐标必须为有限数值");
                if (count == 0) longitude = coordinate;
                if (count == 1) latitude = coordinate;
                count++;
            } else throw new MetadataException("INVALID_GEOJSON", "坐标数组必须只包含坐标或子数组");
        }
        if (count == 0) return;
        if (count < 2 || longitude < -180 || longitude > 180 || latitude < -90 || latitude > 90) {
            throw new MetadataException("INVALID_GEOJSON", "GeoJSON 坐标必须为合法的经度/纬度");
        }
    }

    private String abbreviate(String message) {
        return message == null ? null : message.substring(0, Math.min(message.length(), 1000));
    }

    private static final class VectorDescription {
        private final Set<String> types = new TreeSet<>();
        private long features;
        private String declaredCrs;
    }

    private static final class MetadataException extends RuntimeException {
        private final String code;
        private MetadataException(String code, String message) { super(message); this.code = code; }
    }
}
