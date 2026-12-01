package org.ocean.admin.gis.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.config.FileUploadConfig;
import org.ocean.admin.gis.config.TaskExecutionConfig.IngestionCapacity;
import org.ocean.admin.gis.dto.GisStoredFile;
import org.ocean.admin.gis.dto.GisUploadChunkCommand;
import org.ocean.admin.gis.dto.GisUploadChunkCommand.BatchFile;
import org.ocean.admin.gis.dto.GisUploadChunkCommand.BatchRequest;
import org.ocean.admin.gis.dto.TaskStatus;
import org.ocean.admin.gis.entity.GisDataSet;
import org.ocean.admin.gis.entity.GisDataSetCategory;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.mapper.GisDataSetMapper;
import org.ocean.admin.gis.mapper.GisFileMetaMapper;
import org.ocean.admin.gis.progress.ProgressSnapshot;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.ocean.admin.gis.progress.ProgressUpdate;
import org.ocean.admin.gis.progress.RealtimeProgressService;
import org.ocean.admin.gis.util.FileUploadUtil;
import org.ocean.admin.gis.util.FileUploadUtil.UploadLease;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/** 接受上传清单和分片，文件组任务领取后再进行校验与登记。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class FileUploadService {
    private static final String TYPE = "GIS_UPLOAD";
    private final GisDataSetMapper dataSets;
    private final GisFileMetaMapper files;
    private final FileUploadUtil storage;
    private final FileUploadConfig config;
    private final RealtimeProgressService progress;
    private final IngestionBatchService batches;
    private final VectorDataSetStyleService styles;
    private final DataSetService dataSetService;
    private final TransactionTemplate transactions;
    private final FileFormatService formats;
    private final IngestionCapacity capacity;
    private final ObjectMapper json;

    public record BatchState(BatchRequest manifest, long totalBytes, boolean sealed) {}

    public Map<String, Object> initializeUploadBatch(BatchRequest request, Long operator) {
        if (request == null
                || request.dataSetId() == null
                || request.dataSetId() <= 0
                || request.files() == null
                || request.files().isEmpty()
                || request.files().size() > 100
                || request.files().stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException("上传文件清单无效");
        }
        String id = progressId(request.requestId(), operator);
        GisDataSet target = requireDataSet(request.dataSetId());
        String placement = null;
        if (GisDataSetCategory.VECTOR.categoryId().equals(target.getCategoryId())) {
            placement = Objects.requireNonNullElse(request.vectorPlacement(), "AUTO");
            styles.validatePlacement(target.getId(), placement);
        }

        List<BatchFile> planned =
                request.files().stream()
                        .sorted(Comparator.comparingInt(BatchFile::fileIndex))
                        .toList();
        long totalBytes = 0;
        for (int index = 0; index < planned.size(); index++) {
            BatchFile file = planned.get(index);
            if (file.fileIndex() != index
                    || file.fileSize() < 1
                    || file.fileSize() > config.getMaxFileSize().toBytes()
                    || file.fileSize() > config.getMaxBatchSize().toBytes() - totalBytes) {
                throw new IllegalArgumentException("上传文件序号、文件大小或总量超限");
            }
            validateName(file.fileName());
            validateType(target, file.fileName());
            totalBytes += file.fileSize();
        }

        BatchRequest manifest =
                new BatchRequest(request.requestId(), request.dataSetId(), placement, planned);
        String title = "客户端接入：" + target.getDataSetName();
        try (UploadLease guard = storage.lockUpload(id)) {
            BatchState current = readBatch(id);
            if (current == null) {
                if (files.selectCount(
                                new LambdaQueryWrapper<GisFileMeta>()
                                        .eq(GisFileMeta::getIngestProgressId, id))
                        != 0 || batches.isFinished(id)) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "上传标识已使用，请重新初始化批次");
                }
                guard.assertOwnership();
                writeBatch(id, new BatchState(manifest, totalBytes, false));
            } else if (!current.manifest().equals(manifest)) {
                throw new IllegalArgumentException("同一上传标识的文件清单不能变更");
            }
            batches.openUpload(id, target, operator, title);
        }
        int fileCount = planned.size();
        long plannedBytes = totalBytes;
        observe(id, () -> progress.startIngestion(id, TYPE, title, target.getId(), fileCount, plannedBytes));
        return response(id, manifest, TaskStatus.RUNNING);
    }

    public Map<String, Object> receiveChunk(
            GisUploadChunkCommand command, InputStream input, Long operator) {
        String id = progressId(command.requestId(), operator);
        if (command.chunkSize() > config.getMaxChunkSize().toBytes()) {
            throw new IllegalArgumentException("分块大小超过配置上限");
        }
        BatchState state;
        long nextOffset;
        boolean duplicate;
        IngestionCapacity.Permit permit = null;
        // 从排队起保护该文件，封存流程才能区分正在上传和已经中断的成员。
        try (UploadLease guard = storage.lockUpload(fileLock(id, command.fileIndex()))) {
            permit = capacity.acquireUpload();
            guard.assertOwnership();
            state = requireBatch(id);
            validateChunk(state, command);
            requireDataSet(command.dataSetId());
            long confirmed = storage.uploadConfirmedOffset(id, command.fileIndex());
            long requestedEnd = command.offset() + command.chunkSize();
            if (state.sealed() || confirmed == command.fileSize()) {
                if (requestedEnd > confirmed) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "该批次的文件接收已封存");
                }
                storage.verifyReceivedChunk(
                        command.dataSetId(),
                        id,
                        command.fileIndex(),
                        command.fileName(),
                        command.offset(),
                        command.chunkSize(),
                        input);
                nextOffset = confirmed;
                duplicate = true;
            } else {
                storage.ensureFreeSpace(
                        Math.addExact(
                                Math.max(0L, requestedEnd - confirmed),
                                config.getMinFreeSpace().toBytes()));
                String key = fileKey(command.fileIndex());
                Consumer<ProgressStage> report =
                        ProgressStage.throttled(
                                stage -> progress.reportIngestionFile(id, key, command.fileName(), stage));
                try {
                    var write =
                            storage.appendChunk(
                                    id,
                                    command.fileIndex(),
                                    command.offset(),
                                    command.fileSize(),
                                    command.chunkSize(),
                                    input,
                                    confirmed,
                                    report,
                                    guard);
                    nextOffset = write.nextOffset();
                    duplicate = write.duplicate();
                    observe(id, () -> publishConfirmed(id, state));
                } finally {
                    observe(id, () -> progress.reportIngestionFile(id, key, command.fileName(), null));
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "等待上传额度时被中断", ex);
        } finally {
            // 文件租约释放后再唤醒接入任务，工作线程即可领取刚收齐的文件。
            if (permit != null) {
                permit.close();
            }
        }
        if (!state.sealed() && !duplicate && nextOffset == command.fileSize()
                && state.manifest().files().size() > 1) {
            try {
                batches.enqueueReceivedUploadGroups(id, state.manifest(), confirmedOffsets(id, state.manifest()));
            } catch (RuntimeException ex) {
                log.warn("文件组暂未提前排队，上传封存时重新提交: batchId={}", id, ex);
            }
        }
        Map<String, Object> result = response(id, state.manifest(), TaskStatus.RUNNING);
        result.put("fileIndex", command.fileIndex());
        result.put("nextOffset", nextOffset);
        result.put("duplicate", duplicate);
        result.put("fileReceived", nextOffset == command.fileSize());
        return result;
    }

    public Map<String, Object> sealUploadBatch(String requestId, Long operator) {
        String id = progressId(requestId, operator);
        try (UploadLease guard = storage.lockUpload(id)) {
            return response(id, sealUploadInput(id, guard), TaskStatus.RUNNING);
        }
    }

    private BatchRequest sealUploadInput(String id, UploadLease guard) {
        BatchState state = requireBatch(id);
        BatchRequest manifest = state.manifest();
        List<UploadLease> fileLeases = new ArrayList<>();
        Map<Integer, Long> offsets;
        try {
            if (!state.sealed()) {
                for (BatchFile file : manifest.files()) {
                    if (storage.uploadConfirmedOffset(id, file.fileIndex()) < file.fileSize()) {
                        fileLeases.add(storage.lockUpload(fileLock(id, file.fileIndex())));
                    }
                }
                fileLeases.forEach(UploadLease::assertOwnership);
                guard.assertOwnership();
                // 先封存接收偏移。即使任务提交失败，重试仍会提交同一份清单。
                writeBatch(id, new BatchState(manifest, state.totalBytes(), true));
            }
            offsets = confirmedOffsets(id, manifest);
        } finally {
            fileLeases.forEach(UploadLease::close);
        }
        // 完成封存后先交还文件租约，工作线程可在任务入队后直接读取暂存。
        guard.assertOwnership();
        // 封存与末片可能落在同一次进度发布中，直接采用封存时已核对的偏移。
        observe(id, () -> progress.updateIngestion(id, ProgressUpdate.metric(
                "CONFIRMED_BYTES", "确认落盘字节", offsets.values().stream().mapToLong(Long::longValue).sum(),
                state.totalBytes(), ProgressUnit.BYTE)));
        batches.sealUpload(id, manifest, offsets);
        return manifest;
    }

    private Map<Integer, Long> confirmedOffsets(String id, BatchRequest manifest) {
        Map<Integer, Long> offsets = new LinkedHashMap<>();
        for (BatchFile file : manifest.files()) {
            offsets.put(file.fileIndex(), storage.uploadConfirmedOffset(id, file.fileIndex()));
        }
        return offsets;
    }

    /** 由文件组工作线程依次领取成员，整组输入齐备后再核验并登记。 */
    public List<Long> registerGroup(
            String batchId,
            List<Integer> fileIndexes,
            Runnable claimGuard,
            Runnable heartbeat,
            Consumer<ProgressStage> report) {
        BatchState state = requireBatch(batchId);
        BatchRequest manifest = state.manifest();
        requireDataSet(manifest.dataSetId());
        List<BatchFile> members = fileIndexes.stream().map(manifest.files()::get).toList();
        for (BatchFile file : members) {
            if (storage.uploadConfirmedOffset(batchId, file.fileIndex()) != file.fileSize()) {
                throw new IllegalStateException("文件尚未完整接收：" + file.fileName());
            }
        }

        long total = members.stream().mapToLong(BatchFile::fileSize).sum();
        long verified = 0;
        Map<BatchFile, GisStoredFile> stored = new LinkedHashMap<>();
        for (BatchFile file : members) {
            claimGuard.run();
            String memberKey = fileKey(file.fileIndex());
            try (UploadLease guard = storage.lockUpload(fileLock(batchId, file.fileIndex()))) {
                if (findRegistered(batchId, manifest, file) == null) {
                    long verifiedBeforeMember = verified;
                    Consumer<ProgressStage> memberProgress = ProgressStage.throttled(stage -> {
                        progress.observeVerifiedUpload(batchId, memberKey, stage.completed());
                        report.accept(ProgressStage.determinate(
                                "VERIFYING", "校验文件组完整性", verifiedBeforeMember + stage.completed(),
                                total, ProgressUnit.BYTE));
                    });
                    GisStoredFile input =
                            storage.recoverCompletedUpload(
                                    manifest.dataSetId(),
                                    batchId,
                                    file.fileIndex(),
                                    file.fileName(),
                                    file.fileSize(),
                                    memberProgress,
                                    heartbeat,
                                    () -> {
                                        claimGuard.run();
                                        guard.assertOwnership();
                                    });
                    if (input == null) {
                        throw new IllegalStateException("上传文件不完整或暂存文件丢失：" + file.fileName());
                    }
                    stored.put(file, input);
                }
                verified += file.fileSize();
                // 重试时，已有登记记录的成员也已完整校验。
                observe(batchId, () -> progress.observeVerifiedUpload(batchId, memberKey, file.fileSize()));
            }
        }
        observe(batchId, () -> report.accept(ProgressStage.indeterminate("REGISTERING", "登记文件组成员")));
        return transactions.execute(
                status -> {
                    claimGuard.run();
                    GisDataSet target = dataSets.selectActiveByIdForUpdate(manifest.dataSetId());
                    if (target == null) {
                        throw new IllegalArgumentException("数据集已删除");
                    }
                    List<Long> ids = new ArrayList<>(members.size());
                    for (BatchFile file : members) {
                        GisFileMeta meta = findRegistered(batchId, manifest, file);
                        if (meta == null) {
                            validateType(target, file.fileName());
                            GisStoredFile input = stored.get(file);
                            if (input == null) {
                                throw new IllegalStateException("上传文件的已有登记已变更：" + file.fileName());
                            }
                            meta = registerMember(batchId, owner(batchId), target, manifest, file, input);
                        }
                        ids.add(meta.getId());
                    }
                    return List.copyOf(ids);
                });
    }

    private GisFileMeta registerMember(
            String id, Long operator, GisDataSet target, BatchRequest manifest, BatchFile file, GisStoredFile stored) {
        GisFileMeta meta = new GisFileMeta();
        meta.setId(IdWorker.getId());
        meta.setDataSetId(target.getId());
        meta.setIngestProgressId(id);
        meta.setIngestFileIndex(file.fileIndex());
        meta.setOriginalName(file.fileName());
        meta.setStorageName(stored.getStorageName());
        meta.setStorageKey(stored.getStorageKey());
        meta.setStorageType(stored.getStorageType());
        meta.setSizeBytes(stored.getSizeBytes());
        meta.setSha256(stored.getSha256());
        meta.setExtension(FileUploadUtil.extensionOf(file.fileName()));
        meta.setCreatedBy(operator);
        meta.setFileStatus("READY");
        meta.setCleanupStatus("NOT_REQUIRED");
        meta.setMetadataStatus("WAITING");
        meta.setMetadataVersion(0L);
        meta.setMetadataLeaseExpiresAt(LocalDateTime.now().plus(config.getIdleTimeout()));
        meta.setDeleted(0);
        meta.setCreateTime(LocalDateTime.now());
        meta.setUpdateTime(meta.getCreateTime());
        if (GisDataSetCategory.VECTOR.categoryId().equals(target.getCategoryId())) {
            meta.setVectorDatasetStyleId(
                    styles.preparePlacement(target.getId(), manifest.vectorPlacement()).getId());
            meta.setVectorPlacement(manifest.vectorPlacement());
        }
        if (files.insert(meta) != 1) {
            throw new IllegalStateException("文件登记失败");
        }
        dataSetService.updateFileStatistics(null, meta);
        return meta;
    }

    private GisFileMeta findRegistered(String id, BatchRequest manifest, BatchFile file) {
        String storageKey =
                storage.uploadStorageKey(
                        manifest.dataSetId(), id, file.fileIndex(), file.fileName());
        return files.selectOne(
                new LambdaQueryWrapper<GisFileMeta>()
                        .eq(GisFileMeta::getStorageType, "LOCAL")
                        .eq(GisFileMeta::getStorageKey, storageKey));
    }

    private void publishConfirmed(String id, BatchState state) {
        progress.observeUploadBytes(
                id,
                state.totalBytes(),
                () ->
                        state.manifest().files().stream()
                                .mapToLong(
                                        file -> storage.uploadConfirmedOffset(id, file.fileIndex()))
                                .sum());
    }

    private void observe(String id, Runnable observer) {
        try {
            observer.run();
        } catch (RuntimeException ex) {
            log.debug("上传进度回报失败: progressId={}", id, ex);
        }
    }

    public int cleanupExpiredBatches() {
        int cleaned = 0;
        for (String id : storage.expiredUploadBatches(config.getIdleTimeout())) {
            try (UploadLease guard = storage.lockUpload(id)) {
                if (!storage.isUploadExpired(id, config.getIdleTimeout())) {
                    continue;
                }
                BatchState state = readBatch(id);
                if (state != null) {
                    BatchRequest manifest = state.manifest();
                    if (dataSets.selectById(manifest.dataSetId()) != null && !batches.isFinished(id)) {
                        sealUploadInput(id, guard);
                        continue;
                    }
                    guard.assertOwnership();
                    for (BatchFile file : manifest.files()) {
                        if (findRegistered(id, manifest, file) == null) {
                            storage.deleteUploadWithoutRecord(
                                    manifest.dataSetId(), id, file.fileIndex(), file.fileName());
                        }
                    }
                }
                guard.assertOwnership();
                storage.deleteBatchDirectory(id);
                cleaned++;
            } catch (ResponseStatusException ex) {
                if (ex.getStatusCode() != HttpStatus.CONFLICT) {
                    throw ex;
                }
            } catch (RuntimeException ex) {
                log.warn("清理上传批次暂存失败，稍后重试: progressId={}", id, ex);
            }
        }
        return cleaned;
    }

    private Long owner(String id) {
        long operator =
                Long.parseLong(
                        id.substring("upload_".length(), id.indexOf('_', "upload_".length())));
        return operator == 0 ? null : operator;
    }

    private Map<String, Object> response(String id, BatchRequest manifest, TaskStatus status) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("requestId", manifest.requestId());
        result.put("batchId", id);
        result.put("progress", ProgressSnapshot.reference(id, TYPE, status));
        result.put("dataSetId", manifest.dataSetId());
        result.put("parallelism", capacity.uploadParallelism());
        result.put("fileCount", manifest.files().size());
        return result;
    }

    private BatchState readBatch(String id) {
        String state = storage.readUploadBatch(id);
        return state == null ? null : json.readValue(state, BatchState.class);
    }

    private BatchState requireBatch(String id) {
        BatchState state = readBatch(id);
        if (state == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "上传文件清单不存在");
        }
        return state;
    }

    private void writeBatch(String id, BatchState state) {
        storage.writeUploadBatch(id, json.writeValueAsString(state));
    }

    private String progressId(String requestId, Long operator) {
        if (requestId == null || !requestId.matches("[A-Za-z0-9_-]{8,64}")) {
            throw new IllegalArgumentException("上传标识无效");
        }
        return "upload_" + (operator == null ? "0" : operator) + "_" + requestId;
    }

    private String fileLock(String id, int fileIndex) {
        return id + ":file:" + fileIndex;
    }

    private String fileKey(int fileIndex) {
        return "upload:" + fileIndex;
    }

    private GisDataSet requireDataSet(Long id) {
        GisDataSet target = dataSets.selectById(id);
        if (target == null) {
            throw new IllegalArgumentException("数据集不存在或已删除");
        }
        return target;
    }

    private void validateChunk(BatchState state, GisUploadChunkCommand chunk) {
        BatchRequest manifest = state.manifest();
        if (!manifest.dataSetId().equals(chunk.dataSetId())
                || manifest.files().size() != chunk.fileCount()
                || state.totalBytes() != chunk.totalSize()) {
            throw new IllegalArgumentException("分片与上传批次清单不一致");
        }
        if (manifest.vectorPlacement() != null
                && !manifest.vectorPlacement().equals(Objects.requireNonNullElse(chunk.vectorPlacement(), "AUTO"))) {
            throw new IllegalArgumentException("分片中的矢量归组方式与批次清单不一致");
        }
        BatchFile file = manifest.files().get(chunk.fileIndex());
        if (!file.fileName().equals(chunk.fileName()) || file.fileSize() != chunk.fileSize()) {
            throw new IllegalArgumentException("分片与清单中的文件名称或大小不一致");
        }
    }

    private void validateName(String name) {
        if (name == null
                || name.length() > 255
                || name.contains("/")
                || name.contains("\\")
                || name.contains("\0")
                || name.isBlank()) {
            throw new IllegalArgumentException("文件名无效");
        }
    }

    private void validateType(GisDataSet target, String name) {
        String reason = formats.checkAcceptance(target.getCategoryId(), name);
        if (reason != null) {
            throw new IllegalArgumentException(reason);
        }
    }
}
