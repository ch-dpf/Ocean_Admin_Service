package org.ocean.admin.gis.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.geotools.referencing.CRS;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.entity.GisFileGroup;
import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.entity.GisDataSet;
import org.ocean.admin.gis.entity.GisFileSpatialMetadata;
import org.ocean.admin.gis.ingestion.RasterIngestionService;
import org.ocean.admin.gis.ingestion.VectorIngestionService;
import org.ocean.admin.gis.ingestion.vector.GeoJsonIngestionReader;
import org.ocean.admin.gis.mapper.GisFileMetaMapper;
import org.ocean.admin.gis.mapper.GisFileGroupMapper;
import org.ocean.admin.gis.mapper.GisDataSetMapper;
import org.ocean.admin.gis.mapper.GisFileSpatialMetadataMapper;
import org.ocean.admin.gis.mapper.GisVectorResourceMapper;
import org.ocean.admin.gis.processing.input.ControlledWorkspaceResolver;
import org.ocean.admin.gis.vo.GisFileMetaVO;
import org.ocean.admin.gis.progress.ProgressStage;
import org.springframework.stereotype.Service;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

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
    private final GisFileSpatialMetadataMapper spatialMapper;
    private final RasterIngestionService rasterIngestion;
    private final VectorIngestionService vectorIngestion;
    private final FileGroupService fileGroups;
    private final FileGroupAssemblyService groupAssembly;
    private final GisFileMetaMapper fileMapper;
    private final GisFileGroupMapper groupMapper;
    private final GisDataSetMapper dataSetMapper;
    private final ControlledWorkspaceResolver sources;
    private final GisVectorResourceMapper gisVectorResourceMapper;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactions;
    private final ApplicationEventPublisher events;

    /** null表示领取或心跳，true/false表示已提交的解析或删除结果。事件不创建业务任务。 */
    public record MetadataReady(List<Long> fileIds) {
        public MetadataReady {
            fileIds = List.copyOf(fileIds);
        }
    }

    /** 扫描结束后一次放行；过期或已被删除的等待文件不再获得执行资格。 */
    public void releaseIngestion(String progressId) {
        wakeMetadataWorker(groupAssembly.assembleIngestion(progressId));
    }

    /** 已确认配套范围的成员可以先放行；完整批次仍由来源端收口。 */
    public void releaseIngestionFiles(String progressId, List<Long> fileIds) {
        if (!fileIds.isEmpty()) {
            wakeMetadataWorker(groupAssembly.assembleIngestion(progressId, Set.copyOf(fileIds)));
        }
    }

    private void wakeMetadataWorker(List<Long> released) {
        if (released.isEmpty()) {
            return;
        }
        try {
            events.publishEvent(new MetadataReady(released));
        } catch (RuntimeException ex) {
            // 待办已经提交，通知失败时由数据库轮询重新发现。
            log.warn("已放行的文件组等待轮询领取: fileCount={}", released.size(), ex);
        }
    }

    public void renewIngestionWaiting(String progressId) {
        spatialMapper.renewIngestionWaiting(progressId, LocalDateTime.now().plusMinutes(15));
    }

    /** 接入前置阶段失去活动后明确失败，保留文件供删除后重新录入。 */
    public void expireIngestionWaiting() {
        transactions.executeWithoutResult(status -> spatialMapper.expireIngestionWaiting());
    }

    public void extract(Long fileId) {
        GisFileMeta claim =
                transactions.execute(
                        status -> spatialMapper.claim(fileId, LocalDateTime.now().plusMinutes(15)));
        if (claim == null) {
            return;
        }
        GisFileGroup group = fileGroups.startExtraction(claim);
        if (group == null) {
            return;
        }
        List<GisFileMeta> members = fileGroups.members(group.getId());
        Consumer<ProgressStage> progress = ignored -> {};
        Runnable heartbeat = leaseHeartbeat(claim);
        Runnable claimGuard =
                () -> {
                    // 与删除和任务提交保持同一锁顺序，避免建层外键回锁数据集时形成环路。
                    if (dataSetMapper.selectActiveByIdForUpdate(claim.getDataSetId()) == null
                            || !fileGroups.lockCurrent(group)
                            || spatialMapper.lockClaim(fileId, claim.getMetadataVersion())
                                    == null) {
                        throw new MetadataException("LEASE_LOST", "文件组输入版本或解析租约已失效");
                    }
                };
        MetadataOutput output = new MetadataOutput(claim.getId(), group.getFormat(), objectMapper);
        VectorLayerService.VectorExtraction vectorResult = null;
        boolean vector = false;
        String errorCode = null;
        String errorMessage = null;
        try {
            vector = ingestionFormat(group).isVector();
            GisDataSet dataSet = dataSetMapper.selectById(claim.getDataSetId());
            if (dataSet == null) {
                throw new MetadataException("MISSING_DATASET", "文件所属数据集不存在");
            }
            if (vector) {
                vectorResult =
                        vectorIngestion.importFeatures(
                                claim, group, members, claimGuard, heartbeat, progress, output);
            } else {
                rasterIngestion.readMetadata(
                        group,
                        members,
                        Long.valueOf(1).equals(dataSet.getCategoryId()),
                        heartbeat,
                        progress,
                        output);
            }
            if (output.records.isEmpty() && vectorResult == null) {
                throw new MetadataException("EMPTY_DATASET", "文件组中没有可读取的数据集合");
            }
        } catch (ControlledWorkspaceResolver.SourceException ex) {
            errorCode = ex.code();
            errorMessage = ex.getMessage();
        } catch (GdalDatasetReader.ReaderException ex) {
            errorCode = ex.code();
            errorMessage = ex.getMessage();
        } catch (VectorLayerService.ImportException ex) {
            errorCode = ex.code();
            errorMessage = ex.getMessage();
        } catch (GeoJsonIngestionReader.ReadException ex) {
            errorCode = ex.code();
            errorMessage = ex.getMessage();
        } catch (MetadataException ex) {
            if ("LEASE_LOST".equals(ex.code)) {
                return;
            }
            errorCode = ex.code;
            errorMessage = ex.getMessage();
        } catch (RasterSpatialMetadataExtractor.ExtractionException ex) {
            errorCode = ex.code();
            errorMessage = ex.getMessage();
        } catch (Exception ex) {
            errorCode = "EXTRACTION_FAILED";
            errorMessage = ex.getMessage();
            log.warn("文件组空间元数据提取失败: groupId={}, fileId={}", group.getId(), fileId, ex);
        }
        List<GisFileSpatialMetadata> extracted = errorCode == null ? output.records() : List.of();
        VectorLayerService.VectorExtraction extractedVector =
                errorCode == null ? vectorResult : null;
        boolean vectorGroup = vector;
        String code = errorCode;
        String message = errorMessage;
        transactions.executeWithoutResult(
                status -> {
                    if (dataSetMapper.selectActiveByIdForUpdate(claim.getDataSetId()) == null
                            || !fileGroups.lockCurrent(group)) {
                        return;
                    }
                    GisFileMeta locked =
                            spatialMapper.lockClaim(fileId, claim.getMetadataVersion());
                    if (locked == null) {
                        return;
                    }
                    if (vectorGroup && code != null) {
                        vectorIngestion.discardIncompleteLayers(fileId);
                    }
                    spatialMapper.deleteByFileId(fileId);
                    for (GisFileSpatialMetadata item : extracted) {
                        spatialMapper.insert(item);
                    }
                    if (extractedVector != null) {
                        vectorIngestion.publishLayers(claim, extractedVector);
                    }
                    String result = code == null ? "COMPLETED" : "FAILED";
                    fileMapper.update(
                            null,
                            new LambdaUpdateWrapper<GisFileMeta>()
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
                });
    }

    private GisFileFormat ingestionFormat(GisFileGroup group) {
        try {
            return GisFileFormat.valueOf(group.getFormat());
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new MetadataException("UNSUPPORTED_FORMAT", "文件组格式未被支持");
        }
    }

    /** 两条接入流程共用待提交记录及原始来源描述。 */
    public static final class MetadataOutput {
        private final Long fileId;
        private final String format;
        private final ObjectMapper objectMapper;
        private final List<GisFileSpatialMetadata> records = new ArrayList<>();

        private MetadataOutput(Long fileId, String format, ObjectMapper objectMapper) {
            this.fileId = fileId;
            this.format = format;
            this.objectMapper = objectMapper;
        }

        public GisFileSpatialMetadata add(String key, String name) {
            GisFileSpatialMetadata item = new GisFileSpatialMetadata();
            item.setId(IdWorker.getId());
            item.setFileMetaId(fileId);
            item.setLayerKey(key);
            item.setLayerName(name);
            item.setCalculationDetails("{}");
            item.setExtraMetadata("{}");
            records.add(item);
            return item;
        }

        public List<GisFileSpatialMetadata> records() {
            return List.copyOf(records);
        }

        /** 来源坐标与标准化描述分别保存。 */
        public void preserveSource(
                GisFileSpatialMetadata metadata,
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
            extra.put("sourceFormat", format);
            extra.set("sourceMetadata", sourceDetails);
            metadata.setExtraMetadata(objectMapper.writeValueAsString(extra));
        }
    }

    /** 按文件来源发现不可用时立即使空间查询失效，同时撤销旧提取任务的提交资格。 */
    public void markSourceUnavailable(Long fileId, String code, String message) {
        transactions.executeWithoutResult(
                status -> {
                    GisFileMeta located = fileMapper.selectById(fileId);
                    if (located == null || !"WORKSPACE".equals(located.getSourceType())) {
                        return;
                    }
                    if (dataSetMapper.selectActiveByIdForUpdate(located.getDataSetId()) == null) {
                        return;
                    }
                    located = fileMapper.selectById(fileId);
                    if (located == null) {
                        return;
                    }
                    GisFileGroup group =
                            located.getFileGroupId() == null
                                    ? null
                                    : groupMapper.lock(located.getFileGroupId());
                    Long entryId =
                            group == null || group.getEntryFileId() == null
                                    ? fileId
                                    : group.getEntryFileId();
                    GisFileMeta source = fileMapper.selectActiveByIdForUpdate(entryId);
                    if (source == null) {
                        return;
                    }
                    if (group != null) {
                        boolean hadSuccess =
                                "COMPLETED".equals(group.getParseStatus())
                                        || "REIMPORT_REQUIRED".equals(group.getParseStatus())
                                        || gisVectorResourceMapper.countSourceReferences(entryId)
                                                > 0;
                        group.setInputRevision(group.getInputRevision() + 1);
                        group.setFingerprint(null);
                        group.setAssemblyStatus("BLOCKED");
                        group.setParseStatus(hadSuccess ? "REIMPORT_REQUIRED" : "PARKED");
                        group.setErrorCode(code);
                        group.setErrorMessage(abbreviate(message));
                        groupMapper.updateState(group);
                    }
                    fileMapper.update(
                            null,
                            new LambdaUpdateWrapper<GisFileMeta>()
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
                });
    }

    public void populate(List<GisFileMetaVO> records, boolean includeGeometry) {
        if (records.isEmpty()) {
            return;
        }
        Map<Long, List<GisFileSpatialMetadata>> grouped =
                spatialMapper
                        .selectByFileIds(
                                records.stream().map(GisFileMetaVO::getId).toList(),
                                includeGeometry)
                        .stream()
                        .collect(Collectors.groupingBy(GisFileSpatialMetadata::getFileMetaId));
        for (GisFileMetaVO record : records) {
            record.setSpatialReferences(
                    grouped.getOrDefault(record.getId(), List.of()).stream()
                            .map(
                                    item ->
                                            new GisFileMetaVO.SpatialReference(
                                                    item.getLayerKey(),
                                                    item.getLayerName(),
                                                    item.getDataKind(),
                                                    item.getSourceCrsCode(),
                                                    item.getSourceCrsWkt(),
                                                    item.getSourceUnit(),
                                                    json(item.getSourceExtent()),
                                                    item.getGeographicExtent(),
                                                    item.getExtentKind(),
                                                    item.getWest(),
                                                    item.getSouth(),
                                                    item.getEast(),
                                                    item.getNorth(),
                                                    item.getRasterWidth(),
                                                    item.getRasterHeight(),
                                                    item.getBandCount(),
                                                    item.getResolutionX(),
                                                    item.getResolutionY(),
                                                    item.getResolutionUnit(),
                                                    item.getTileMatrixSetId(),
                                                    item.getTileWidth(),
                                                    item.getTileHeight(),
                                                    item.getRecommendedMaxZoom(),
                                                    json(item.getCalculationDetails()),
                                                    json(item.getExtraMetadata())))
                            .toList());
        }
    }

    private JsonNode json(String value) {
        return value == null ? null : objectMapper.readTree(value);
    }

    private Runnable leaseHeartbeat(GisFileMeta claim) {
        return new Runnable() {
            private long renewedAt = System.nanoTime();

            @Override
            public synchronized void run() {
                long now = System.nanoTime();
                if (now - renewedAt < TimeUnit.SECONDS.toNanos(30)) {
                    return;
                }
                if (spatialMapper.renewLease(
                                claim.getId(),
                                claim.getMetadataVersion(),
                                LocalDateTime.now().plusMinutes(15))
                        != 1) {
                    throw new MetadataException("LEASE_LOST", "解析任务租约已失效");
                }
                renewedAt = now;
            }
        };
    }

    private String abbreviate(String message) {
        return message == null ? null : message.substring(0, Math.min(message.length(), 1000));
    }

    private static final class MetadataException extends RuntimeException {
        private final String code;

        private MetadataException(String code, String message) {
            super(message);
            this.code = code;
        }
    }
}
