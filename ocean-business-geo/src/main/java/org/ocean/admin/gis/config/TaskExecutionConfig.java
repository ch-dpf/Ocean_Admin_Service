package org.ocean.admin.gis.config;

import com.sun.management.OperatingSystemMXBean;
import com.zaxxer.hikari.HikariDataSource;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.processing.config.GisProcessingProperties;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.util.unit.DataSize;

import javax.sql.DataSource;
import java.lang.management.ManagementFactory;
import java.util.Locale;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 基于JVM可见的CPU和内存资源配额
 * 服务启动时确定GEO后台任务并发数
 */
@Slf4j
@EnableAsync
@EnableScheduling
@Configuration
public class TaskExecutionConfig {

    /** 二进制 GiB，内存预算单位。 */
    private static final long GIB = 1024L * 1024 * 1024;

    private final OperatingSystemMXBean system =
            ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);

    /** 启动时确定上限，接入期间按实际压力调节可用额度。 */
    private final ExecutorSizing sizing;

    private final int ioThreads;
    private final int ingestionThreads;

    public TaskExecutionConfig() {
        int processors = Runtime.getRuntime().availableProcessors();
        long totalMemory = system == null ? -1 : system.getTotalMemorySize();
        long maxHeap = Runtime.getRuntime().maxMemory();
        this.sizing = calculateSizing(processors, totalMemory, maxHeap);
        this.ioThreads = boundedThreads(processors / 2, 4);
        this.ingestionThreads = boundedThreads(processors, 8);

        log.info(
                "GEO 信息线程池自动配置：可用处理器数={}，环境总内存={} GB，"
                        + "JVM最大堆内存={} GB，矢量并发上限={}，通用任务线程数={}，归档线程数={}",
                processors,
                formatGigabytes(totalMemory),
                formatGigabytes(maxHeap),
                sizing.vectorThreads(),
                sizing.taskThreads(),
                sizing.archiveThreads());
        if (totalMemory <= 0) {
            log.warn("未能读取运行环境总内存，归档任务并发数限制为 1");
        }
    }

    /** 将字节数格式化为 GB，保留两位小数。 */
    private static String formatGigabytes(long bytes) {
        return String.format(Locale.ROOT, "%.2f", bytes / 1_000_000_000.0);
    }

    /** 每个已领取的文件组在此执行核验、登记及产品生成。 */
    @Bean("ingestionExecutor")
    public ThreadPoolTaskExecutor ingestionExecutor() {
        return createExecutor("geo-ingestion-", ingestionThreads, ingestionThreads);
    }

    @Bean("workspaceImportExecutor")
    public ThreadPoolTaskExecutor workspaceImportExecutor() {
        return createExecutor("geo-workspace-import-", sizing.taskThreads(), 100);
    }

    @Bean
    public IngestionCapacity ingestionCapacity(
            GisProcessingProperties properties, ObjectProvider<DataSource> dataSources,
            ApplicationEventPublisher events) {
        long gdalHeap =
                DataSize.parse(properties.getGdalWorkerMaxHeap().toUpperCase(Locale.ROOT) + "B")
                        .toBytes();
        return new IngestionCapacity(
                system,
                dataSources.getIfUnique(),
                ioThreads,
                sizing.vectorThreads(),
                ingestionThreads,
                gdalHeap,
                events);
    }

    /** GEO 通用后台任务使用的执行器，通过有界队列控制待执行任务数量。 */
    @Bean("taskExecutor")
    public ThreadPoolTaskExecutor taskExecutor() {
        return createExecutor("geo-task-", sizing.taskThreads(), 100);
    }

    /** GEO 归档任务使用的执行器，以独立小线程池避免磁盘密集操作阻塞切片处理。 */
    @Bean("archiveExecutor")
    public ThreadPoolTaskExecutor archiveExecutor() {
        return createExecutor("geo-archive-", sizing.archiveThreads(), 20);
    }

    /** 静态矢量批量切片单独串行执行，队列满时沿用任务失败处理。 */
    @Bean("vectorTileExecutor")
    public ThreadPoolTaskExecutor vectorTileExecutor() {
        return createExecutor("vector-build-", 1, 4);
    }

    /** 创建线程池执行器 */
    private ThreadPoolTaskExecutor createExecutor(
            String threadNamePrefix, int threads, int queueCapacity) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(threads);
        executor.setMaxPoolSize(threads);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix(threadNamePrefix);
        return executor;
    }

    /**
     * 根据 JVM 资源预算估算 GEO 任务线程池规格。
     */
    static ExecutorSizing calculateSizing(int processors, long totalMemory, long maxHeap) {
        int availableProcessors = Math.max(1, processors);
        long environmentMemory = Math.max(0, totalMemory);
        long jvmHeap = Math.max(0, maxHeap);

        int vectorThreads =
                boundedThreads(Math.min(availableProcessors / 4, jvmHeap / (2 * GIB)), 4);
        int taskThreads = boundedThreads(Math.min(availableProcessors / 4, jvmHeap / (4 * GIB)), 4);
        int archiveThreads =
                boundedThreads(
                        Math.min(availableProcessors / 8, environmentMemory / (16 * GIB)), 2);

        return new ExecutorSizing(vectorThreads, taskThreads, archiveThreads);
    }

    /** 限制线程数在 1 到最大值之间。 */
    private static int boundedThreads(long candidate, int maximum) {
        return (int) Math.max(1, Math.min(candidate, maximum));
    }

    /** 线程池规格 */
    record ExecutorSizing(int vectorThreads, int taskThreads, int archiveThreads) {}

    /** 合并输入提交与许可释放等事件，在现有线程池中串行派发。 */
    public static final class IngestionWakeup {
        private final Executor executor;
        private final Runnable action;
        private boolean requested;
        private boolean running;

        public IngestionWakeup(Executor executor, Runnable action) {
            this.executor = executor;
            this.action = action;
        }

        public synchronized void request() {
            requested = true;
            if (!running) {
                submit();
            }
        }

        private void submit() {
            running = true;
            try {
                executor.execute(this::run);
            } catch (RejectedExecutionException ex) {
                running = false;
                log.debug("接入执行器拒绝派发，本次待办仍保留在数据库", ex);
            }
        }

        private void run() {
            synchronized (this) {
                requested = false;
            }
            try {
                action.run();
            } finally {
                synchronized (this) {
                    running = false;
                    if (requested) {
                        submit();
                    }
                }
            }
        }
    }

    /** 有等待中的接入操作时，执行许可释放后唤醒相应入口。 */
    public record IngestionCapacityReleased(boolean groups, boolean workspaces) {}

    /** 每实例的接入额度。降低额度时，已经入场的任务可以正常结束。 */
    public static final class IngestionCapacity {
        private static final long MEMORY_RESERVE = GIB / 2;
        private static final long MAX_STORAGE_LATENCY = TimeUnit.MILLISECONDS.toNanos(250);
        private static final long STORAGE_SAMPLE_RETENTION = TimeUnit.SECONDS.toNanos(8);
        private static final long SAMPLE_INTERVAL = TimeUnit.SECONDS.toNanos(2);

        private final OperatingSystemMXBean system;
        private final DataSource dataSource;
        private final long gdalHeap;
        private final ApplicationEventPublisher events;
        private final StageLimit upload;
        private final StageLimit workspace;
        private final StageLimit raster;
        private final StageLimit vector;
        private final StageLimit total;
        private long storageLatency;
        private long storageSampleAt;
        private long lastAdjustmentAt;
        private boolean groupsWaiting;
        private boolean workspacesWaiting;

        IngestionCapacity(
                OperatingSystemMXBean system,
                DataSource dataSource,
                int ioMaximum,
                int vectorMaximum,
                int totalMaximum,
                long gdalHeap,
                ApplicationEventPublisher events) {
            this.system = system;
            this.dataSource = dataSource;
            this.gdalHeap = gdalHeap;
            this.events = events;
            this.upload = new StageLimit(ioMaximum, 1);
            this.workspace = new StageLimit(ioMaximum, 1);
            this.raster = new StageLimit(totalMaximum, totalMaximum);
            this.vector = new StageLimit(vectorMaximum, 1);
            this.total = new StageLimit(totalMaximum, Math.min(totalMaximum, 3));
        }

        public synchronized int uploadParallelism() {
            return Math.min(upload.limit, total.limit);
        }

        /** 分片在读取请求体前等待上传和共享额度，获准后由原请求继续接收。 */
        public synchronized Permit acquireUpload() throws InterruptedException {
            Permit permit = tryAcquire(upload);
            while (permit == null) {
                wait();
                permit = tryAcquire(upload);
            }
            return permit;
        }

        public synchronized Permit tryAcquireWorkspaceScan() {
            Permit permit = tryAcquire(workspace);
            workspacesWaiting |= permit == null;
            return permit;
        }

        public synchronized Permit tryAcquireGroup(boolean isVector) {
            adjustIfDue();
            if (isVector && vector.running >= Math.max(1, total.limit - 1)) {
                vector.waiting = true;
                total.waiting = true;
                groupsWaiting = true;
                return null;
            }
            Permit permit = tryAcquire(isVector ? vector : raster);
            groupsWaiting |= permit == null;
            return permit;
        }

        /** 只记录实际存储操作耗时，避免把网络接收和校验耗时当作磁盘延迟。 */
        public synchronized void recordStorageLatency(long nanos) {
            if (nanos <= 0) {
                return;
            }
            long now = System.nanoTime();
            storageLatency =
                    now - storageSampleAt > STORAGE_SAMPLE_RETENTION || storageSampleAt == 0
                            ? nanos
                            : storageLatency + (nanos - storageLatency) / 4;
            storageSampleAt = now;
        }

        private void adjustIfDue() {
            long now = System.nanoTime();
            if (lastAdjustmentAt != 0 && now - lastAdjustmentAt < SAMPLE_INTERVAL) {
                return;
            }
            lastAdjustmentAt = now;
            Runtime runtime = Runtime.getRuntime();
            long heapUsed = runtime.totalMemory() - runtime.freeMemory();
            double heapLoad = (double) heapUsed / runtime.maxMemory();
            double cpuLoad = system == null ? -1 : system.getCpuLoad();
            long freeMemory = system == null ? -1 : system.getFreeMemorySize();
            boolean memoryPressure =
                    heapLoad >= 0.85 || freeMemory >= 0 && freeMemory < MEMORY_RESERVE;
            boolean parserMemoryPressure =
                    freeMemory >= 0 && freeMemory - MEMORY_RESERVE < gdalHeap;
            boolean databasePressure = false;
            if (dataSource instanceof HikariDataSource hikari) {
                var pool = hikari.getHikariPoolMXBean();
                databasePressure =
                        pool != null
                                && (pool.getThreadsAwaitingConnection() > 0
                                        || pool.getActiveConnections()
                                                >= hikari.getMaximumPoolSize() * 0.85);
            }

            boolean storagePressure =
                    now - storageSampleAt <= STORAGE_SAMPLE_RETENTION
                            && storageLatency >= MAX_STORAGE_LATENCY;
            boolean machinePressure = memoryPressure || cpuLoad >= 0.85;
            boolean headroom =
                    cpuLoad >= 0 && cpuLoad < 0.65
                            && heapLoad < 0.70 && freeMemory >= MEMORY_RESERVE;
            upload.adjust(machinePressure || storagePressure, headroom);
            workspace.adjust(machinePressure || storagePressure || databasePressure, headroom);
            vector.adjust(
                    machinePressure || parserMemoryPressure || storagePressure || databasePressure,
                    headroom);
            total.adjust(machinePressure || storagePressure || databasePressure, headroom);
            if (upload.running < upload.limit && total.running < total.limit) {
                notifyAll();
            }
        }

        private synchronized Permit tryAcquire(StageLimit stage) {
            adjustIfDue();
            stage.waiting |= stage.running >= stage.limit;
            total.waiting |= total.running >= total.limit;
            if (stage.running >= stage.limit || total.running >= total.limit) {
                return null;
            }
            stage.running++;
            total.running++;
            return () -> release(stage);
        }

        private void release(StageLimit stage) {
            IngestionCapacityReleased event;
            synchronized (this) {
                stage.running--;
                total.running--;
                notifyAll();
                adjustIfDue();
                if (!groupsWaiting && !workspacesWaiting) {
                    return;
                }
                event = new IngestionCapacityReleased(groupsWaiting, workspacesWaiting);
                groupsWaiting = false;
                workspacesWaiting = false;
            }
            events.publishEvent(event);
        }

        @FunctionalInterface
        public interface Permit extends AutoCloseable {
            /**
             * 释放执行许可或内存预算。
             */
            @Override
            void close();
        }

        private static final class StageLimit {
            private final int maximum;
            private int limit;
            private int running;
            private int availableSamples;
            private boolean waiting;

            private StageLimit(int maximum, int initial) {
                this.maximum = maximum;
                this.limit = initial;
            }

            private void adjust(boolean pressure, boolean headroom) {
                boolean demand = waiting || running >= limit;
                waiting = false;
                if (pressure) {
                    limit = Math.max(1, limit - 1);
                    availableSamples = 0;
                } else if (headroom && demand && limit < maximum) {
                    if (++availableSamples >= 3) {
                        limit++;
                        availableSamples = 0;
                    }
                } else {
                    availableSamples = 0;
                }
            }
        }
    }
}
