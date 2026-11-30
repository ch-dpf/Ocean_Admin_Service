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
import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.mapper.GisDataSetMapper;
import org.ocean.admin.gis.mapper.GisFileMetaMapper;
import org.ocean.admin.gis.mapper.GisFileSpatialMetadataMapper;
import org.ocean.admin.gis.progress.ProgressSnapshot;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressSummary;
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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** 用持久化批次清单约束文件接收和收口，进度服务只观察已发生的业务结果。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class FileUploadService {
    private static final String TYPE = "GIS_UPLOAD";
    private final GisDictionaryService dictionaries;
    private final GisDataSetMapper dataSets;
    private final GisFileMetaMapper files;
    private final GisFileSpatialMetadataMapper spatial;
    private final FileUploadUtil storage;
    private final FileUploadConfig config;
    private final RealtimeProgressService progress;
    private final FileSpatialMetadataService metadata;
    private final VectorDataSetStyleService styles;
    private final DataSetService dataSetService;
    private final TransactionTemplate transactions;
    private final FileFormatService formats;
    private final IngestionCapacity capacity;
    private final ObjectMapper json;

    public record BatchState(BatchRequest manifest, long totalBytes, BatchResult result) {}

    public record BatchResult(
            long confirmedBytes, long failedBytes, int failedFiles, boolean released) {
        TaskStatus status(int fileCount) {
            if (failedFiles == 0) {
                return TaskStatus.COMPLETED;
            }
            return failedFiles == fileCount ? TaskStatus.FAILED : TaskStatus.PARTIAL_FAILED;
        }
    }

    public Map<String, Object> initialize(BatchRequest request, Long operator) {
        if (request == null
                || request.dataSetId() == null
                || request.dataSetId() <= 0
                || request.files() == null
                || request.files().isEmpty()
                || request.files().size() > 100
                || request.files().stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("上传文件清单无效");
        }
        String id = progressId(request.requestId(), operator);
        GisDataSet target = requireDataSet(request.dataSetId());
        String placement = request.vectorPlacement() == null ? "AUTO" : request.vectorPlacement();
        dictionaries.requireItem("vectorPlacement", placement);
        if (Long.valueOf(2).equals(target.getCategoryId())) {
            styles.validatePlacement(target.getId(), placement);
        } else if (placement.startsWith("X_")) {
            throw new IllegalArgumentException("仅矢量数据集支持选择内置图层业务分类1");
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
        BatchState current;
        try (UploadLease guard = storage.lockUpload(id)) {
            current = readBatch(id);
            if (current == null) {
                if (files.selectCount(
                                new LambdaQueryWrapper<GisFileMeta>()
                                        .eq(GisFileMeta::getIngestProgressId, id))
                        != 0) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "上传标识已使用，请重新初始化批次");
                }
                guard.assertOwnership();
                writeBatch(id, new BatchState(manifest, totalBytes, null));
            } else if (!current.manifest().equals(manifest)) {
                throw new IllegalArgumentException("同一上传标识的文件清单不能变更");
            }
        }
        progress.startIngestion(
                id,
                TYPE,
                "客户端接入：" + target.getDataSetName(),
                target.getId(),
                planned.size(),
                totalBytes);
        if (current != null && current.result() != null && current.result().released()) {
            publishSealed(id, current, current.result());
            return response(id, manifest, current.result().status(planned.size()));
        }
        return response(id, manifest, TaskStatus.RUNNING);
    }

    public Map<String, Object> uploadChunk(
            GisUploadChunkCommand command, InputStream input, Long operator) {
        String id = progressId(command.requestId(), operator);
        if (command.chunkSize() > config.getMaxChunkSize().toBytes()) {
            throw new IllegalArgumentException("分块大小超过配置上限");
        }
        BatchState state;
        long nextOffset;
        boolean duplicate;
        GisFileMeta registered;
        try (var permit = capacity.tryAcquireUpload()) {
            if (permit == null) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "上传繁忙，请稍后重试");
            }
            try (UploadLease guard = storage.lockUpload(fileLock(id, command.fileIndex()))) {
                state = requireBatch(id);
                validateChunk(state, command);
                requireDataSet(command.dataSetId());
                String key = fileKey(command.fileIndex());
                try {
                    registered =
                            findRegistered(
                                    id,
                                    state.manifest(),
                                    state.manifest().files().get(command.fileIndex()));
                    if (registered != null) {
                        verifyChunk(id, command, input);
                        duplicate = true;
                        nextOffset = command.fileSize();
                    } else {
                        if (state.result() != null) {
                            throw new ResponseStatusException(HttpStatus.CONFLICT, "该批次的文件接收已结束");
                        }
                        spatial.renewIngestionWaiting(
                                id, LocalDateTime.now().plus(config.getIdleTimeout()));
                        Consumer<ProgressStage> report =
                                ProgressStage.throttled(
                                        stage -> {
                                            progress.reportIngestionFile(
                                                    id, key, command.fileName(), stage);
                                            if ("VERIFYING".equals(stage.code())
                                                    && Long.valueOf(0).equals(stage.completed())) {
                                                publishConfirmed(id, state);
                                            }
                                        });
                        GisStoredFile stored =
                                storage.findCompletedFile(
                                        command.dataSetId(),
                                        id,
                                        command.fileIndex(),
                                        command.fileName(),
                                        command.fileSize(),
                                        report);
                        if (stored != null) {
                            verifyChunk(id, command, input);
                            nextOffset = command.fileSize();
                            duplicate = true;
                        } else {
                            long confirmed = storage.uploadConfirmedOffset(id, command.fileIndex());
                            storage.ensureFreeSpace(
                                    Math.addExact(
                                            Math.max(
                                                    0,
                                                    command.offset()
                                                            + command.chunkSize()
                                                            - confirmed),
                                            config.getMinFreeSpace().toBytes()));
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
                            if (write.fileCompleted()) {
                                guard.assertOwnership();
                                stored =
                                        storage.completeStagedFile(
                                                command.dataSetId(),
                                                id,
                                                command.fileIndex(),
                                                command.fileName(),
                                                command.fileSize(),
                                                write.sha256(),
                                                report);
                            }
                        }
                        if (stored != null) {
                            guard.assertOwnership();
                            registered =
                                    register(
                                            id,
                                            operator,
                                            state.manifest(),
                                            state.manifest().files().get(command.fileIndex()),
                                            stored,
                                            guard);
                            releaseClosedGroup(id, state.manifest(), registered);
                        }
                    }
                    publishConfirmed(id, state);
                } finally {
                    progress.reportIngestionFile(id, key, command.fileName(), null);
                }
            }
        }
        TaskStatus status =
                state.result() != null && state.result().released()
                        ? state.result().status(state.manifest().files().size())
                        : TaskStatus.RUNNING;
        Map<String, Object> result = response(id, state.manifest(), status);
        result.put("fileIndex", command.fileIndex());
        result.put("nextOffset", nextOffset);
        result.put("duplicate", duplicate);
        result.put("fileCompleted", registered != null);
        return result;
    }

    public Map<String, Object> finish(String requestId, Long operator) {
        String id = progressId(requestId, operator);
        try (UploadLease guard = storage.lockUpload(id)) {
            BatchState state = requireBatch(id);
            BatchResult completed = closeBatch(id, operator, state, guard);
            int fileCount = state.manifest().files().size();
            TaskStatus status = completed.status(fileCount);
            Map<String, Object> response = response(id, state.manifest(), status);
            response.put("currentStage", status.name());
            response.put("completedCount", fileCount - completed.failedFiles());
            response.put("failedCount", completed.failedFiles());
            response.put("status", status);
            return response;
        }
    }

    private BatchResult closeBatch(
            String id, Long operator, BatchState state, UploadLease batchLease) {
        BatchResult result = state.result();
        if (result != null && result.released()) {
            publishSealed(id, state, result);
            return result;
        }
        List<UploadLease> fileLeases = new ArrayList<>();
        try {
            for (BatchFile file : state.manifest().files()) {
                fileLeases.add(storage.lockUpload(fileLock(id, file.fileIndex())));
            }
            boolean dataSetAvailable = dataSets.selectById(state.manifest().dataSetId()) != null;
            if (result == null) {
                result = accountForFiles(id, operator, state, fileLeases, dataSetAvailable);
                batchLease.assertOwnership();
                writeBatch(id, new BatchState(state.manifest(), state.totalBytes(), result));
            }
            if (dataSetAvailable) {
                metadata.releaseIngestion(id);
            }
            batchLease.assertOwnership();
            result =
                    new BatchResult(
                            result.confirmedBytes(),
                            result.failedBytes(),
                            result.failedFiles(),
                            true);
            writeBatch(id, new BatchState(state.manifest(), state.totalBytes(), result));
            publishSealed(id, state, result);
            for (BatchFile file : state.manifest().files()) {
                storage.deleteUploadPartial(id, file.fileIndex());
            }
            return result;
        } finally {
            fileLeases.forEach(UploadLease::close);
        }
    }

    private BatchResult accountForFiles(
            String id,
            Long operator,
            BatchState state,
            List<UploadLease> fileLeases,
            boolean dataSetAvailable) {
        BatchRequest manifest = state.manifest();
        Set<Integer> registered = new HashSet<>();
        files.selectList(
                        new LambdaQueryWrapper<GisFileMeta>()
                                .eq(GisFileMeta::getIngestProgressId, id))
                .forEach(file -> registered.add(file.getIngestFileIndex()));
        long failedBytes = 0;
        int failed = 0;
        long confirmed = 0;
        Map<String, Long> verified = new LinkedHashMap<>();
        for (BatchFile file : manifest.files()) {
            String key = fileKey(file.fileIndex());
            if (registered.contains(file.fileIndex())) {
                confirmed += file.fileSize();
                verified.put(key, file.fileSize());
                continue;
            }
            long offset = storage.uploadConfirmedOffset(id, file.fileIndex());
            confirmed += offset;
            if (dataSetAvailable && offset == file.fileSize()) {
                UploadLease lease = fileLeases.get(file.fileIndex());
                Consumer<ProgressStage> report =
                        ProgressStage.throttled(
                                stage ->
                                        progress.reportIngestionFile(
                                                id, key, file.fileName(), stage));
                GisStoredFile stored;
                try {
                    stored =
                            storage.recoverCompletedUpload(
                                    manifest.dataSetId(),
                                    id,
                                    file.fileIndex(),
                                    file.fileName(),
                                    file.fileSize(),
                                    report);
                } finally {
                    progress.reportIngestionFile(id, key, file.fileName(), null);
                }
                if (stored != null) {
                    register(id, operator, manifest, file, stored, lease);
                    verified.put(key, file.fileSize());
                    continue;
                }
            }
            if (!dataSetAvailable) {
                storage.deleteUploadWithoutRecord(
                        manifest.dataSetId(), id, file.fileIndex(), file.fileName());
            }
            failed++;
            failedBytes += file.fileSize();
        }
        progress.confirmVerifiedUpload(id, verified);
        return new BatchResult(confirmed, failedBytes, failed, false);
    }

    private GisFileMeta register(
            String id,
            Long operator,
            BatchRequest manifest,
            BatchFile file,
            GisStoredFile stored,
            UploadLease guard) {
        return transactions.execute(
                status -> {
                    GisDataSet target = dataSets.selectActiveByIdForUpdate(manifest.dataSetId());
                    if (target == null) {
                        throw new IllegalArgumentException("数据集已删除");
                    }
                    validateType(target, file.fileName());
                    guard.assertOwnership();
                    GisFileMeta existing = findRegistered(id, manifest, file);
                    if (existing != null) {
                        return existing;
                    }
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
                    meta.setMetadataLeaseExpiresAt(
                            LocalDateTime.now().plus(config.getIdleTimeout()));
                    meta.setDeleted(0);
                    meta.setCreateTime(LocalDateTime.now());
                    meta.setUpdateTime(meta.getCreateTime());
                    if (Long.valueOf(2).equals(target.getCategoryId())) {
                        meta.setVectorDatasetStyleId(
                                styles.preparePlacement(target.getId(), manifest.vectorPlacement())
                                        .getId());
                        meta.setVectorPlacement(manifest.vectorPlacement());
                    }
                    if (files.insert(meta) != 1) {
                        throw new IllegalStateException("文件登记失败");
                    }
                    dataSetService.updateFileStatistics(null, meta);
                    return meta;
                });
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

    private void releaseClosedGroup(String id, BatchRequest manifest, GisFileMeta file) {
        String stem = FileGroupAssemblyService.stem(file.getOriginalName());
        List<BatchFile> related =
                manifest.files().stream()
                        .filter(
                                planned ->
                                        FileGroupAssemblyService.stem(planned.fileName())
                                                .equals(stem))
                        .toList();
        List<BatchFile> entries =
                related.stream()
                        .filter(planned -> GisFileFormat.fromFileName(planned.fileName()) != null)
                        .toList();
        if (entries.size() != 1) {
            return;
        }
        GisFileFormat format = GisFileFormat.fromFileName(entries.getFirst().fileName());
        if (format == GisFileFormat.TAB
                || format == GisFileFormat.MIF
                || !format.acceptsMember(file.getOriginalName())) {
            return;
        }
        // 栅格 TAB 可在文件头引用不同基本名的影像，须在收口时按实际关系归组。
        if (format.isRaster()
                && manifest.files().stream()
                        .anyMatch(item -> "tab".equals(GisFileFormat.extension(item.fileName())))) {
            return;
        }
        List<Integer> indexes =
                related.stream()
                        .filter(item -> format.acceptsMember(item.fileName()))
                        .map(BatchFile::fileIndex)
                        .toList();
        Set<String> extensions = new HashSet<>();
        for (BatchFile item : related) {
            String extension = GisFileFormat.extension(item.fileName());
            if (!format.acceptsMember(item.fileName())) {
                continue;
            }
            if (!extensions.add(extension)) {
                return;
            }
        }
        if (!extensions.containsAll(format.requiredExtensions())) {
            return;
        }
        try {
            List<GisFileMeta> members =
                    indexes.size() == 1
                            ? List.of(file)
                            : files.selectList(
                                    new LambdaQueryWrapper<GisFileMeta>()
                                            .eq(GisFileMeta::getIngestProgressId, id)
                                            .in(GisFileMeta::getIngestFileIndex, indexes));
            if (members.size() == indexes.size()
                    && !FileGroupAssemblyService.hasDuplicateRoles(format, members)) {
                metadata.releaseIngestionFiles(
                        id, members.stream().map(GisFileMeta::getId).toList());
            }
        } catch (RuntimeException ex) {
            log.warn("完整文件组暂未放行，批次收口时重试: progressId={}, fileId={}", id, file.getId(), ex);
        }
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

    private void publishSealed(String id, BatchState state, BatchResult result) {
        int fileCount = state.manifest().files().size();
        progress.sealIngestion(
                id,
                null,
                ProgressUpdate.summaryChanged(
                        new ProgressSummary(
                                fileCount,
                                fileCount - result.failedFiles(),
                                result.failedFiles(),
                                ProgressUnit.FILE)),
                ProgressUpdate.metric(
                        "CONFIRMED_BYTES",
                        "确认落盘字节",
                        result.confirmedBytes(),
                        state.totalBytes(),
                        ProgressUnit.BYTE),
                ProgressUpdate.metric(
                        "INPUT_FAILED_BYTES",
                        "登记失败文件字节",
                        result.failedBytes(),
                        state.totalBytes(),
                        ProgressUnit.BYTE),
                ProgressUpdate.metric(
                        "INPUT_FAILED_FILES",
                        "登记失败文件",
                        result.failedFiles(),
                        (long) fileCount,
                        ProgressUnit.FILE));
    }

    public int cleanupExpiredBatches() {
        int cleaned = 0;
        for (String id : storage.expiredUploadBatches(config.getIdleTimeout())) {
            try (UploadLease guard = storage.lockUpload(id)) {
                if (!storage.isUploadExpired(id, config.getIdleTimeout())) {
                    continue;
                }
                BatchState state = readBatch(id);
                if (state != null && (state.result() == null || !state.result().released())) {
                    closeBatch(id, owner(id), state, guard);
                    continue;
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
                || state.totalBytes() != chunk.totalSize()
                || !manifest.vectorPlacement().equals(chunk.vectorPlacement())) {
            throw new IllegalArgumentException("分片与上传批次清单不一致");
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

    private void verifyChunk(String id, GisUploadChunkCommand chunk, InputStream input) {
        storage.verifyCompletedChunk(
                chunk.dataSetId(),
                id,
                chunk.fileIndex(),
                chunk.fileName(),
                chunk.offset(),
                chunk.chunkSize(),
                input);
    }
}
