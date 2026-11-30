package org.ocean.admin.gis.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.dto.GisProcessingParameters;
import org.ocean.admin.gis.entity.GisProcessingInput;
import org.ocean.admin.gis.entity.GisProcessingTask;
import org.ocean.admin.gis.entity.GisTileSet;
import org.ocean.admin.gis.mapper.GisProcessingInputMapper;
import org.ocean.admin.gis.mapper.GisTileSetMapper;
import org.ocean.admin.gis.processing.GisInputSourceType;
import org.ocean.admin.gis.processing.GisProcessingStorageService;
import org.ocean.admin.gis.processing.GisProcessingType;
import org.ocean.admin.gis.processing.GisProcessingWorkspace;
import org.ocean.admin.gis.processing.engine.GisFileProcessingEngine;
import org.ocean.admin.gis.processing.engine.GisFileProcessingEngineRegistry;
import org.ocean.admin.gis.processing.input.GisProcessingInputResolverRegistry;
import org.ocean.admin.gis.util.FileUploadUtil;
import org.ocean.admin.gis.progress.ProgressStage;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

/** 仅接收任务 ID，并从持久化快照恢复处理上下文。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ProcessingWorker {
    private final GisProcessingInputMapper inputMapper;
    private final GisTileSetMapper tileSetMapper;
    private final GisProcessingInputResolverRegistry inputResolverRegistry;
    private final GisFileProcessingEngineRegistry engineRegistry;
    private final GisProcessingStorageService storageService;
    private final ProcessingTaskLifecycleService taskLifecycle;
    private final ProcessingTaskRecordService taskService;
    private final ObjectMapper objectMapper;

    /** 静态矢量任务使用独立的单线程队列，避免占满交互服务所需资源。 */
    @Async("vectorTileExecutor")
    public void processVector(Long taskId) {
        process(taskId);
    }

    @Async("taskExecutor")
    public void process(Long taskId) {
        GisProcessingTask task = taskService.getRequired(taskId);
        GisTileSet tileSet = tileSetMapper.selectByTaskId(taskId);
        String taskNo = task.getTaskNo();
        var progressHandle = taskLifecycle.handle(taskNo);
        if (tileSet == null) {
            throw new IllegalStateException("处理任务对应的瓦片集不存在: " + taskId);
        }
        List<GisProcessingInput> inputs = inputMapper.selectByTaskId(taskId);
        var reporter =
                ProgressStage.throttled(
                        stage -> taskLifecycle.reportProgress(progressHandle, stage));
        try {
            GisProcessingType processingType = task.getProcessingType();
            GisInputSourceType sourceType = task.getSourceType();
            GisProcessingParameters parameters = taskService.readParameters(task);
            GisProcessingWorkspace workspace =
                    storageService.workspaceFromOutputKey(tileSet.getOutputKey(), taskNo);
            GisFileProcessingEngine engine = engineRegistry.require(processingType);

            taskLifecycle.start(taskId, progressHandle, "开始执行切片引擎");
            inputMapper.updateTaskStatus(taskId, "RUNNING", null);
            try (var runtime =
                    inputResolverRegistry
                            .require(sourceType)
                            .openRuntime(
                                    inputs,
                                    parameters,
                                    () -> {
                                        if (Thread.currentThread().isInterrupted()) {
                                            throw new IllegalStateException("切片任务已中断");
                                        }
                                    },
                                    reporter)) {
                List<Path> paths = runtime.paths();
                if (sourceType == GisInputSourceType.MANAGED_FILE) {
                    for (Path path : paths) {
                        String name = path.getFileName().toString();
                        engine.validate(name, FileUploadUtil.extensionOf(name), path);
                    }
                }
                if (inputs.size() == 1 && "DIRECTORY".equals(inputs.get(0).getInputKind())) {
                    engine.processFolder(paths.get(0), workspace, parameters, reporter);
                } else {
                    engine.process(paths, workspace, parameters, reporter);
                }
                runtime.verifySources();
            }
            writeSourceReferences(tileSet, workspace, inputs);
            refreshTileMetadata(tileSet, workspace);
            tileSet.setTileSetStatus("READY");
            tileSet.setUpdateTime(LocalDateTime.now());
            tileSetMapper.updateById(tileSet);
            inputMapper.updateTaskStatus(taskId, "CONSUMED", null);
            for (int i = 0; i < inputs.size(); i++) {
                taskLifecycle.recordResult(taskId, progressHandle, true);
            }
            taskLifecycle.finish(taskId, progressHandle, finished -> "处理结束，已生成一个静态瓦片集");
        } catch (Exception ex) {
            String error = abbreviate(ex.getMessage());
            inputMapper.updateTaskStatus(taskId, "FAILED", error);
            tileSet.setTileSetStatus("FAILED");
            tileSet.setErrorMessage(error);
            tileSet.setUpdateTime(LocalDateTime.now());
            tileSetMapper.updateById(tileSet);
            taskLifecycle.fail(taskId, progressHandle, "切片处理失败: ", ex);
            log.error("GIS切片任务失败: taskId={}", taskId, ex);
        }
    }

    /** 成果保存稳定的输入定位，不记录任务结束后会被清理的原生临时路径。 */
    private void writeSourceReferences(
            GisTileSet tileSet, GisProcessingWorkspace workspace, List<GisProcessingInput> inputs)
            throws java.io.IOException {
        if (tileSet.getTileType() != GisProcessingType.IMAGERY) {
            return;
        }
        Path path = workspace.outputPath().resolve("manifest.json");
        var manifest =
                (tools.jackson.databind.node.ObjectNode) objectMapper.readTree(path.toFile());
        var references = manifest.putArray("inputs");
        for (GisProcessingInput input : inputs) {
            var reference = references.addObject();
            reference.put("sequenceNo", input.getSequenceNo());
            reference.put("originalName", input.getOriginalName());
            if (input.getWorkspaceCode() != null) {
                reference.put("workspaceCode", input.getWorkspaceCode());
                reference.put("relativePath", input.getRelativePath());
            } else {
                String key =
                        input.getSourceStorageKey() == null
                                ? input.getStorageKey()
                                : input.getSourceStorageKey();
                if (key == null || key.isBlank()) {
                    throw new IllegalStateException("影像成果缺少持久输入定位");
                }
                reference.put("storageKey", key);
            }
        }
        objectMapper.writerWithDefaultPrettyPrinter().writeValue(path.toFile(), manifest);
    }

    private void refreshTileMetadata(GisTileSet tileSet, GisProcessingWorkspace workspace) {
        if (tileSet.getTileType() == GisProcessingType.IMAGERY
                || tileSet.getTileType() == GisProcessingType.VECTOR) {
            refreshImageryMetadata(tileSet, workspace.outputPath());
        } else if (tileSet.getTileType() == GisProcessingType.TERRAIN) {
            refreshTerrainMetadata(tileSet, workspace.outputPath());
        }
    }

    private void refreshImageryMetadata(GisTileSet tileSet, Path outputPath) {
        Path manifest = outputPath.resolve("manifest.json");
        if (!Files.isRegularFile(manifest)) {
            return;
        }
        try {
            JsonNode json = objectMapper.readTree(manifest.toFile());
            tileSet.setTargetCrs(json.path("targetCrs").asText(tileSet.getTargetCrs()));
            tileSet.setTileProfile(json.path("tileProfile").asText(tileSet.getTileProfile()));
            tileSet.setOutputFormat(json.path("format").asText(tileSet.getOutputFormat()));
            tileSet.setMinZoom(
                    json.path("minZoom").isNumber()
                            ? json.path("minZoom").asInt()
                            : tileSet.getMinZoom());
            tileSet.setMaxZoom(
                    json.path("maxZoom").isNumber()
                            ? json.path("maxZoom").asInt()
                            : tileSet.getMaxZoom());
        } catch (Exception ex) {
            throw new IllegalStateException("无法读取切片产物元数据", ex);
        }
    }

    private void refreshTerrainMetadata(GisTileSet tileSet, Path outputPath) {
        Path layerJson = outputPath.resolve("layer.json");
        if (!Files.isRegularFile(layerJson)) {
            throw new IllegalStateException("地形切片产物缺少 layer.json: " + layerJson);
        }
        try {
            JsonNode available = objectMapper.readTree(layerJson.toFile()).path("available");
            if (!available.isArray()) {
                throw new IllegalStateException("地形 layer.json 缺少 available 层级信息");
            }
            int minZoom = -1;
            int maxZoom = -1;
            for (int zoom = 0; zoom < available.size(); zoom++) {
                JsonNode ranges = available.get(zoom);
                if (ranges != null && ranges.isArray() && ranges.size() > 0) {
                    if (minZoom < 0) {
                        minZoom = zoom;
                    }
                    maxZoom = zoom;
                }
            }
            if (minZoom < 0 || maxZoom > 22) {
                throw new IllegalStateException("地形 layer.json 的 available 层级范围无效");
            }
            tileSet.setMinZoom(minZoom);
            tileSet.setMaxZoom(maxZoom);
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException("无法读取地形切片产物元数据", ex);
        }
    }

    private String abbreviate(String value) {
        return value == null || value.length() <= 1000 ? value : value.substring(0, 1000);
    }
}
