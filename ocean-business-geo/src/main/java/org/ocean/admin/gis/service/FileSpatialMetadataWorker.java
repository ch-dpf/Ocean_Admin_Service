package org.ocean.admin.gis.service;

import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.config.TaskExecutionConfig.IngestionCapacity;
import org.ocean.admin.gis.mapper.GisFileSpatialMetadataMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** 从数据库发现提取任务；空闲执行槽之外的任务继续保留在数据库中。 */
@Component
@Slf4j
public class FileSpatialMetadataWorker {
    private final GisFileSpatialMetadataMapper mapper;
    private final FileSpatialMetadataService service;
    private final Executor executor;
    private final IngestionCapacity capacity;
    private final Set<Long> dispatched = ConcurrentHashMap.newKeySet();

    public FileSpatialMetadataWorker(
            GisFileSpatialMetadataMapper mapper,
            FileSpatialMetadataService service,
            @Qualifier("metadataExecutor") Executor executor,
            IngestionCapacity capacity) {
        this.mapper = mapper;
        this.service = service;
        this.executor = executor;
        this.capacity = capacity;
    }

    @Scheduled(
            fixedDelayString = "${gis.metadata.poll-interval:5000}",
            initialDelayString = "${gis.metadata.initial-delay:5000}")
    public void scan() {
        service.expireIngestionWaiting();
        fillAvailableSlots();
    }

    @TransactionalEventListener(fallbackExecution = true)
    public void onMetadataReady(FileSpatialMetadataService.MetadataReady event) {
        for (Long fileId : event.fileIds()) {
            if (!submit(fileId)) {
                break;
            }
        }
    }

    private void fillAvailableSlots() {
        int available = capacity.availableMetadataSlots();
        if (available == 0) {
            return;
        }
        // 已交给本机线程但尚未完成数据库领取的待办可能仍出现在查询结果里。
        for (Long fileId : mapper.selectCandidates(available + dispatched.size())) {
            if (!submit(fileId)) {
                break;
            }
        }
    }

    private boolean submit(Long fileId) {
        if (!dispatched.add(fileId)) {
            return true;
        }
        var permit = capacity.tryAcquireMetadata();
        if (permit == null) {
            dispatched.remove(fileId);
            return false;
        }
        try {
            executor.execute(() -> extract(fileId, permit));
            return true;
        } catch (RejectedExecutionException ex) {
            dispatched.remove(fileId);
            permit.close();
            return false;
        }
    }

    private void extract(Long fileId, IngestionCapacity.Permit permit) {
        try (permit) {
            service.extract(fileId);
        } catch (RuntimeException ex) {
            log.error("空间元数据任务执行异常: fileId={}", fileId, ex);
            return;
        } finally {
            dispatched.remove(fileId);
        }
        try {
            fillAvailableSlots();
        } catch (RuntimeException ex) {
            log.warn("解析待办补位失败，等待下一次轮询", ex);
        }
    }
}
