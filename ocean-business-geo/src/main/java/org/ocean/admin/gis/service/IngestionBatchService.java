package org.ocean.admin.gis.service;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.dto.GisUploadChunkCommand.BatchRequest;
import org.ocean.admin.gis.dto.TaskStatus;
import org.ocean.admin.gis.entity.GisDataSet;
import org.ocean.admin.gis.entity.GisDataSetCategory;
import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.entity.GisFileGroup;
import org.ocean.admin.gis.entity.GisIngestionBatch;
import org.ocean.admin.gis.entity.GisIngestionJob;
import org.ocean.admin.gis.entity.GisIngestionJob.Member;
import org.ocean.admin.gis.mapper.GisDataSetMapper;
import org.ocean.admin.gis.mapper.GisIngestionJobMapper;
import org.ocean.admin.gis.processing.input.ControlledWorkspaceResolver;
import org.ocean.admin.gis.progress.ProgressSnapshot;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressSummary;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.ocean.admin.gis.progress.ProgressUpdate;
import org.ocean.admin.gis.progress.RealtimeProgressService;
import org.ocean.admin.gis.util.FileUploadUtil;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** 批次受理、输入封存及终态汇总。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class IngestionBatchService {
    private final GisIngestionJobMapper jobs;
    private final GisDataSetMapper dataSets;
    private final FileUploadUtil storage;
    private final ControlledWorkspaceResolver workspace;
    private final TransactionTemplate transactions;
    private final RealtimeProgressService progress;
    private final ObjectMapper json;
    private final ApplicationEventPublisher events;

    public record IngestionBatchSubmission(Long dataSetId, String batchId, ProgressSnapshot.Reference progress) {}

    /** 已持久化的新待办在事务提交后唤醒派发。 */
    record JobsQueued() {}

    public void openUpload(String id, GisDataSet dataSet, Long operator, String title) {
        open(id, "GIS_UPLOAD", dataSet, title, operator, null);
    }

    public IngestionBatchSubmission openWorkspace(
            String id, GisDataSet dataSet, Long operator, String title, String request) {
        open(id, "GIS_WORKSPACE_IMPORT", dataSet, title, operator, request);
        return new IngestionBatchSubmission(
                dataSet.getId(), id, ProgressSnapshot.reference(id, "GIS_WORKSPACE_IMPORT", TaskStatus.QUEUED));
    }

    private void open(
            String id, String type, GisDataSet target, String title, Long operator, String workspaceRequest) {
        GisIngestionBatch batch = new GisIngestionBatch();
        batch.setId(id);
        batch.setType(type);
        batch.setDataSetId(target.getId());
        batch.setCategoryId(target.getCategoryId());
        batch.setTitle(title);
        batch.setOperatorId(operator);
        batch.setWorkspaceRequest(workspaceRequest);
        jobs.insertBatch(batch);
    }

    public GisIngestionBatch requireBatch(String id) {
        GisIngestionBatch batch = jobs.batch(id);
        if (batch == null) {
            throw new IllegalStateException("接入批次不存在");
        }
        return batch;
    }

    public boolean isSealed(String id) {
        GisIngestionBatch batch = jobs.batch(id);
        return batch != null && batch.getSealedAt() != null;
    }

    public boolean isFinished(String id) {
        GisIngestionBatch batch = jobs.batch(id);
        return batch != null && batch.getSealedAt() != null && jobs.jobs(id).stream().allMatch(this::terminal);
    }

    public int pendingWorkspaceCount() {
        return jobs.pendingWorkspaceCount();
    }

    public List<GisIngestionBatch> pendingWorkspaceScans() {
        return jobs.unsealedWorkspaces();
    }

    public boolean claimScan(GisIngestionBatch batch) {
        return jobs.claimScan(batch.getId(), batch.getScanToken()) == 1;
    }

    public void sealUpload(String id, BatchRequest manifest, Map<Integer, Long> confirmedOffsets) {
        GisIngestionBatch batch = requireBatch(id);
        if (batch.getSealedAt() != null) {
            // 客户端重复提交封存时，允许重新派发已可领取的待办。
            events.publishEvent(new JobsQueued());
            publish(id);
            return;
        }
        seal(batch, uploadMembers(manifest), confirmedOffsets, 0, null);
    }

    /** 能从清单确定成员的文件组可以随接收完成提前提交。 */
    public void enqueueReceivedUploadGroups(
            String id, BatchRequest manifest, Map<Integer, Long> confirmedOffsets) {
        List<Member> members = uploadMembers(manifest);
        if (members.stream().anyMatch(member ->
                List.of("tab", "mif").contains(GisFileFormat.extension(member.name())))) {
            return;
        }
        GisIngestionBatch batch = requireBatch(id);
        if (batch.getSealedAt() != null) {
            return;
        }
        List<GisIngestionJob> ready = planGroups(batch, members, confirmedOffsets).stream()
                .filter(job -> "QUEUED".equals(job.getStatus()))
                .toList();
        if (ready.isEmpty()) {
            return;
        }
        transactions.executeWithoutResult(status -> {
            GisIngestionBatch locked = jobs.lockBatch(id);
            if (locked != null && locked.getSealedAt() == null) {
                insertJobs(ready);
            }
        });
    }

    private List<Member> uploadMembers(BatchRequest manifest) {
        return manifest.files().stream()
                .map(file -> new Member(file.fileIndex(), file.fileName(), file.fileSize(), null, null, null, null))
                .toList();
    }

    public void sealWorkspace(GisIngestionBatch batch, List<Member> members, long skipped, String error) {
        seal(batch, members, Map.of(), skipped, error);
    }

    private void seal(
            GisIngestionBatch batch, List<Member> members, Map<Integer, Long> offsets, long skipped, String error) {
        if (batch.getSealedAt() != null) {
            publish(batch.getId());
            return;
        }
        List<GisIngestionJob> planned = planGroups(batch, members, offsets);
        String inputError = planned.isEmpty() && error == null ? "未发现可接入的文件组" : error;
        transactions.executeWithoutResult(status -> {
            GisIngestionBatch locked = jobs.lockBatch(batch.getId());
            if (locked == null || locked.getSealedAt() != null
                    || !Objects.equals(locked.getScanToken(), batch.getScanToken())) {
                return;
            }
            insertJobs(planned);
            jobs.seal(batch.getId(), inputError, skipped);
        });
        publish(batch.getId());
    }

    private void insertJobs(List<GisIngestionJob> planned) {
        boolean queued = false;
        for (GisIngestionJob job : planned) {
            if (jobs.insertJob(job) == 1 && "QUEUED".equals(job.getStatus())) {
                queued = true;
            }
        }
        if (queued) {
            events.publishEvent(new JobsQueued());
        }
    }

    private List<GisIngestionJob> planGroups(
            GisIngestionBatch batch, List<Member> members, Map<Integer, Long> offsets) {
        Map<String, List<Member>> groups = new LinkedHashMap<>();
        for (Member member : members) {
            String stem = FileGroupAssemblyService.stem(member.name());
            if (!isVector(batch) && "tab".equals(GisFileFormat.extension(member.name()))) {
                String reference = rasterTabReference(batch.getId(), member, offsets);
                if (reference != null) {
                    stem = FileGroupAssemblyService.stem(reference);
                }
            }
            groups.computeIfAbsent(directory(member) + "\n" + stem, key -> new ArrayList<>()).add(member);
        }
        List<GisIngestionJob> planned = new ArrayList<>(groups.size());
        Map<String, List<Member>> separated = new LinkedHashMap<>();
        groups.forEach((key, group) -> splitDisjointFormats(key, group, separated));
        separated.forEach((key, group) -> {
            String groupKey = UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
            GisIngestionJob job = newJob(batch, groupKey);
            job.setGroupName(group.stream()
                    .filter(member -> GisFileFormat.fromFileName(member.name()) != null)
                    .map(Member::name).findFirst().orElse(group.getFirst().name()));
            job.setMemberManifest(json.writeValueAsString(group));
            boolean missing = group.stream().anyMatch(member -> member.fileIndex() != null
                    && offsets.getOrDefault(member.fileIndex(), 0L) < member.size());
            if (missing) {
                job.setStatus("FAILED");
                job.setStage("RECEIVING");
                job.setErrorMessage("部分成员未完整接收");
            }
            planned.add(job);
        });
        return planned;
    }

    /** 同基本名但配套关系无交集时，按各自的入口格式独立入队。 */
    private void splitDisjointFormats(String key, List<Member> group, Map<String, List<Member>> output) {
        List<GisFileFormat> formats = group.stream()
                .map(member -> GisFileFormat.fromFileName(member.name()))
                .filter(Objects::nonNull).distinct().toList();
        if (formats.size() < 2 || formats.stream().anyMatch(f -> f == GisFileFormat.TAB || f == GisFileFormat.MIF)) {
            output.put(key, group);
            return;
        }
        Map<String, List<Member>> byFormat = new LinkedHashMap<>();
        for (Member member : group) {
            var candidates = formats.stream().filter(format -> format.acceptsMember(member.name())).toList();
            if (candidates.size() > 1) {
                output.put(key, group);
                return;
            }
            String format = candidates.isEmpty() ? "UNASSIGNED" : candidates.getFirst().name();
            byFormat.computeIfAbsent(key + "\n" + format, ignored -> new ArrayList<>()).add(member);
        }
        output.putAll(byFormat);
    }

    private String rasterTabReference(String batchId, Member member, Map<Integer, Long> offsets) {
        if (member.fileIndex() != null && offsets.getOrDefault(member.fileIndex(), 0L) < member.size()) {
            return null;
        }
        try {
            Path path = member.fileIndex() == null
                    ? workspace.resolve(member.workspaceCode(), member.relativePath())
                    : storage.stagedInput(batchId, member.fileIndex());
            try (var input = Files.newInputStream(path)) {
                return FileGroupAssemblyService.rasterTabReference(
                        new String(input.readNBytes(64 * 1024), StandardCharsets.ISO_8859_1));
            }
        } catch (IOException | RuntimeException ex) {
            log.debug("读取 TAB 文件组关联失败: batchId={}, file={}", batchId, member.name(), ex);
            return null;
        }
    }

    private String directory(Member member) {
        if (member.relativePath() == null) {
            return "";
        }
        int split = member.relativePath().lastIndexOf('/');
        return split < 0 ? "" : member.relativePath().substring(0, split);
    }

    public void enqueueReprocessing(GisFileGroup group) {
        if (jobs.countActiveGroup(group.getId(), group.getInputRevision()) != 0) {
            return;
        }
        GisDataSet target = requireDataSet(group.getDataSetId());
        String id = "reprocess_" + IdWorker.getId();
        open(id, "GIS_WORKSPACE_IMPORT", target, "文件组重处理：" + group.getName(), null, null);
        GisIngestionJob job = newJob(requireBatch(id), group.getId().toString());
        job.setGroupName(group.getName());
        job.setFileGroupId(group.getId());
        job.setInputRevision(group.getInputRevision());
        job.setStage("ASSEMBLED");
        insertJobs(List.of(job));
        jobs.seal(id, null, 0);
    }

    private GisIngestionJob newJob(GisIngestionBatch batch, String key) {
        GisIngestionJob job = new GisIngestionJob();
        job.setId(IdWorker.getId());
        job.setBatchId(batch.getId());
        job.setCategoryId(batch.getCategoryId());
        job.setGroupKey(key);
        job.setMemberManifest("[]");
        job.setStatus("QUEUED");
        job.setStage("QUEUED");
        return job;
    }

    public void publish(String id) {
        try {
            GisIngestionBatch batch = requireBatch(id);
            List<GisIngestionJob> entries = jobs.jobs(id);
            long succeeded = 0;
            long failed = 0;
            long skipped = 0;
            String error = batch.getInputError();
            for (GisIngestionJob entry : entries) {
                switch (entry.getStatus()) {
                    case "COMPLETED" -> succeeded++;
                    case "SKIPPED" -> skipped++;
                    case "FAILED" -> {
                        failed++;
                        if (error == null) {
                            error = entry.getErrorMessage();
                        }
                    }
                    default -> { }
                }
            }
            if (batch.getSealedAt() == null) {
                return;
            }
            progress.startIngestion(id, batch.getType(), batch.getTitle(), batch.getDataSetId(), entries.size(), null);
            ProgressSummary summary = new ProgressSummary(
                    entries.size(), succeeded, failed, skipped, ProgressUnit.FILE_GROUP);
            ProgressUpdate summaryUpdate = ProgressUpdate.summaryChanged(summary);
            ProgressUpdate skippedUpdate = ProgressUpdate.metric(
                    "SKIPPED_FILES", "盘点跳过文件", batch.getSkippedCount(), null, ProgressUnit.FILE);
            if (summary.processed() == summary.total()) {
                progress.sealIngestion(id, error, summaryUpdate, skippedUpdate);
            } else {
                progress.updateIngestion(id, summaryUpdate, skippedUpdate,
                        ProgressUpdate.stageChanged(ProgressStage.indeterminate("INGESTING", "正在处理文件组")));
            }
        } catch (RuntimeException ex) {
            log.warn("发布接入批次状态失败: batchId={}", id, ex);
        }
    }

    private boolean terminal(GisIngestionJob job) {
        return List.of("COMPLETED", "FAILED", "SKIPPED").contains(job.getStatus());
    }

    private boolean isVector(GisIngestionBatch batch) {
        return GisDataSetCategory.VECTOR.categoryId().equals(batch.getCategoryId());
    }

    private GisDataSet requireDataSet(Long id) {
        GisDataSet dataSet = dataSets.selectById(id);
        if (dataSet == null) {
            throw new IllegalArgumentException("数据集不存在或已删除");
        }
        return dataSet;
    }
}
