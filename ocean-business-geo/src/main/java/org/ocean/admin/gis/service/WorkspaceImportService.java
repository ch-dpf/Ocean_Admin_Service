package org.ocean.admin.gis.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.config.TaskExecutionConfig.IngestionCapacity;
import org.ocean.admin.gis.config.TaskExecutionConfig.IngestionCapacityReleased;
import org.ocean.admin.gis.config.TaskExecutionConfig.IngestionWakeup;
import org.ocean.admin.gis.entity.GisDataSet;
import org.ocean.admin.gis.entity.GisDataSetCategory;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.entity.GisIngestionBatch;
import org.ocean.admin.gis.entity.GisIngestionJob.Member;
import org.ocean.admin.gis.mapper.GisDataSetMapper;
import org.ocean.admin.gis.mapper.GisFileMetaMapper;
import org.ocean.admin.gis.processing.config.GisProcessingProperties;
import org.ocean.admin.gis.processing.input.ControlledWorkspaceResolver;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.ocean.admin.gis.progress.ProgressUpdate;
import org.ocean.admin.gis.progress.RealtimeProgressService;
import org.ocean.admin.gis.service.IngestionBatchService.IngestionBatchSubmission;
import org.ocean.admin.gis.util.FileUploadUtil;
import org.ocean.admin.gis.vo.GisFileMetaVO;
import org.ocean.admin.gis.vo.GisFileMetaVO.WorkspaceImportRequest;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/** 受控工作区盘点和文件原位登记。 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WorkspaceImportService {
    private static final String TYPE = "GIS_WORKSPACE_IMPORT";
    private static final int MAX_PENDING_SCANS = 100;
    private static final long SCAN_PUSH_INTERVAL = TimeUnit.MILLISECONDS.toNanos(500);
    private final GisFileMetaMapper files;
    private final GisDataSetMapper dataSets;
    private final DataSetService dataSetService;
    private final FileGroupService fileGroups;
    private final VectorDataSetStyleService vectorDataSetStyles;
    private final ControlledWorkspaceResolver workspace;
    private final GisProcessingProperties processingProperties;
    private final TransactionTemplate transactions;
    private final FileFormatService formats;
    private final IngestionCapacity capacity;
    private final IngestionBatchService batches;
    private final RealtimeProgressService progress;
    private final ObjectMapper json;
    private final Set<String> localScans = ConcurrentHashMap.newKeySet();
    private IngestionWakeup scanWakeup;

    @Resource(name = "workspaceImportExecutor")
    private Executor workspaceExecutor;

    @PostConstruct
    void initializeScanWakeup() {
        scanWakeup = new IngestionWakeup(workspaceExecutor, this::dispatchScans);
    }

    /** 启动后检查一次可恢复的工作区盘点。 */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverWorkspaceScans() {
        scanWakeup.request();
    }

    @EventListener
    public void capacityReleased(IngestionCapacityReleased event) {
        if (event.workspaces()) {
            scanWakeup.request();
        }
    }

    public GisFileMetaVO.WorkspaceInfo workspaceInfo(String workspaceCode) {
        return new GisFileMetaVO.WorkspaceInfo(
                workspaceCode.toUpperCase(Locale.ROOT), workspace.configuredRoot(workspaceCode).toString());
    }

    public IngestionBatchSubmission submitWorkspaceImport(
            Long dataSetId, WorkspaceImportRequest request, Long operator) {
        if (dataSetId == null || dataSetId < 1) {
            throw new IllegalArgumentException("数据集ID无效");
        }
        GisDataSet dataSet = dataSets.selectById(dataSetId);
        if (dataSet == null) {
            throw new IllegalArgumentException("数据集不存在或已删除");
        }
        String placement = null;
        if (isVector(dataSet.getCategoryId())) {
            placement = Objects.requireNonNullElse(request.vectorPlacement(), "AUTO");
            vectorDataSetStyles.validatePlacement(dataSetId, placement);
        }
        Path path = workspace.resolve(request.workspaceCode(), request.relativePath());
        boolean directory = Files.isDirectory(path);
        if (!directory) {
            String reason = formats.checkAcceptance(dataSet.getCategoryId(), path.getFileName().toString());
            if (reason != null) {
                throw new IllegalArgumentException(reason);
            }
        }
        if (batches.pendingWorkspaceCount() >= MAX_PENDING_SCANS) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "工作区盘点任务繁忙，请稍后重试");
        }
        String id = TaskNoGenerator.generateWorkspaceImportTaskNo();
        String title = "工作区接入：" + dataSet.getDataSetName();
        ScanRequest scan = new ScanRequest(request, directory, placement);
        var submission = batches.openWorkspace(id, dataSet, operator, title, json.writeValueAsString(scan));
        try {
            progress.startIngestion(id, TYPE, title, dataSetId, 0, null);
        } finally {
            scanWakeup.request();
        }
        return submission;
    }

    private void dispatchScans() {
        try {
            List<GisIngestionBatch> pending = batches.pendingWorkspaceScans();
            for (GisIngestionBatch batch : pending) {
                if (!scheduleScan(batch)) {
                    break;
                }
            }
        } catch (RuntimeException ex) {
            log.warn("工作区盘点任务暂未调度", ex);
        }
    }

    private boolean scheduleScan(GisIngestionBatch batch) {
        if (!localScans.add(batch.getId())) {
            return true;
        }
        var permit = capacity.tryAcquireWorkspaceScan();
        if (permit == null) {
            localScans.remove(batch.getId());
            return false;
        }
        try {
            workspaceExecutor.execute(() -> {
                boolean dispatchedNormally = false;
                try (permit) {
                    batch.setScanToken(UUID.randomUUID().toString());
                    if (batches.claimScan(batch)) {
                        scanBatch(batch);
                    }
                    dispatchedNormally = true;
                } catch (RuntimeException ex) {
                    log.warn("工作区盘点暂未完成: batchId={}", batch.getId(), ex);
                } finally {
                    localScans.remove(batch.getId());
                    if (dispatchedNormally) {
                        scanWakeup.request();
                    }
                }
            });
            return true;
        } catch (RejectedExecutionException ex) {
            permit.close();
            localScans.remove(batch.getId());
            return false;
        }
    }

    private void scanBatch(GisIngestionBatch batch) {
        ScanRequest scan = json.readValue(batch.getWorkspaceRequest(), ScanRequest.class);
        WorkspaceImportRequest request = scan.request();
        Inventory inventory = new Inventory();
        progress.startIngestion(batch.getId(), TYPE, batch.getTitle(), batch.getDataSetId(), 0, null);
        try {
            Path entry = workspace.resolve(request.workspaceCode(), request.relativePath());
            if (scan.directory() != Files.isDirectory(entry)) {
                throw new IllegalArgumentException("工作区入口类型已变化，请重新提交");
            }
            if (scan.directory()) {
                scanDirectory(batch, request, entry, inventory);
            } else {
                countEntry(batch, inventory);
                addCandidate(batch, request.workspaceCode(), entry, workspace.fileAttributes(entry), inventory);
            }
        } catch (IOException | RuntimeException ex) {
            inventory.error = "工作区盘点未完整完成：" + Objects.toString(ex.getMessage(), "来源不可读");
            log.warn("工作区盘点部分失败: batchId={}", batch.getId(), ex);
        }
        if (batches.claimScan(batch)) {
            publishScan(batch.getId(), inventory, true);
            batches.sealWorkspace(batch, inventory.members, inventory.skipped, abridge(inventory.error));
        }
    }

    private void scanDirectory(
            GisIngestionBatch batch, WorkspaceImportRequest request, Path entry, Inventory inventory)
            throws IOException {
        Files.walkFileTree(
                entry, Set.of(), Boolean.TRUE.equals(request.includeSubdirectories()) ? Integer.MAX_VALUE : 1,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path path, BasicFileAttributes attributes) {
                        countEntry(batch, inventory);
                        try {
                            workspace.resolve(request.workspaceCode(),
                                    workspace.normalizeRelative(path, request.workspaceCode()));
                            return FileVisitResult.CONTINUE;
                        } catch (IllegalArgumentException ex) {
                            inventory.error = "工作区目录不可读";
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }

                    @Override
                    public FileVisitResult visitFile(Path path, BasicFileAttributes attributes) {
                        countEntry(batch, inventory);
                        if (!attributes.isDirectory()) {
                            addCandidate(batch, request.workspaceCode(), path, attributes, inventory);
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path path, IOException error) {
                        countEntry(batch, inventory);
                        inventory.error = "部分文件或目录不可读";
                        return FileVisitResult.CONTINUE;
                    }
                });
    }

    private void addCandidate(
            GisIngestionBatch batch, String code, Path path, BasicFileAttributes attributes, Inventory inventory) {
        String name = path.getFileName().toString();
        if (!attributes.isRegularFile()) {
            inventory.error = "工作区包含链接或特殊文件";
            return;
        }
        String reason = formats.checkAcceptance(batch.getCategoryId(), name);
        if (reason != null) {
            inventory.skipped++;
            return;
        }
        String relative = workspace.normalizeRelative(path, code);
        if (relative.length() > 1000 || name.length() > 255) {
            inventory.error = "文件路径或名称过长";
            return;
        }
        inventory.members.add(new Member(null, name, attributes.size(), code.toUpperCase(Locale.ROOT),
                relative, attributes.lastModifiedTime().toMillis(), Objects.toString(attributes.fileKey(), null)));
        inventory.bytes = Math.addExact(inventory.bytes, attributes.size());
    }

    private void countEntry(GisIngestionBatch batch, Inventory inventory) {
        if (++inventory.entries > processingProperties.getWorkspaceMaxScanEntries()) {
            throw new IllegalArgumentException("已达到扫描条目上限，只登记已盘点的文件");
        }
        long now = System.nanoTime();
        if (now - inventory.lastRenewal >= TimeUnit.SECONDS.toNanos(30)) {
            if (!batches.claimScan(batch)) {
                throw new IllegalStateException("工作区盘点租约已失效");
            }
            inventory.lastRenewal = now;
        }
        if (now - inventory.lastPush >= SCAN_PUSH_INTERVAL) {
            publishScan(batch.getId(), inventory, false);
            inventory.lastPush = now;
        }
    }

    private void publishScan(String id, Inventory inventory, boolean sealed) {
        Long total = sealed ? inventory.bytes : null;
        progress.updateIngestion(id,
                ProgressUpdate.stageChanged(ProgressStage.counting(
                        "SCANNING", "正在盘点工作区", inventory.entries, ProgressUnit.ENTRY)),
                ProgressUpdate.metric("SCANNED_ENTRIES", "已扫描条目", inventory.entries, null, ProgressUnit.ENTRY),
                ProgressUpdate.metric("DISCOVERED_BYTES", "已发现文件字节", inventory.bytes, total, ProgressUnit.BYTE));
    }

    /** 组任务在执行线程中核对盘点快照，并以短事务登记成员。 */
    public List<Long> registerGroup(GisIngestionBatch batch, List<Member> members, Runnable claimGuard) {
        for (Member member : members) {
            claimGuard.run();
            long started = System.nanoTime();
            Path path = workspace.resolve(member.workspaceCode(), member.relativePath());
            BasicFileAttributes attributes = workspace.fileAttributes(path);
            capacity.recordStorageLatency(System.nanoTime() - started);
            if (!attributes.isRegularFile() || attributes.size() != member.size()
                    || attributes.lastModifiedTime().toMillis() != member.modifiedAt()
                    || !Objects.equals(Objects.toString(attributes.fileKey(), null), member.fileKey())) {
                throw new IllegalStateException("工作区源文件在盘点后已变化：" + member.name());
            }
        }
        ScanRequest scan = json.readValue(batch.getWorkspaceRequest(), ScanRequest.class);
        return transactions.execute(status -> {
            GisDataSet dataSet = dataSets.selectActiveByIdForUpdate(batch.getDataSetId());
            if (dataSet == null || !Objects.equals(dataSet.getCategoryId(), batch.getCategoryId())) {
                throw new IllegalStateException("数据集已删除或分类已变更，请重新接入");
            }
            claimGuard.run();
            List<Long> ids = new ArrayList<>(members.size());
            for (Member member : members) {
                Long id = registerMember(batch, member, scan.placement());
                if (id != null) {
                    ids.add(id);
                }
            }
            return ids;
        });
    }

    private Long registerMember(GisIngestionBatch batch, Member member, String placement) {
        GisFileMeta existing = files.selectOne(new LambdaQueryWrapper<GisFileMeta>()
                .eq(GisFileMeta::getDataSetId, batch.getDataSetId())
                .eq(GisFileMeta::getSourceType, "WORKSPACE")
                .eq(GisFileMeta::getWorkspaceCode, member.workspaceCode())
                .eq(GisFileMeta::getRelativePath, member.relativePath()));
        if (existing != null) {
            if (!Objects.equals(existing.getSizeBytes(), member.size())
                    || !Objects.equals(existing.getSourceModifiedAt(), member.modifiedAt())) {
                fileGroups.markSourceUnavailable(
                        existing.getId(), "SOURCE_CHANGED", "工作区源文件已变化，请删除记录后重新接入");
            }
            return batch.getId().equals(existing.getIngestProgressId()) ? existing.getId() : null;
        }
        GisFileMeta meta = new GisFileMeta();
        meta.setId(IdWorker.getId());
        meta.setDataSetId(batch.getDataSetId());
        meta.setIngestProgressId(batch.getId());
        meta.setSourceType("WORKSPACE");
        meta.setWorkspaceCode(member.workspaceCode());
        meta.setRelativePath(member.relativePath());
        meta.setSourceModifiedAt(member.modifiedAt());
        meta.setOriginalName(member.name());
        meta.setExtension(FileUploadUtil.extensionOf(member.name()));
        meta.setSizeBytes(member.size());
        meta.setCreatedBy(batch.getOperatorId());
        meta.setFileStatus("READY");
        meta.setCleanupStatus("NOT_REQUIRED");
        meta.setMetadataStatus("WAITING");
        meta.setMetadataLeaseExpiresAt(LocalDateTime.now().plusMinutes(15));
        meta.setMetadataVersion(0L);
        meta.setDeleted(0);
        meta.setCreateTime(LocalDateTime.now());
        meta.setUpdateTime(meta.getCreateTime());
        if (isVector(batch.getCategoryId())) {
            meta.setVectorDatasetStyleId(vectorDataSetStyles.preparePlacement(batch.getDataSetId(), placement).getId());
            meta.setVectorPlacement(placement);
        }
        if (files.insert(meta) != 1) {
            throw new IllegalStateException("工作区文件登记失败");
        }
        dataSetService.updateFileStatistics(null, meta);
        return meta.getId();
    }

    private static boolean isVector(Long category) {
        return GisDataSetCategory.VECTOR.categoryId().equals(category);
    }

    private static String abridge(String value) {
        return value == null || value.length() <= 1000 ? value : value.substring(0, 1000);
    }

    private record ScanRequest(WorkspaceImportRequest request, boolean directory, String placement) {}

    private static final class Inventory {
        final List<Member> members = new ArrayList<>();
        long entries;
        long bytes;
        long skipped;
        long lastPush;
        long lastRenewal = System.nanoTime();
        String error;
    }
}
