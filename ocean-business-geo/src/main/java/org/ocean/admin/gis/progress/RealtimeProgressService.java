package org.ocean.admin.gis.progress;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.dto.TaskStatus;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.service.FileSpatialMetadataService;
import org.ocean.admin.kernel.realtime.EventMessage;
import org.ocean.admin.kernel.realtime.RealtimeEventPublisher;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import static org.ocean.admin.gis.progress.ProgressSnapshot.*;

/** 共享进度快照，统一用于消息推送和补查；不保存接入文件清单。 */
@Service
@Slf4j
public class RealtimeProgressService {
    private static final String PROGRESS_PREFIX = "ocean-admin:gis:progress:";
    private static final Duration RETENTION = Duration.ofMinutes(30);
    private static final Duration ACTIVE_RETENTION = Duration.ofHours(6);
    private static final DefaultRedisScript<Long> CAS = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3]); return 1
            """, Long.class);
    private final Map<String, PendingIngestion> pendingIngestion = new ConcurrentHashMap<>();
    private final Map<Long, FileSpatialMetadataService.MetadataWork> metadataWork = new ConcurrentHashMap<>();
    private final Set<Long> metadataOutcomes = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService ingestionPublisher = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("geo-ingestion-progress").factory());
    private final ProgressSnapshotProvider provider;
    private final RealtimeEventPublisher publisher;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private volatile long redisRetryAfter;

    public RealtimeProgressService(ProgressSnapshotProvider provider,
            @Qualifier("gisRealtimeSsePublisher") RealtimeEventPublisher publisher,
            @Qualifier("progressRedisTemplate") StringRedisTemplate redis, ObjectMapper json) {
        this.provider = provider;
        this.publisher = publisher;
        this.redis = redis;
        this.json = json;
    }

    public Handle create(String id, String correlation, String title, long total, String type, ProgressUnit unit) {
        return create(id, correlation, title, total, type, unit, null);
    }

    public Handle create(String id, String correlation, String title, long total, String type,
            ProgressUnit unit, Resource resource) {
        validateId(id);
        ProgressSnapshot existing = get(id);
        if (existing != null && ("GIS_UPLOAD".equals(type) || "GIS_WORKSPACE_IMPORT".equals(type))) return existing.handle();
        ProgressSnapshot snapshot = provider.rebuild(id);
        if (snapshot == null) {
            if (!Set.of("GIS_UPLOAD", "GIS_WORKSPACE_IMPORT").contains(type))
                throw new IllegalStateException("业务记录不存在，无法创建进度: " + id);
            snapshot = new ProgressSnapshot(id, correlation, type, null, title, TaskStatus.QUEUED,
                    Overall.of(null), ProgressStage.indeterminate("QUEUED", "已受理"), List.of(), List.of(),
                    new ProgressSummary(total, 0, 0, unit),
                    resource == null ? new Resource("INGESTION", id, "/api/gis/progress/" + id) : resource,
                    null, LocalDateTime.now(), null, new Revision(1, 0));
        }
        if (System.nanoTime() < redisRetryAfter && durable(id)) return snapshot.handle();
        boolean created = true;
        try {
            if (existing == null) {
                created = Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(PROGRESS_PREFIX + id, json.writeValueAsString(snapshot), ACTIVE_RETENTION));
            } else redis.opsForValue().set(PROGRESS_PREFIX + id, json.writeValueAsString(snapshot), ACTIVE_RETENTION);
        } catch (DataAccessException ex) {
            unavailable(id, ex);
            return snapshot.handle();
        }
        if (!created) return query(id).handle();
        publish(snapshot, "gis.progress.created");
        return snapshot.handle();
    }

    public ProgressSnapshot get(String id) {
        ProgressSnapshot snapshot = getCached(id);
        if (snapshot == null && System.nanoTime() < redisRetryAfter && durable(id)) return databaseSnapshot(id);
        return snapshot;
    }

    /** 列表和详情只读取实时缓存；缓存缺失或不可用时不重建、不访问数据库。 */
    public ProgressSnapshot getCached(String id) {
        if (System.nanoTime() < redisRetryAfter && durable(id)) return null;
        String value;
        try {
            value = redis.opsForValue().get(PROGRESS_PREFIX + id);
        } catch (DataAccessException ex) {
            unavailable(id, ex);
            return null;
        }
        return value == null ? null : json.readValue(value, ProgressSnapshot.class);
    }

    public ProgressSnapshot query(String id) {
        validateId(id);
        ProgressSnapshot snapshot = get(id);
        if (snapshot != null) {
            if (durable(id)) {
                ProgressSnapshot authoritative = provider.load(id);
                if (authoritative != null && authoritative.revision().epoch() > snapshot.revision().epoch()) {
                    ProgressSnapshot repaired = change(id, old ->
                            old.revision().epoch() < authoritative.revision().epoch() ? authoritative : old);
                    return repaired == null ? authoritative : repaired;
                }
                if (authoritative != null && authoritative.status().isTerminal()
                        && !snapshot.status().isTerminal()
                        && authoritative.revision().epoch() == snapshot.revision().epoch()) {
                    ProgressSnapshot finished = finish(snapshot.handle(), authoritative.status(), authoritative.error() == null
                            ? "业务处理结束" : authoritative.error().message());
                    return finished == null ? authoritative : finished;
                }
            }
            return snapshot;
        }
        snapshot = provider.rebuild(id);
        if (snapshot == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "进度已过期，请查询文件接入结果");
        try {
            redis.opsForValue().setIfAbsent(PROGRESS_PREFIX + id, json.writeValueAsString(snapshot),
                    snapshot.status().isTerminal() ? RETENTION : ACTIVE_RETENTION);
        } catch (DataAccessException ex) {
            unavailable(id, ex);
            return snapshot;
        }
        return get(id);
    }

    public Handle handle(String id) { return query(id).handle(); }


    private ProgressSnapshot change(String id, UnaryOperator<ProgressSnapshot> update) {
        if (System.nanoTime() < redisRetryAfter && durable(id)) return null;
        for (int attempt = 0; attempt < 100; attempt++) {
            String before;
            try {
                before = redis.opsForValue().get(PROGRESS_PREFIX + id);
            } catch (DataAccessException ex) {
                unavailable(id, ex);
                return null;
            }
            if (before == null) return null;
            ProgressSnapshot old = json.readValue(before, ProgressSnapshot.class);
            ProgressSnapshot next = update.apply(old);
            if (old == next) return old;
            long ttl = (next.status().isTerminal() ? RETENTION : ACTIVE_RETENTION).toMillis();
            Long changed;
            try {
                changed = redis.execute(CAS, List.of(PROGRESS_PREFIX + id), before,
                        json.writeValueAsString(next), Long.toString(ttl));
            } catch (DataAccessException ex) {
                unavailable(id, ex);
                return null;
            }
            if (Long.valueOf(1).equals(changed)) {
                publish(next, next.status().isTerminal() ? "gis.progress.finished" : "gis.progress.updated");
                return next;
            }
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT, "进度更新冲突，请重试");
    }

    public void update(Handle handle, ProgressUpdate... updates) {
        if (updates == null || updates.length == 0) return;
        change(handle.progressId(), old -> {
            if (old.status().isTerminal() || old.revision().epoch() != handle.epoch()) return old;
            ProgressStage stage = old.stage();
            Integer percent = old.overall().percent();
            ProgressSummary summary = old.summary();
            Map<String, Metric> metrics = new LinkedHashMap<>();
            old.metrics().forEach(metric -> metrics.put(metric.code(), metric));
            for (ProgressUpdate update : updates) {
                if (update instanceof ProgressUpdate.StageChanged value) stage = normalizeStage(value.stage());
                else if (update instanceof ProgressUpdate.OverallProgressChanged value) percent = value.percent();
                else if (update instanceof ProgressUpdate.ResultChanged value) summary = summary.withCounts(value.succeeded(), value.failed());
                else if (update instanceof ProgressUpdate.SummaryChanged value) summary = value.summary();
                else if (update instanceof ProgressUpdate.MetricChanged value) metrics.put(value.metric().code(), value.metric());
            }
            if (old.status() == TaskStatus.RUNNING && stage.equals(old.stage())
                    && Objects.equals(percent, old.overall().percent()) && summary.equals(old.summary())
                    && List.copyOf(metrics.values()).equals(old.metrics())) return old;
            return new ProgressSnapshot(old.progressId(), old.correlationId(), old.type(), old.category(), old.title(),
                    TaskStatus.RUNNING, Overall.of(percent), stage, List.copyOf(metrics.values()), old.activeFiles(), summary,
                    old.resource(), old.error(), old.startedAt(), null, nextRevision(old));
        });
    }

    public ProgressSnapshot finish(Handle handle, TaskStatus status, String message) {
        if (!status.isTerminal()) throw new IllegalArgumentException("结束进度必须指定终态");
        // 中途通知可能丢失，处理/归档的最终计数必须取自已经提交的业务记录。
        ProgressSnapshot authoritative = durable(handle.progressId()) ? provider.load(handle.progressId()) : null;
        return change(handle.progressId(), old -> {
            if (authoritative != null && authoritative.status().isTerminal()
                    && authoritative.revision().epoch() > old.revision().epoch()) return authoritative;
            if (old.status().isTerminal() || old.revision().epoch() != handle.epoch()) return old;
            ProgressSummary summary = authoritative != null && authoritative.status() == status
                    && authoritative.revision().epoch() == handle.epoch() ? authoritative.summary() : old.summary();
            if (status != TaskStatus.FAILED && summary.processed() != summary.total())
                throw new IllegalStateException("仍有未处理项，不能结束进度");
            return new ProgressSnapshot(old.progressId(), old.correlationId(), old.type(), old.category(), old.title(), status,
                    Overall.of(summary.processed() == summary.total() ? Integer.valueOf(100) : old.overall().percent()),
                    ProgressStage.indeterminate(status.name(), message), old.metrics(), List.of(), summary, old.resource(),
                    status == TaskStatus.COMPLETED ? null : new ErrorInfo("BUSINESS_FAILURE", message),
                    old.startedAt(), LocalDateTime.now(), nextRevision(old));
        });
    }

    /** 接入线程只投递观察值；读取数据库、更新快照及 SSE 推送由独立调度完成。 */
    public void startIngestion(String id, String type, String title, Long dataSetId, long fileCount, Long totalBytes) {
        offerIngestion(id, pending -> {
            pending.start = new IngestionStart(type, title, dataSetId, fileCount);
            if (totalBytes != null) {
                pending.put(ProgressUpdate.metric("CONFIRMED_BYTES", "确认落盘字节", 0, totalBytes, ProgressUnit.BYTE));
                pending.put(ProgressUpdate.stageChanged(ProgressStage.indeterminate("UPLOADING", "正在接收文件")));
            }
        });
    }

    public void observeUploadBytes(String id, long totalBytes, LongSupplier confirmedBytes) {
        offerIngestion(id, pending -> pending.uploadBytes = new UploadBytes(totalBytes, confirmedBytes));
    }

    public void updateIngestion(String id, ProgressUpdate... updates) {
        offerIngestion(id, pending -> {
            for (ProgressUpdate update : updates) pending.put(update);
        });
    }

    public void reportIngestionFile(String id, String fileKey, String fileName, ProgressStage stage) {
        offerIngestion(id, pending -> {
            if (stage == null) pending.active.put(fileKey, null);
            else pending.active.put(fileKey, new FileWork(fileKey, fileName, stage, TaskStatus.RUNNING, 0));
        });
    }

    public void sealIngestion(String id, String error) {
        offerIngestion(id, pending -> {
            pending.sealed = true;
            pending.error = error;
            pending.refresh = true;
        });
    }

    private void refreshIngestion(String id) {
        if (id != null) offerIngestion(id, pending -> pending.refresh = true);
    }

    private void offerIngestion(String id, java.util.function.Consumer<PendingIngestion> observation) {
        pendingIngestion.compute(id, (key, current) -> {
            PendingIngestion pending = current == null ? new PendingIngestion() : current;
            observation.accept(pending);
            return pending;
        });
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onMetadataProgress(FileSpatialMetadataService.MetadataProgress event) {
        metadataOutcomes.addAll(event.fileIds());
    }

    @EventListener
    public void onMetadataWork(FileSpatialMetadataService.MetadataWork event) {
        metadataWork.merge(event.fileId(), event, (old, next) -> old.version() > next.version() ? old : next);
    }

    @PostConstruct
    void startIngestionPublisher() {
        ingestionPublisher.scheduleWithFixedDelay(this::publishIngestionObservations, 0, 500, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void stopIngestionPublisher() {
        ingestionPublisher.shutdownNow();
    }

    private void publishIngestionObservations() {
        try {
            collectMetadataObservations();
        } catch (RuntimeException ex) {
            log.warn("读取文件组进度失败: {}", ex.getMessage());
        }
        for (String id : pendingIngestion.keySet()) {
            PendingIngestion pending = pendingIngestion.remove(id);
            if (pending == null) continue;
            try {
                if (pending.start != null) {
                    IngestionStart start = pending.start;
                    create(id, null, start.title(), start.fileCount(), start.type(), ProgressUnit.FILE,
                            new Resource("DATA_SET", start.dataSetId().toString(), "/api/gis/dataSet/" + start.dataSetId()));
                }
                if (pending.uploadBytes != null && !pending.sealed) {
                    UploadBytes bytes = pending.uploadBytes;
                    long confirmed = bytes.confirmed().getAsLong();
                    pending.put(ProgressUpdate.metric("CONFIRMED_BYTES", "确认落盘字节",
                            confirmed, bytes.total(), ProgressUnit.BYTE));
                }
                if (change(id, old -> projectIngestion(old, pending)) != null) continue;
            } catch (RuntimeException ex) {
                log.warn("发布接入进度失败: progressId={}, cause={}", id, ex.getMessage());
            }
            // 初始化和文件进度可来自不同实例，允许快照稍后出现。
            if (System.nanoTime() - pending.createdAt < Duration.ofMinutes(2).toNanos()) {
                pendingIngestion.merge(id, pending, (newer, retry) -> retry.followedBy(newer));
            }
        }
    }

    private void collectMetadataObservations() {
        List<Long> outcomes = List.copyOf(metadataOutcomes);
        if (!outcomes.isEmpty()) {
            metadataOutcomes.removeAll(outcomes);
            try {
                for (String id : provider.ingestionIds(outcomes)) refreshIngestion(id);
            } catch (RuntimeException ex) {
                metadataOutcomes.addAll(outcomes);
                throw ex;
            }
        }
        metadataWork.forEach((fileId, event) -> {
            if (!metadataWork.remove(fileId, event)) return;
            GisFileMeta file = provider.ingestionFile(fileId);
            if (file == null || file.getIngestProgressId() == null || !"RUNNING".equals(file.getMetadataStatus())
                    || !Objects.equals(event.version(), file.getMetadataVersion())) return;
            FileWork work = new FileWork(fileId.toString(), file.getOriginalName(), event.stage(), TaskStatus.RUNNING, event.version());
            offerIngestion(file.getIngestProgressId(), pending -> pending.active.put(work.fileId(), work));
        });
    }

    private ProgressSnapshot projectIngestion(ProgressSnapshot old, PendingIngestion pending) {
        if (old.status().isTerminal()) return old;
        Map<String, Metric> metrics = new LinkedHashMap<>();
        for (Metric metric : old.metrics()) metrics.put(metric.code(), metric);
        Map<String, FileWork> active = new LinkedHashMap<>();
        old.activeFiles().forEach(work -> active.put(work.fileId(), work));
        ProgressStage stage = old.stage();
        ProgressSummary summary = old.summary();
        for (ProgressUpdate update : pending.updates.values()) {
            if (update instanceof ProgressUpdate.StageChanged value) stage = normalizeStage(value.stage());
            else if (update instanceof ProgressUpdate.SummaryChanged value)
                summary = new ProgressSummary(Math.max(summary.total(), value.summary().total()),
                        summary.succeeded(), summary.failed(), summary.skipped(), summary.unit());
            else if (update instanceof ProgressUpdate.MetricChanged value)
                metrics.merge(value.metric().code(), value.metric(), RealtimeProgressService::laterIngestionMetric);
        }
        pending.active.forEach((key, work) -> {
            if (work == null) active.remove(key);
            else if (!active.containsKey(key) || active.get(key).runVersion() <= work.runVersion()) active.put(key, work);
        });
        ErrorInfo error = old.error();
        if (pending.sealed) {
            metrics.put("INGESTION_SEALED", new Metric("INGESTION_SEALED", "接入输入已收口", 1, 1L, ProgressUnit.OPERATION));
            if (pending.error != null) error = new ErrorInfo("INGESTION_FAILED", pending.error);
        }
        boolean sealed = metrics.containsKey("INGESTION_SEALED");
        boolean done = false;
        if (pending.refresh || pending.sealed) {
            var observed = provider.ingestionProgress(old.progressId(), summary.total(), metrics);
            metrics = observed.metrics();
            summary = observed.summary();
            active.values().removeIf(work -> work.runVersion() > 0 && !provider.isExtracting(work.fileId()));
            done = sealed && !observed.pending() && (summary.processed() == summary.total() || error != null);
        }
        TaskStatus status = TaskStatus.RUNNING;
        if (done) {
            status = summary.failed() == 0 && error == null ? TaskStatus.COMPLETED
                    : summary.succeeded() == 0 ? TaskStatus.FAILED : TaskStatus.PARTIAL_FAILED;
            stage = ProgressStage.indeterminate(status.name(), "接入结束");
            active.clear();
        } else if (sealed) {
            stage = ProgressStage.indeterminate("EXTRACTING_METADATA", "接收登记结束，正在解析文件组");
        }
        if (done && error == null && summary.failed() > 0)
            error = new ErrorInfo("INGESTION_FAILED", "部分或全部文件接入失败，请查看文件组结果");
        Metric resolved = resolvedIngestionBytes(metrics);
        Integer percent = null;
        if (resolved != null) {
            metrics.put(resolved.code(), resolved);
            percent = (int) (100d * resolved.value() / resolved.total());
        }
        List<Metric> currentMetrics = List.copyOf(metrics.values());
        List<FileWork> currentWork = List.copyOf(active.values());
        if (status == old.status() && stage.equals(old.stage()) && summary.equals(old.summary())
                && currentMetrics.equals(old.metrics()) && currentWork.equals(old.activeFiles())
                && Objects.equals(percent, old.overall().percent()) && Objects.equals(error, old.error())) return old;
        return new ProgressSnapshot(old.progressId(), old.correlationId(), old.type(), old.category(), old.title(),
                status, Overall.of(percent), stage, currentMetrics, currentWork, summary, old.resource(), error,
                old.startedAt(), done ? LocalDateTime.now() : null, nextRevision(old));
    }

    private static Metric laterIngestionMetric(Metric previous, Metric incoming) {
        long value = Math.max(previous.value(), incoming.value());
        Long total = incoming.total() != null ? incoming.total() : previous.total();
        if (total != null && total < value) total = value;
        return new Metric(incoming.code(), incoming.name(), value, total, incoming.unit());
    }

    /** 每个文件只按清单大小计一次，已接入、失败或跳过都表示已有处理结果。 */
    private static Metric resolvedIngestionBytes(Map<String, Metric> metrics) {
        Metric received = metrics.get("CONFIRMED_BYTES");
        Metric discovered = metrics.get("DISCOVERED_BYTES");
        Long total = received != null ? received.total() : discovered == null ? null : discovered.total();
        if (total == null || total == 0) return null;
        long resolved = Math.min(total, metricValue(metrics, "SETTLED_BYTES"));
        resolved += Math.min(total - resolved, metricValue(metrics, "SKIPPED_BYTES"));
        resolved += Math.min(total - resolved, metricValue(metrics, "INPUT_FAILED_BYTES"));
        return new Metric("RESOLVED_BYTES", "已有接入结果的字节", resolved, total, ProgressUnit.BYTE);
    }

    private static long metricValue(Map<String, Metric> metrics, String code) {
        Metric metric = metrics.get(code);
        return metric == null ? 0L : metric.value();
    }

    private record IngestionStart(String type, String title, Long dataSetId, long fileCount) { }

    private record UploadBytes(long total, LongSupplier confirmed) { }

    private static final class PendingIngestion {
        final long createdAt = System.nanoTime();
        final Map<String, ProgressUpdate> updates = new LinkedHashMap<>();
        final Map<String, FileWork> active = new LinkedHashMap<>();
        IngestionStart start;
        UploadBytes uploadBytes;
        boolean sealed;
        boolean refresh;
        String error;

        void put(ProgressUpdate update) {
            if (update instanceof ProgressUpdate.MetricChanged metric) {
                updates.merge(metric.metric().code(), metric, (old, next) -> new ProgressUpdate.MetricChanged(
                        laterIngestionMetric(((ProgressUpdate.MetricChanged) old).metric(), metric.metric())));
            } else {
                updates.put(update.getClass().getName(), update);
            }
        }

        PendingIngestion followedBy(PendingIngestion newer) {
            newer.updates.values().forEach(this::put);
            active.putAll(newer.active);
            if (newer.start != null) start = newer.start;
            if (newer.uploadBytes != null) uploadBytes = newer.uploadBytes;
            if (newer.sealed) {
                sealed = true;
                error = newer.error;
            }
            refresh |= newer.refresh;
            return this;
        }
    }

    private ProgressStage normalizeStage(ProgressStage stage) {
        return new ProgressStage(stage.code().toUpperCase(Locale.ROOT), stage.message(),
                stage.completed(), stage.total(), stage.unit());
    }

    private Revision nextRevision(ProgressSnapshot snapshot) { return new Revision(snapshot.revision().epoch(), snapshot.revision().sequence() + 1); }
    private boolean durable(String id) {
        return id.startsWith("imagery_") || id.startsWith("terrain_") || id.startsWith("vector_") || id.startsWith("archive_");
    }

    private ProgressSnapshot databaseSnapshot(String id) {
        ProgressSnapshot snapshot = provider.load(id);
        // 终态补查需要推进持久化版本，否则序号0会被客户端已有的中间进度覆盖。
        // 运行中的任务只读取，不改变执行线程持有的版本。
        return snapshot != null && snapshot.status().isTerminal() ? provider.rebuild(id) : snapshot;
    }

    /** 仅隔离有数据库权威记录的通知故障；上传状态和执行租约仍要求Redis成功。 */
    private void unavailable(String id, DataAccessException ex) {
        if (!durable(id)) throw ex;
        long now = System.nanoTime();
        if (now >= redisRetryAfter) log.warn("Redis进度读写失败，暂停投影5秒；任务继续执行，补查使用数据库: progressId={}, cause={}",
                id, ex.getClass().getSimpleName());
        redisRetryAfter = now + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    }
    private void publish(ProgressSnapshot snapshot, String type) {
        try {
            publisher.publish(EventMessage.create(type, "ocean.gis", "progress/" + snapshot.progressId(), snapshot.correlationId(), snapshot));
        } catch (RuntimeException ex) {
            log.warn("进度事件推送失败: progressId={}, cause={}", snapshot.progressId(), ex.getMessage());
        }
    }
    private void validateId(String id) {
        if (id == null || !id.matches("[a-z]+_[A-Za-z0-9_-]{8,100}"))
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "进度编号无效");
    }
}
