package org.ocean.admin.gis.service;

import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.config.TaskExecutionConfig.IngestionCapacity;
import org.ocean.admin.gis.config.TaskExecutionConfig.IngestionCapacityReleased;
import org.ocean.admin.gis.config.TaskExecutionConfig.IngestionWakeup;
import org.ocean.admin.gis.entity.GisIngestionJob;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** 按当前额度调度持久化的文件组任务。 */
@Component
@Slf4j
public class IngestionJobWorker {
    private final IngestionJobService jobs;
    private final IngestionCapacity capacity;
    private final Executor executor;
    private final IngestionWakeup dispatchWakeup;
    private final Set<Long> dispatched = ConcurrentHashMap.newKeySet();
    private boolean vectorFirst = true;

    public IngestionJobWorker(
            IngestionJobService jobs,
            IngestionCapacity capacity,
            @Qualifier("ingestionExecutor") Executor executor) {
        this.jobs = jobs;
        this.capacity = capacity;
        this.executor = executor;
        this.dispatchWakeup = new IngestionWakeup(executor, this::dispatch);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void recover() {
        dispatchWakeup.request();
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void jobsQueued(IngestionBatchService.JobsQueued event) {
        dispatchWakeup.request();
    }

    @EventListener
    public void capacityReleased(IngestionCapacityReleased event) {
        if (event.groups()) {
            dispatchWakeup.request();
        }
    }

    private void dispatch() {
        try {
            boolean first = dispatchType(vectorFirst);
            boolean second = dispatchType(!vectorFirst);
            if (first || second) {
                vectorFirst = !vectorFirst;
            }
        } catch (RuntimeException ex) {
            log.warn("接入任务派发失败，任务保留在数据库", ex);
        }
    }

    private boolean dispatchType(boolean vector) {
        boolean submitted = false;
        for (GisIngestionJob candidate : jobs.candidates(vector)) {
            Long id = candidate.getId();
            if (!dispatched.add(id)) {
                continue;
            }
            var permit = capacity.tryAcquireGroup(vector);
            if (permit == null) {
                dispatched.remove(id);
                return submitted;
            }
            try {
                executor.execute(() -> execute(id, permit));
                submitted = true;
            } catch (RejectedExecutionException ex) {
                dispatched.remove(id);
                permit.close();
                return submitted;
            }
        }
        return submitted;
    }

    private void execute(Long id, IngestionCapacity.Permit permit) {
        boolean dispatchedNormally = false;
        try (permit) {
            GisIngestionJob job = jobs.claim(id);
            if (job != null) {
                jobs.execute(job);
            }
            dispatchedNormally = true;
        } catch (RuntimeException ex) {
            log.warn("接入任务等待恢复: jobId={}", id, ex);
        } finally {
            dispatched.remove(id);
            if (dispatchedNormally) {
                dispatchWakeup.request();
            }
        }
    }
}
