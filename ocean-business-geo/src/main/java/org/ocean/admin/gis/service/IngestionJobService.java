package org.ocean.admin.gis.service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.entity.GisDataSet;
import org.ocean.admin.gis.entity.GisDataSetCategory;
import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.entity.GisFileGroup;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.entity.GisIngestionBatch;
import org.ocean.admin.gis.entity.GisIngestionJob;
import org.ocean.admin.gis.entity.GisIngestionJob.Member;
import org.ocean.admin.gis.entity.GisRasterSpatialMetadata;
import org.ocean.admin.gis.ingestion.RasterIngestionService;
import org.ocean.admin.gis.ingestion.RasterIngestionService.RasterMetadataOutput;
import org.ocean.admin.gis.ingestion.VectorIngestionService;
import org.ocean.admin.gis.ingestion.vector.GeoJsonIngestionReader;
import org.ocean.admin.gis.mapper.GisDataSetMapper;
import org.ocean.admin.gis.mapper.GisFileGroupMapper;
import org.ocean.admin.gis.mapper.GisFileMetaMapper;
import org.ocean.admin.gis.mapper.GisFileSpatialMetadataMapper;
import org.ocean.admin.gis.mapper.GisIngestionJobMapper;
import org.ocean.admin.gis.processing.input.ControlledWorkspaceResolver;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.RealtimeProgressService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** 领取后的文件组在一个线程中执行，短事务逐步保存可恢复的状态。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class IngestionJobService {
    private final GisIngestionJobMapper jobs;
    private final GisFileMetaMapper files;
    private final GisFileGroupMapper groups;
    private final WorkspaceImportService workspace;
    private final FileUploadService uploads;
    private final FileGroupAssemblyService assembly;
    private final GisDataSetMapper dataSets;
    private final GisFileSpatialMetadataMapper spatialMapper;
    private final RasterIngestionService rasterIngestion;
    private final VectorIngestionService vectorIngestion;
    private final FileGroupService fileGroups;
    private final TransactionTemplate transactions;
    private final IngestionBatchService batches;
    private final RealtimeProgressService progress;
    private final ObjectMapper json;

    public List<GisIngestionJob> candidates(boolean vector) {
        return jobs.candidates(vector);
    }

    public GisIngestionJob claim(Long id) {
        return jobs.claim(id);
    }

    public void execute(GisIngestionJob job) {
        String itemId = job.getId().toString();
        Runnable heartbeat = jobHeartbeat(job);
        Runnable guard = () -> {
            heartbeat.run();
            guard(job);
        };
        Consumer<ProgressStage> report = ProgressStage.throttled(stage ->
                progress.reportIngestionGroup(
                        job.getBatchId(), itemId, job.getGroupName(), stage, job.getClaimVersion()));
        boolean committed = false;
        try {
            batches.publish(job.getBatchId());
            boolean completed = process(job, guard, heartbeat, report);
            job.setStatus(completed ? "COMPLETED" : "SKIPPED");
            committed = jobs.finish(job) == 1;
        } catch (GroupBusy ex) {
            committed = jobs.postpone(job) == 1;
        } catch (RuntimeException ex) {
            job.setStatus("FAILED");
            String message = Objects.toString(ex.getMessage(), "文件组接入失败");
            job.setErrorMessage(message.substring(0, Math.min(1000, message.length())));
            committed = jobs.finish(job) == 1;
            log.warn("文件组接入未完成: batchId={}, jobId={}", job.getBatchId(), job.getId(), ex);
        } finally {
            if (committed) {
                progress.reportIngestionGroup(
                        job.getBatchId(), itemId, job.getGroupName(), null, job.getClaimVersion());
                batches.publish(job.getBatchId());
            }
        }
    }

    private boolean process(
            GisIngestionJob job, Runnable guard, Runnable heartbeat, Consumer<ProgressStage> report) {
        if ("ASSEMBLED".equals(job.getStage()) && job.getFileGroupId() != null) {
            return extractGroup(job.getFileGroupId(), job.getInputRevision(), guard, heartbeat, report);
        }
        List<Long> ids = register(job, guard, heartbeat, report);
        if (ids.isEmpty()) {
            return false;
        }
        report.accept(ProgressStage.indeterminate("ASSEMBLING", "正在核对文件组成员"));
        assembly.assembleFileGroup(job.getBatchId(), Set.copyOf(ids), guard, heartbeat);
        Set<Long> groupIds = new LinkedHashSet<>();
        for (Long id : ids) {
            GisFileMeta file = files.selectById(id);
            if (file != null && file.getFileGroupId() != null) {
                groupIds.add(file.getFileGroupId());
            }
        }
        if (groupIds.isEmpty()) {
            throw new IllegalStateException("文件组缺少有效入口或来源已经不可用");
        }
        boolean completed = false;
        RuntimeException failure = null;
        for (Long id : groupIds) {
            try {
                GisFileGroup group = groups.selectById(id);
                if (group == null) {
                    throw new IllegalStateException("待接入文件组已删除");
                }
                if (groupIds.size() == 1) {
                    job.setFileGroupId(id);
                    job.setInputRevision(group.getInputRevision());
                    checkpoint(job, "ASSEMBLED");
                }
                completed |= extractGroup(id, group.getInputRevision(), guard, heartbeat, report);
            } catch (GroupBusy ex) {
                throw ex;
            } catch (RuntimeException ex) {
                guard.run();
                if (failure == null) {
                    failure = ex;
                } else {
                    failure.addSuppressed(ex);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
        return completed;
    }

    private List<Long> register(
            GisIngestionJob job, Runnable guard, Runnable heartbeat, Consumer<ProgressStage> report) {
        if (job.getRegisteredFiles() != null) {
            return json.readValue(job.getRegisteredFiles(), new TypeReference<List<Long>>() {});
        }
        GisIngestionBatch batch = batches.requireBatch(job.getBatchId());
        List<Member> members = json.readValue(job.getMemberManifest(), new TypeReference<List<Member>>() {});
        report.accept(ProgressStage.indeterminate("REGISTERING", "正在核验和登记文件"));
        List<Long> ids;
        if ("GIS_UPLOAD".equals(batch.getType())) {
            try {
                ids = uploads.registerGroup(
                        batch.getId(), members.stream().map(Member::fileIndex).toList(), guard, heartbeat, report);
            } catch (ResponseStatusException ex) {
                if (ex.getStatusCode() == HttpStatus.CONFLICT) {
                    throw new GroupBusy();
                }
                throw ex;
            }
        } else {
            ids = workspace.registerGroup(batch, members, guard);
        }
        job.setRegisteredFiles(json.writeValueAsString(ids));
        checkpoint(job, "REGISTERED");
        return ids;
    }

    private boolean extractGroup(
            Long groupId, Long revision, Runnable guard, Runnable heartbeat, Consumer<ProgressStage> report) {
        GisFileGroup group = requireRevision(groupId, revision);
        if ("DUPLICATE".equals(group.getAssemblyStatus())) {
            return false;
        }
        if (!"COMPLETE".equals(group.getAssemblyStatus()) || group.getEntryFileId() == null) {
            throw new IllegalStateException(Objects.toString(group.getErrorMessage(), "文件组尚未完整"));
        }
        if ("COMPLETED".equals(group.getParseStatus())) {
            return true;
        }
        guard.run();
        extract(group.getEntryFileId(), guard, heartbeat, report);
        GisFileGroup result = requireRevision(groupId, revision);
        if ("RUNNING".equals(result.getParseStatus())) {
            throw new GroupBusy();
        }
        if (!"COMPLETED".equals(result.getParseStatus())) {
            throw new IllegalStateException(Objects.toString(result.getErrorMessage(), "文件组未完成处理"));
        }
        return true;
    }

    private GisFileGroup requireRevision(Long groupId, Long revision) {
        GisFileGroup group = groups.selectById(groupId);
        if (group == null || !Objects.equals(group.getInputRevision(), revision)) {
            throw new IllegalStateException("文件组输入修订已变化");
        }
        return group;
    }

    private void checkpoint(GisIngestionJob job, String stage) {
        job.setStage(stage);
        if (jobs.checkpoint(job) != 1) {
            throw new IllegalStateException("接入任务租约已失效");
        }
    }

    private void guard(GisIngestionJob job) {
        if (jobs.lockClaim(job.getId(), job.getClaimVersion()) == null) {
            throw new IllegalStateException("接入任务租约已失效");
        }
    }

    private void extract(Long fileId, Runnable jobGuard, Runnable jobHeartbeat, Consumer<ProgressStage> progress) {
        GisFileMeta claim =
                transactions.execute(status -> {
                    if (files.selectActiveByIdForUpdate(fileId) == null) {
                        return null;
                    }
                    jobGuard.run();
                    return spatialMapper.claim(fileId, LocalDateTime.now().plusMinutes(15));
                });
        if (claim == null) {
            return;
        }
        GisFileGroup group = fileGroups.startExtraction(claim);
        if (group == null) {
            return;
        }
        List<GisFileMeta> members = fileGroups.members(group.getId());
        Runnable heartbeat = metadataHeartbeat(claim, jobHeartbeat);
        Runnable claimGuard =
                () -> {
                    // 与删除和任务提交保持同一锁顺序，避免建层外键回锁数据集时形成环路。
                    if (dataSets.selectActiveByIdForUpdate(claim.getDataSetId()) == null
                            || !fileGroups.lockCurrent(group)
                            || spatialMapper.lockClaim(fileId, claim.getMetadataVersion())
                                    == null) {
                        throw new MetadataException("LEASE_LOST", "文件组输入版本或解析租约已失效");
                    }
                    jobGuard.run();
                };
        RasterMetadataOutput output = new RasterMetadataOutput(group, json);
        VectorLayerService.VectorExtraction vectorResult = null;
        boolean vector = false;
        String errorCode = null;
        String errorMessage = null;
        try {
            GisDataSet dataSet = dataSets.selectById(claim.getDataSetId());
            if (dataSet == null) {
                throw new MetadataException("MISSING_DATASET", "文件所属数据集不存在");
            }
            vector = GisDataSetCategory.VECTOR.categoryId().equals(dataSet.getCategoryId());
            if (vector != ingestionFormat(group).isVector()) {
                throw new MetadataException("UNSUPPORTED_FORMAT", "文件组格式不适用于数据集分类");
            }
            if (vector) {
                vectorResult =
                        vectorIngestion.importFeatures(
                                claim, group, members, claimGuard, heartbeat, progress);
            } else {
                rasterIngestion.extractSpatialMetadata(
                        group,
                        members,
                        GisDataSetCategory.TERRAIN.categoryId().equals(dataSet.getCategoryId()),
                        heartbeat,
                        progress,
                        output);
            }
            if (output.records().isEmpty() && vectorResult == null) {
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
        List<GisRasterSpatialMetadata> extracted = errorCode == null ? output.records() : List.of();
        VectorLayerService.VectorExtraction extractedVector =
                errorCode == null ? vectorResult : null;
        boolean vectorGroup = vector;
        String code = errorCode;
        String message = errorMessage;
        if (extractedVector != null) {
            progress.accept(ProgressStage.indeterminate("PUBLISHING_WORKING_LAYERS", "发布工作图层"));
        }
        transactions.executeWithoutResult(
                status -> {
                    if (dataSets.selectActiveByIdForUpdate(claim.getDataSetId()) == null
                            || !fileGroups.lockCurrent(group)) {
                        return;
                    }
                    GisFileMeta locked =
                            spatialMapper.lockClaim(fileId, claim.getMetadataVersion());
                    if (locked == null) {
                        return;
                    }
                    jobGuard.run();
                    if (vectorGroup && code != null) {
                        vectorIngestion.discardIncompleteLayers(fileId);
                    }
                    if (!vectorGroup) {
                        spatialMapper.deleteByFileId(fileId);
                        for (GisRasterSpatialMetadata item : extracted) {
                            spatialMapper.insert(item);
                        }
                    }
                    if (extractedVector != null) {
                        vectorIngestion.publishWorkingLayers(claim, group, extractedVector);
                    }
                    String result = code == null ? "COMPLETED" : "FAILED";
                    files.update(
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

    private Runnable jobHeartbeat(GisIngestionJob job) {
        return new Runnable() {
            private long renewedAt = System.nanoTime();

            @Override
            public synchronized void run() {
                long now = System.nanoTime();
                if (now - renewedAt < TimeUnit.SECONDS.toNanos(20)) {
                    return;
                }
                if (jobs.renew(job.getId(), job.getClaimVersion()) != 1) {
                    throw new IllegalStateException("接入任务租约已失效");
                }
                renewedAt = now;
            }
        };
    }

    private Runnable metadataHeartbeat(GisFileMeta claim, Runnable jobHeartbeat) {
        return new Runnable() {
            private long renewedAt = System.nanoTime();

            @Override
            public synchronized void run() {
                jobHeartbeat.run();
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

    private static final class GroupBusy extends RuntimeException {}
}
