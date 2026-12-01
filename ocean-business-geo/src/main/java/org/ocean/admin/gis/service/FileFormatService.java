package org.ocean.admin.gis.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.vo.GisFileGroupVO;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 统一格式目录、接收条件与读取参数规则；驱动探测不进入文件登记事务。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class FileFormatService {
    private static final long PROBE_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
    private static final GdalDatasetReader.DriverCapability PROBE_UNAVAILABLE =
            new GdalDatasetReader.DriverCapability(false, "空间读取能力探测失败，请查看服务日志后重试。");
    private final GdalDatasetReader reader;
    private final EpsgService epsg;

    @Resource(name = "taskExecutor")
    private Executor executor;

    private final AtomicBoolean refreshing = new AtomicBoolean();
    private volatile Map<GisFileFormat, GdalDatasetReader.DriverCapability> capabilities = Map.of();
    private volatile long lastProbeAt;
    private boolean lastProbeSucceeded;

    /** 原生环境只在受限工作进程中检查；能力影响解析，不影响原始文件接收。 */
    @PostConstruct
    public synchronized void refreshCapabilities() {
        try {
            capabilities = Map.copyOf(reader.probeCapabilities());
            lastProbeSucceeded = true;
        } catch (RuntimeException ex) {
            // 单次探测异常无法判定驱动缺失。首次或连续失败时才报告环境不可用。
            if (!lastProbeSucceeded) {
                capabilities = Map.of();
            }
            lastProbeSucceeded = false;
            log.warn("文件格式能力探测失败，沿用已确认的结果: 已缓存格式数={}", capabilities.size(), ex);
        } finally {
            lastProbeAt = System.nanoTime();
        }
    }

    /** 有格式查询或读取请求时更新过期结果，原生探测在事务之外执行。 */
    private void refreshIfDue() {
        if (System.nanoTime() - lastProbeAt < PROBE_INTERVAL_NANOS || !refreshing.compareAndSet(false, true)) {
            return;
        }
        try {
            executor.execute(
                    () -> {
                        try {
                            refreshCapabilities();
                        } finally {
                            refreshing.set(false);
                        }
                    });
        } catch (RuntimeException ex) {
            lastProbeAt = System.nanoTime();
            refreshing.set(false);
            log.warn("暂时无法提交格式能力探测，后续访问时重试", ex);
        }
    }

    public List<GisFileGroupVO.FormatCapability> listCapabilities(Long categoryId) {
        refreshIfDue();
        var snapshot = capabilities;
        return Arrays.stream(GisFileFormat.values())
                .filter(format -> categoryId == null || format.supportsCategory(categoryId))
                .map(
                        format -> {
                            var runtime = snapshot.getOrDefault(format, PROBE_UNAVAILABLE);
                            return new GisFileGroupVO.FormatCapability(
                                    format.name(),
                                    format.categoryIds(),
                                    format.entryExtensions().stream().sorted().toList(),
                                    format.requiredExtensions().stream().sorted().toList(),
                                    format.optionalExtensions().stream().sorted().toList(),
                                    runtime.available(),
                                    runtime.reason(),
                                    format.readOptions(),
                                    format.notices());
                        })
                .toList();
    }

    /** 返回接收拒绝原因；驱动和配置是否就绪由文件组的解析状态单独表达。 */
    public String checkAcceptance(Long categoryId, String fileName) {
        for (GisFileFormat format : GisFileFormat.values()) {
            if (format.supportsCategory(categoryId) && format.acceptsMember(fileName)) {
                return null;
            }
        }
        return "当前数据集不支持接收此格式：" + fileName;
    }

    public String availabilityError(GisFileFormat format) {
        refreshIfDue();
        var runtime = capabilities.getOrDefault(format, PROBE_UNAVAILABLE);
        return runtime.available() ? null : runtime.reason();
    }

    /** 保存阶段允许暂缺必填项，入队阶段才要求读取配置完整。 */
    public String validateReadOptions(
            GisFileFormat format, JsonNode options, boolean requireComplete) {
        if (options == null || !options.isObject()) {
            return "读取配置必须是对象";
        }
        for (var option : format.readOptions()) {
            var value = options.get(option.key());
            if (value != null && !value.isNull() && !value.isString()) {
                return option.label() + "必须是文本";
            }
            boolean supplied = value != null && !value.isNull() && !value.asText("").isBlank();
            if (supplied && option.requirement() == GisFileFormat.Requirement.FORBIDDEN) {
                return format.name() + "不支持设置" + option.label();
            }
            if (!supplied
                    && requireComplete
                    && option.requirement() == GisFileFormat.Requirement.REQUIRED) {
                return "请明确" + option.label();
            }
        }
        String crs = options.path("sourceCrs").asText("").trim();
        if (!crs.isEmpty()
                && !crs.matches("(?i)EPSG:[1-9][0-9]*|OGC:CRS84")
                && !crs.matches(
                        "(?is)(GEOGCS|PROJCS|GEOGCRS|PROJCRS|COMPOUNDCRS|BOUNDCRS|VERTCRS)\\s*\\[.*")) {
            return "源坐标系必须是EPSG编码、OGC:CRS84或明确WKT，禁止文件和URL引用";
        }
        if (crs.matches("(?i)EPSG:[1-9][0-9]*")) {
            epsg.validateCode(crs);
        }
        String x = options.path("xField").asText("").trim();
        String y = options.path("yField").asText("").trim();
        if (requireComplete && format == GisFileFormat.CSV && (x.isEmpty() != y.isEmpty())) {
            return "CSV坐标列须同时提供X、Y字段";
        }
        if (requireComplete && format == GisFileFormat.CSV && !x.isEmpty() && crs.isEmpty()) {
            return "CSV坐标列须明确源坐标系";
        }
        if (!x.isEmpty() && x.equals(y)) {
            return "X、Y字段必须不同";
        }
        return null;
    }
}
