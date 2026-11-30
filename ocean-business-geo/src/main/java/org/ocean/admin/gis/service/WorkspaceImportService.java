package org.ocean.admin.gis.service;

import org.ocean.admin.gis.progress.RealtimeProgressService;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.entity.GisDataSet;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.config.TaskExecutionConfig.IngestionCapacity;
import org.ocean.admin.gis.mapper.GisDataSetMapper;
import org.ocean.admin.gis.mapper.GisFileMetaMapper;
import org.ocean.admin.gis.util.FileUploadUtil;
import org.ocean.admin.gis.processing.input.ControlledWorkspaceResolver;
import org.ocean.admin.gis.processing.config.GisProcessingProperties;
import org.ocean.admin.gis.vo.GisFileMetaVO;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.nio.file.Path;
import java.nio.file.Files;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import jakarta.annotation.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.scheduling.annotation.Scheduled;
import org.ocean.admin.gis.progress.ProgressSnapshot;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressSummary;
import org.ocean.admin.gis.progress.ProgressUpdate;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.ocean.admin.gis.dto.TaskStatus;

/** 服务器工作区扫描、登记及解析放行；操作者在提交时显式传入。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WorkspaceImportService {

    private final GisDictionaryService dictionaries;
    private final GisFileMetaMapper gisFileMetaMapper;
    private final GisDataSetMapper gisDataSetMapper;
    private final DataSetService dataSetService;
    private final FileSpatialMetadataService spatialMetadataService;
    private final VectorDataSetStyleService vectorDataSetStyles;
    private final ControlledWorkspaceResolver workspaceResolver;
    private final GisProcessingProperties processingProperties;
    private final TransactionTemplate transactions;
    private final FileFormatService formats;
    private final IngestionCapacity capacity;

    private static final String WORKSPACE_TASK_TYPE = "GIS_WORKSPACE_IMPORT";
    private static final long WORKSPACE_PUSH_INTERVAL_NANOS = TimeUnit.MILLISECONDS.toNanos(500);
    private final Map<String, WorkspaceRun> workspaceRuns = new ConcurrentHashMap<>();
    private final Semaphore workspaceSlots = new Semaphore(100);
    private final RealtimeProgressService progressService;

    @Resource(name = "workspaceImportExecutor")
    private Executor workspaceExecutor;

    @Resource(name = "workspaceFileExecutor")
    private Executor workspaceFileExecutor;

    /** 查询配置的工作区根路径，供接入界面说明相对路径的起点。 */
    public GisFileMetaVO.WorkspaceInfo workspaceInfo(String workspaceCode) {
        Path root = workspaceResolver.configuredRoot(workspaceCode);
        return new GisFileMetaVO.WorkspaceInfo(
                workspaceCode.toUpperCase(Locale.ROOT), root.toString());
    }

    /**
     * 扫描、登记和解析进度在后台完成
     * @param dataSetId 数据集ID
     * @param request 工作区请求
     * @return 工作区提交
     */
    public GisFileMetaVO.WorkspaceSubmission addWorkspaceFiles(
            Long dataSetId, GisFileMetaVO.WorkspaceRequest request, Long operatorId) {
        if (dataSetId == null || dataSetId < 1) {
            throw new IllegalArgumentException("数据集ID无效");
        }
        GisDataSet dataSet = gisDataSetMapper.selectById(dataSetId);
        if (dataSet == null) {
            throw new IllegalArgumentException("数据集不存在或已删除");
        }
        if (request.vectorPlacement() != null) {
            dictionaries.requireItem("vectorPlacement", request.vectorPlacement());
        }
        if (request.vectorPlacement() != null && !Long.valueOf(2).equals(dataSet.getCategoryId())) {
            throw new IllegalArgumentException("仅矢量数据集支持设置矢量归组方式");
        }
        if (Long.valueOf(2).equals(dataSet.getCategoryId())) {
            vectorDataSetStyles.validatePlacement(
                    dataSetId,
                    request.vectorPlacement() == null ? "AUTO" : request.vectorPlacement());
        }
        Path entry = workspaceResolver.resolve(request.workspaceCode(), request.relativePath());
        String kind = Files.isDirectory(entry) ? "DIRECTORY" : "FILE";
        if ("FILE".equals(kind)) {
            String reason =
                    formats.checkAcceptance(
                            dataSet.getCategoryId(), entry.getFileName().toString());
            if (reason != null) {
                throw new IllegalArgumentException(reason);
            }
        }
        if (!workspaceSlots.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "工作区接入任务繁忙，请稍后重试");
        }
        String progressId = TaskNoGenerator.generateWorkspaceImportTaskNo();
        WorkspaceRun run = new WorkspaceRun(progressId, dataSet, request, kind, operatorId);
        workspaceRuns.put(progressId, run);
        observe(
                run,
                () ->
                        progressService.startIngestion(
                                progressId,
                                WORKSPACE_TASK_TYPE,
                                "工作区接入：" + dataSet.getDataSetName(),
                                dataSetId,
                                0,
                                null));
        try {
            workspaceExecutor.execute(() -> executeWorkspaceImport(run));
        } catch (RuntimeException ex) {
            finishWorkspaceImport(run, "工作区接入任务未能启动");
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "工作区接入队列已满，请稍后重试");
        }
        return new GisFileMetaVO.WorkspaceSubmission(
                dataSetId,
                ProgressSnapshot.reference(progressId, WORKSPACE_TASK_TYPE, TaskStatus.QUEUED));
    }

    private void executeWorkspaceImport(WorkspaceRun run) {
        WorkspaceInventory inventory = new WorkspaceInventory();
        try {
            reportWorkspaceProgress(run, true);
            try {
                Path entry =
                        workspaceResolver.resolve(
                                run.request.workspaceCode(), run.request.relativePath());
                if (Files.isDirectory(entry) != "DIRECTORY".equals(run.entryType)) {
                    throw new IllegalArgumentException("工作区入口类型已变化，请重新提交");
                }
                if ("DIRECTORY".equals(run.entryType)) {
                    scanWorkspace(entry, run, inventory);
                } else {
                    countWorkspaceEntry(run);
                    addWorkspaceCandidate(
                            run, inventory, entry, workspaceResolver.fileAttributes(entry));
                }
            } catch (RuntimeException ex) {
                inventory.complete = false;
                recordWorkspaceFailure(run, ex);
            }
            synchronized (run) {
                run.inventoryFinished = true;
                if (inventory.complete) {
                    run.inventoryBytes = run.discoveredBytes;
                    run.verificationBytes = run.discoveredBytes - run.skippedBytes;
                }
                reportWorkspaceProgress(run, true);
            }
            registerWorkspaceCandidates(run, inventory);
        } catch (RuntimeException ex) {
            recordWorkspaceFailure(run, ex);
        } finally {
            synchronized (run) {
                run.registrationComplete = true;
                if (run.registered == 0
                        && run.duplicates == 0
                        && run.unsupported == 0
                        && run.registrationFailed == 0
                        && run.error == null) {
                    run.error = "未发现该数据集分类可接入的文件";
                    run.registrationFailed++;
                }
                reportWorkspaceProgress(run, true);
                run.releasing = true;
            }
            releaseWorkspaceMetadata(run);
        }
    }

    private void recordWorkspaceFailure(WorkspaceRun run, RuntimeException error) {
        synchronized (run) {
            run.error =
                    error instanceof IllegalArgumentException
                                    || error instanceof IllegalStateException
                            ? error.getMessage()
                            : "工作区扫描登记失败";
            run.registrationFailed++;
            run.lastError = run.error;
        }
        log.warn("工作区接入部分失败: progressId={}, dataSetId={}", run.id, run.dataSet.getId(), error);
    }

    private void countWorkspaceEntry(WorkspaceRun run) {
        synchronized (run) {
            if (++run.scanned > processingProperties.getWorkspaceMaxScanEntries()) {
                throw new IllegalArgumentException("扫描条目超过工作区接入上限，仅登记已扫描的文件，请缩小目录范围");
            }
            reportWorkspaceProgress(run, false);
        }
    }

    private void addWorkspaceCandidate(
            WorkspaceRun run,
            WorkspaceInventory inventory,
            Path path,
            BasicFileAttributes discovered) {
        long index;
        synchronized (run) {
            run.discoveredBytes = Math.addExact(run.discoveredBytes, discovered.size());
            index = run.scanned;
            reportWorkspaceProgress(run, false);
        }
        inventory
                .candidates
                .computeIfAbsent(path.getParent(), ignored -> new ArrayList<>())
                .add(new WorkspaceCandidate(path, discovered, index));
    }

    private void registerWorkspaceCandidates(WorkspaceRun run, WorkspaceInventory inventory) {
        try (var workers =
                new FileGroupAssemblyService.InputQueue<WorkspaceResult>(
                        workspaceFileExecutor,
                        capacity,
                        result -> applyWorkspaceResult(run, result))) {
            for (Path directory : inventory.closedDirectories) {
                List<WorkspaceCandidate> candidates = inventory.candidates.remove(directory);
                if (candidates == null) {
                    continue;
                }
                for (WorkspaceCandidate candidate : candidates) {
                    workers.submit(() -> registerWorkspaceCandidate(run, candidate));
                }
                workers.drain();
                List<Long> ids = run.directoryFiles.remove(directory);
                if (!run.incompleteDirectories.contains(directory)
                        && ids != null
                        && !ids.isEmpty()) {
                    try {
                        spatialMetadataService.releaseIngestionFiles(run.id, ids);
                    } catch (RuntimeException ex) {
                        log.warn("工作区文件组提前放行失败，批次收口时重试: progressId={}", run.id, ex);
                    }
                }
            }
            for (List<WorkspaceCandidate> candidates : inventory.candidates.values()) {
                for (WorkspaceCandidate candidate : candidates) {
                    workers.submit(() -> registerWorkspaceCandidate(run, candidate));
                }
            }
        }
    }

    private WorkspaceResult registerWorkspaceCandidate(
            WorkspaceRun run, WorkspaceCandidate candidate) {
        Path path = candidate.path();
        BasicFileAttributes discovered = candidate.attributes();
        String name = path.getFileName().toString();
        String key = "workspace:" + candidate.index();
        observe(
                run,
                () ->
                        progressService.reportIngestionFile(
                                run.id,
                                key,
                                name,
                                ProgressStage.indeterminate("REGISTERING", "正在登记")));
        try {
            String code = run.request.workspaceCode().toUpperCase(Locale.ROOT);
            String relative = workspaceResolver.normalizeRelative(path, code);
            long started = System.nanoTime();
            Path resolved = workspaceResolver.resolve(code, relative);
            BasicFileAttributes attributes = workspaceResolver.fileAttributes(resolved);
            capacity.recordStorageLatency(System.nanoTime() - started);
            if (!path.equals(resolved)
                    || attributes.size() != discovered.size()
                    || !attributes.lastModifiedTime().equals(discovered.lastModifiedTime())
                    || !Objects.equals(attributes.fileKey(), discovered.fileKey())) {
                throw new IllegalArgumentException("文件在扫描后已变化");
            }
            if (relative.length() > 1000 || name.length() > 255) {
                throw new IllegalArgumentException("文件路径或名称过长");
            }
            var item =
                    transactions.execute(
                            status -> registerWorkspaceFile(run, code, relative, name, attributes));
            return new WorkspaceResult(path.getParent(), discovered.size(), item, null);
        } catch (RuntimeException ex) {
            log.warn("工作区文件登记失败: progressId={}, fileName={}", run.id, name, ex);
            return new WorkspaceResult(path.getParent(), discovered.size(), null, "文件登记失败：" + name);
        } finally {
            observe(run, () -> progressService.reportIngestionFile(run.id, key, name, null));
        }
    }

    private void applyWorkspaceResult(WorkspaceRun run, WorkspaceResult result) {
        synchronized (run) {
            if (result.error() != null) {
                run.registrationFailed++;
                run.failedBytes += result.bytes();
                run.lastError = result.error();
                run.incompleteDirectories.add(result.directory());
            } else if ("DUPLICATE".equals(result.item().status())) {
                run.duplicates++;
                run.skippedBytes += result.bytes();
                run.verificationSkippedBytes += result.bytes();
            } else {
                run.registered++;
                run.registeredBytes += result.bytes();
                run.directoryFiles
                        .computeIfAbsent(result.directory(), ignored -> new ArrayList<>())
                        .add(result.item().fileMetaId());
            }
            reportWorkspaceProgress(run, false);
        }
    }

    private void releaseWorkspaceMetadata(WorkspaceRun run) {
        try {
            spatialMetadataService.releaseIngestion(run.id);
            finishWorkspaceImport(run, run.error);
        } catch (RuntimeException ex) {
            log.warn("工作区解析放行失败: progressId={}", run.id, ex);
        } finally {
            synchronized (run) {
                run.releasing = false;
            }
        }
    }

    private void workspaceRegistrationFailed(WorkspaceRun run, String message) {
        synchronized (run) {
            run.registrationFailed++;
            run.lastError = message;
            reportWorkspaceProgress(run, false);
        }
    }

    private void reportWorkspaceProgress(WorkspaceRun run, boolean force) {
        synchronized (run) {
            if (run.completed && !force) {
                return;
            }
            run.progressDirty = true;
            long now = System.nanoTime();
            if (!force && now - run.lastPush < WORKSPACE_PUSH_INTERVAL_NANOS) {
                return;
            }
            run.lastPush = now;
            String message =
                    "已扫描"
                            + run.scanned
                            + "项，登记"
                            + run.registered
                            + "个，重复"
                            + run.duplicates
                            + "个，不支持"
                            + run.unsupported
                            + "个，登记失败"
                            + run.registrationFailed
                            + "个";
            if (run.lastError != null) {
                message += "；" + run.lastError;
            }
            ProgressStage stage;
            if (!run.inventoryFinished) {
                stage =
                        ProgressStage.counting(
                                "SCANNING", message, run.scanned, ProgressUnit.ENTRY);
            } else if (!run.registrationComplete) {
                stage = ProgressStage.indeterminate("REGISTERING", "正在登记已扫描文件。" + message);
            } else {
                stage = ProgressStage.indeterminate("INGESTING", "扫描登记结束，正在核对文件组");
            }
            Long totalBytes = run.inventoryBytes;
            List<ProgressUpdate> updates = new ArrayList<>();
            updates.add(
                    ProgressUpdate.summaryChanged(
                            new ProgressSummary(
                                    run.registered
                                            + run.registrationFailed
                                            + run.duplicates
                                            + run.unsupported,
                                    run.registered,
                                    run.registrationFailed,
                                    run.duplicates + run.unsupported,
                                    ProgressUnit.FILE)));
            updates.add(
                    ProgressUpdate.metric(
                            "SCANNED_ENTRIES", "已扫描条目", run.scanned, null, ProgressUnit.ENTRY));
            updates.add(
                    ProgressUpdate.metric(
                            "REGISTERED_FILES", "已登记文件", run.registered, null, ProgressUnit.FILE));
            updates.add(
                    ProgressUpdate.metric(
                            "DUPLICATE_FILES", "重复跳过", run.duplicates, null, ProgressUnit.FILE));
            updates.add(
                    ProgressUpdate.metric(
                            "UNSUPPORTED_FILES",
                            "格式不支持",
                            run.unsupported,
                            null,
                            ProgressUnit.FILE));
            updates.add(
                    ProgressUpdate.metric(
                            "REGISTRATION_FAILED",
                            "登记失败",
                            run.registrationFailed,
                            null,
                            ProgressUnit.FILE));
            updates.add(
                    ProgressUpdate.metric(
                            "DISCOVERED_BYTES",
                            "已发现文件字节",
                            run.discoveredBytes,
                            totalBytes,
                            ProgressUnit.BYTE));
            updates.add(
                    ProgressUpdate.metric(
                            "REGISTERED_BYTES",
                            "已登记文件字节",
                            run.registeredBytes,
                            totalBytes,
                            ProgressUnit.BYTE));
            updates.add(
                    ProgressUpdate.metric(
                            "SKIPPED_BYTES",
                            "已跳过文件字节",
                            run.skippedBytes,
                            totalBytes,
                            ProgressUnit.BYTE));
            updates.add(
                    ProgressUpdate.metric(
                            "INPUT_FAILED_BYTES",
                            "登记失败文件字节",
                            run.failedBytes,
                            totalBytes,
                            ProgressUnit.BYTE));
            updates.add(
                    ProgressUpdate.metric(
                            "VERIFIED_BYTES",
                            "已读取校验字节",
                            0,
                            run.verificationBytes,
                            ProgressUnit.BYTE));
            updates.add(
                    ProgressUpdate.metric(
                            "VERIFICATION_SKIPPED_BYTES",
                            "免校验文件字节",
                            run.verificationSkippedBytes,
                            run.verificationBytes,
                            ProgressUnit.BYTE));
            updates.add(ProgressUpdate.stageChanged(stage));
            ProgressUpdate[] snapshot = updates.toArray(ProgressUpdate[]::new);
            observe(
                    run,
                    () -> {
                        if (run.completed) {
                            progressService.sealIngestion(run.id, run.error, snapshot);
                        } else {
                            progressService.updateIngestion(run.id, snapshot);
                        }
                    });
            run.progressDirty = false;
        }
    }

    /** 批次登记收口时提交最终字节指标和登记结果。 */
    private void finishWorkspaceImport(WorkspaceRun run, String error) {
        synchronized (run) {
            if (run.completed) {
                return;
            }
            run.error = error;
            run.completed = true;
            reportWorkspaceProgress(run, true);
        }
        workspaceRuns.remove(run.id, run);
        workspaceSlots.release();
    }

    private void observe(WorkspaceRun run, Runnable update) {
        try {
            update.run();
        } catch (RuntimeException ex) {
            log.debug("工作区进度更新不可用: progressId={}", run.id, ex);
        }
    }

    /** 节流窗口内的最后一次变化也会发送，避免只有少量慢文件时中间计数长期不更新。 */
    @Scheduled(fixedDelay = 500)
    public void flushWorkspaceProgress() {
        for (WorkspaceRun run : workspaceRuns.values()) {
            boolean renew = false;
            boolean retry = false;
            synchronized (run) {
                if (run.completed) {
                    continue;
                }
                long now = System.nanoTime();
                if (now - run.waitRenewedAt >= TimeUnit.SECONDS.toNanos(30)) {
                    run.waitRenewedAt = now;
                    renew = true;
                    if (run.registrationComplete && !run.releasing) {
                        run.releasing = true;
                        retry = true;
                    }
                }
                if (run.progressDirty) {
                    reportWorkspaceProgress(run, false);
                }
            }
            if (renew) {
                try {
                    spatialMetadataService.renewIngestionWaiting(run.id);
                } catch (RuntimeException ex) {
                    log.warn("工作区接入续租失败: progressId={}", run.id, ex);
                }
            }
            if (retry) {
                try {
                    workspaceExecutor.execute(() -> releaseWorkspaceMetadata(run));
                } catch (RuntimeException ex) {
                    synchronized (run) {
                        run.releasing = false;
                    }
                    log.warn("工作区接入放行重试失败: progressId={}", run.id, ex);
                }
            }
        }
    }

    /** 本次接入的运行态关联；不进入gis_processing_task，也不充当文件身份。 */
    private static final class WorkspaceRun {
        final String id;
        final GisDataSet dataSet;
        final GisFileMetaVO.WorkspaceRequest request;
        final String entryType;
        final Long operatorId;
        final Map<Path, List<Long>> directoryFiles = new HashMap<>();
        final Set<Path> incompleteDirectories = new HashSet<>();
        long scanned, registered, duplicates, unsupported, registrationFailed, lastPush;
        long discoveredBytes, registeredBytes, skippedBytes, failedBytes;
        Long inventoryBytes;
        Long verificationBytes;
        long verificationSkippedBytes;
        boolean inventoryFinished;
        boolean registrationComplete;
        boolean releasing;
        long waitRenewedAt = System.nanoTime();
        boolean progressDirty;
        String lastError, error;
        boolean completed;

        WorkspaceRun(
                String id,
                GisDataSet dataSet,
                GisFileMetaVO.WorkspaceRequest request,
                String entryType,
                Long operatorId) {
            this.id = id;
            this.dataSet = dataSet;
            this.request = request;
            this.entryType = entryType;
            this.operatorId = operatorId;
        }
    }

    private record WorkspaceResult(
            Path directory, long bytes, GisFileMetaVO.WorkspaceItem item, String error) {}

    private record WorkspaceCandidate(Path path, BasicFileAttributes attributes, long index) {}

    /** 文件清单受扫描条目上限约束，随后登记复用此处获得的文件属性。 */
    private static final class WorkspaceInventory {
        final Map<Path, List<WorkspaceCandidate>> candidates = new LinkedHashMap<>();
        final List<Path> closedDirectories = new ArrayList<>();
        boolean complete = true;
    }

    private void scanWorkspace(Path entry, WorkspaceRun run, WorkspaceInventory inventory) {
        try {
            Files.walkFileTree(
                    entry,
                    Set.<FileVisitOption>of(),
                    Boolean.TRUE.equals(run.request.includeSubdirectories())
                            ? Integer.MAX_VALUE
                            : 1,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult preVisitDirectory(
                                Path directory, BasicFileAttributes attributes) {
                            countWorkspaceEntry(run);
                            try {
                                workspaceResolver.resolve(
                                        run.request.workspaceCode(),
                                        workspaceResolver.normalizeRelative(
                                                directory, run.request.workspaceCode()));
                                return FileVisitResult.CONTINUE;
                            } catch (IllegalArgumentException ex) {
                                inventory.complete = false;
                                run.incompleteDirectories.add(directory.getParent());
                                workspaceRegistrationFailed(run, "目录不在受控范围或不可读");
                                return FileVisitResult.SKIP_SUBTREE;
                            }
                        }

                        @Override
                        public FileVisitResult visitFile(
                                Path file, BasicFileAttributes attributes) {
                            countWorkspaceEntry(run);
                            if (attributes.isDirectory()) {
                                return FileVisitResult.CONTINUE;
                            }
                            String reason =
                                    formats.checkAcceptance(
                                            run.dataSet.getCategoryId(),
                                            file.getFileName().toString());
                            if (reason != null) {
                                synchronized (run) {
                                    run.unsupported++;
                                    if (attributes.isRegularFile()) {
                                        run.discoveredBytes =
                                                Math.addExact(
                                                        run.discoveredBytes, attributes.size());
                                        run.skippedBytes += attributes.size();
                                    }
                                    run.lastError = reason;
                                    reportWorkspaceProgress(run, false);
                                }
                            } else if (attributes.isRegularFile()) {
                                addWorkspaceCandidate(run, inventory, file, attributes);
                            } else {
                                run.incompleteDirectories.add(file.getParent());
                                workspaceRegistrationFailed(run, "禁止接入链接或特殊文件");
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFileFailed(Path file, IOException error) {
                            countWorkspaceEntry(run);
                            inventory.complete = false;
                            run.incompleteDirectories.add(file.getParent());
                            workspaceRegistrationFailed(run, "无法扫描文件或目录");
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(
                                Path directory, IOException error) {
                            if (error != null) {
                                inventory.complete = false;
                                workspaceRegistrationFailed(run, "目录未能完整扫描");
                            } else if (!entry.equals(directory)
                                    && !run.incompleteDirectories.contains(directory)
                                    && inventory.candidates.containsKey(directory)) {
                                inventory.closedDirectories.add(directory);
                            }
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException ex) {
            throw new IllegalArgumentException("工作区目录扫描失败");
        }
    }

    private GisFileMetaVO.WorkspaceItem registerWorkspaceFile(
            WorkspaceRun run,
            String code,
            String relative,
            String name,
            BasicFileAttributes attributes) {
        GisDataSet locked = gisDataSetMapper.selectActiveByIdForUpdate(run.dataSet.getId());
        if (locked == null
                || !Objects.equals(locked.getCategoryId(), run.dataSet.getCategoryId())) {
            throw new IllegalStateException("数据集已删除或分类已变更，请重新接入");
        }
        GisFileMeta existing =
                gisFileMetaMapper.selectOne(
                        new LambdaQueryWrapper<GisFileMeta>()
                                .eq(GisFileMeta::getDataSetId, locked.getId())
                                .eq(GisFileMeta::getSourceType, "WORKSPACE")
                                .eq(GisFileMeta::getWorkspaceCode, code)
                                .eq(GisFileMeta::getRelativePath, relative));
        if (existing != null) {
            boolean changed =
                    !Objects.equals(existing.getSizeBytes(), attributes.size())
                            || !Objects.equals(
                                    existing.getSourceModifiedAt(),
                                    attributes.lastModifiedTime().toMillis());
            if (changed) {
                spatialMetadataService.markSourceUnavailable(
                        existing.getId(), "SOURCE_CHANGED", "工作区源文件已变化，请删除记录后重新接入");
            }
            return new GisFileMetaVO.WorkspaceItem(
                    existing.getId(), relative, "DUPLICATE", changed ? "源文件已变化，请删除记录后重新接入" : null);
        }
        GisFileMeta meta = new GisFileMeta();
        meta.setId(IdWorker.getId());
        meta.setDataSetId(locked.getId());
        meta.setIngestProgressId(run.id);
        meta.setSourceType("WORKSPACE");
        meta.setWorkspaceCode(code);
        meta.setRelativePath(relative);
        meta.setSourceModifiedAt(attributes.lastModifiedTime().toMillis());
        meta.setOriginalName(name);
        meta.setExtension(FileUploadUtil.extensionOf(meta.getOriginalName()));
        meta.setSizeBytes(attributes.size());
        meta.setCreatedBy(run.operatorId);
        meta.setFileStatus("READY");
        meta.setCleanupStatus("NOT_REQUIRED");
        meta.setMetadataStatus("WAITING");
        meta.setMetadataLeaseExpiresAt(LocalDateTime.now().plusMinutes(15));
        meta.setMetadataVersion(0L);
        meta.setDeleted(0);
        meta.setCreateTime(LocalDateTime.now());
        meta.setUpdateTime(meta.getCreateTime());
        if (Long.valueOf(2).equals(locked.getCategoryId())) {
            String placement = Objects.requireNonNullElse(run.request.vectorPlacement(), "AUTO");
            meta.setVectorDatasetStyleId(
                    vectorDataSetStyles.preparePlacement(locked.getId(), placement).getId());
            meta.setVectorPlacement(placement);
        }
        if (gisFileMetaMapper.insert(meta) != 1) {
            throw new IllegalStateException("工作区文件登记失败");
        }
        dataSetService.updateFileStatistics(null, meta);
        return new GisFileMetaVO.WorkspaceItem(meta.getId(), relative, "WAITING", null);
    }
}
