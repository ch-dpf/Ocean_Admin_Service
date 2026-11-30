package org.ocean.admin.gis.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.ocean.admin.gis.dto.GisManagedProcessingRequest;
import org.ocean.admin.gis.service.ProcessingTaskRecordService;
import org.ocean.admin.gis.service.ProcessingService;
import org.ocean.admin.gis.vo.GisBatchProcessingTaskVO;
import org.ocean.admin.gis.vo.GisProcessingTaskDetailVO;
import org.ocean.admin.gis.vo.GisProcessingTaskSummaryVO;
import org.ocean.admin.kernel.audit.OperationLog;
import org.ocean.admin.kernel.audit.OperationType;
import org.ocean.admin.kernel.common.PageResult;
import org.ocean.admin.kernel.common.ResponseResult;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.node.ObjectNode;
import java.time.LocalDateTime;
import java.util.List;

/** GIS 静态瓦片处理任务接口。 */
@Tag(name = "GIS处理任务管理", description = "地形、影像和矢量静态瓦片处理任务接口")
@RestController
@RequestMapping("/api/gis/task")
@RequiredArgsConstructor
public class ProcessingTaskController {

    private final ProcessingTaskRecordService taskService;
    private final ProcessingService processingService;

    @GetMapping("/{taskId}/vector/manifest.json")
    public ResponseResult<?> vectorManifest(@PathVariable Long taskId) throws java.io.IOException {
        return ResponseResult.success(taskService.vectorManifest(taskId));
    }

    @GetMapping("/{taskId}/vector/style.json")
    public org.springframework.http.ResponseEntity<org.springframework.core.io.Resource>
            vectorStyle(@PathVariable Long taskId) {
        return org.springframework.http.ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                        new org.springframework.core.io.FileSystemResource(
                                taskService.vectorArtifact(taskId, "style.json")));
    }

    @GetMapping(
            value = "/{taskId}/vector/{z}/{x}/{y}.mvt",
            produces = "application/vnd.mapbox-vector-tile")
    public org.springframework.http.ResponseEntity<org.springframework.core.io.Resource> vectorTile(
            @PathVariable Long taskId,
            @PathVariable int z,
            @PathVariable int x,
            @PathVariable int y) {
        var path = taskService.vectorArtifact(taskId, z + "/" + x + "/" + y + ".mvt");
        return org.springframework.http.ResponseEntity.ok()
                .header("Cache-Control", "private, max-age=300")
                .varyBy("Authorization", "Accept-Encoding")
                .body(new org.springframework.core.io.FileSystemResource(path));
    }

    /** 读取已完成任务的 PNG，沿用任务接口的权限约束。 */
    @GetMapping(value = "/{taskId}/vector/{z}/{x}/{y}.png", produces = MediaType.IMAGE_PNG_VALUE)
    public org.springframework.http.ResponseEntity<org.springframework.core.io.Resource> rasterTile(
            @PathVariable Long taskId,
            @PathVariable int z,
            @PathVariable int x,
            @PathVariable int y) {
        var path = taskService.vectorArtifact(taskId, z + "/" + x + "/" + y + ".png");
        return org.springframework.http.ResponseEntity.ok()
                .contentType(MediaType.IMAGE_PNG)
                .header("Cache-Control", "private, max-age=300")
                .varyBy("Authorization")
                .body(new org.springframework.core.io.FileSystemResource(path));
    }

    @GetMapping("/{taskId}/preview")
    public ResponseResult<ObjectNode> preview(@PathVariable Long taskId) {
        return ResponseResult.success(taskService.previewMetadata(taskId, false));
    }

    @GetMapping("/{taskId}/preview/elevation")
    public ResponseResult<Integer> elevation(
            @PathVariable Long taskId,
            @RequestParam double longitude,
            @RequestParam double latitude) {
        return ResponseResult.success(taskService.previewElevation(taskId, longitude, latitude));
    }

    /** 三维客户端需要标准的地形描述文档。 */
    @GetMapping("/{taskId}/preview/layer.json")
    public ObjectNode previewLayer(@PathVariable Long taskId) {
        return taskService.previewMetadata(taskId, true);
    }

    @GetMapping("/{taskId}/preview/{z}/{x}/{y}.{ext:png|jpg|mvt|terrain}")
    public ResponseEntity<Resource> previewTile(
            @PathVariable Long taskId,
            @PathVariable int z,
            @PathVariable int x,
            @PathVariable int y,
            @PathVariable String ext) {
        var tile = taskService.readPreviewTile(taskId, z, x, y, ext);
        if (tile == null) {
            return ResponseEntity.noContent().build();
        }
        var type =
                switch (ext) {
                    case "png" -> MediaType.IMAGE_PNG;
                    case "jpg" -> MediaType.IMAGE_JPEG;
                    case "mvt" -> MediaType.parseMediaType("application/vnd.mapbox-vector-tile");
                    default -> MediaType.APPLICATION_OCTET_STREAM;
                };
        return ResponseEntity.ok()
                .contentType(type)
                .header("Cache-Control", "private, max-age=300")
                .varyBy("Authorization")
                .body(tile);
    }

    /** 静态瓦片生成任务的名称修改请求。 */
    public record RenameTaskRequest(@NotBlank @Size(max = 200) String taskName) {}

    @PatchMapping("/{taskId}/name")
    @Operation(summary = "重命名静态瓦片生成任务")
    @OperationLog(
            module = "GIS_PROCESSING_TASK",
            type = OperationType.UPDATE,
            description = "重命名静态瓦片生成任务")
    public ResponseResult<Void> renameTask(
            @PathVariable Long taskId,
            @Valid @org.springframework.web.bind.annotation.RequestBody RenameTaskRequest request) {
        taskService.renameTask(taskId, request.taskName());
        return ResponseResult.success();
    }

    @DeleteMapping("/{taskId}")
    @Operation(summary = "删除静态瓦片生成任务", description = "仅允许删除终态且无已发布服务、无进行中归档的任务；清理生成产物，保留来源文件")
    @OperationLog(
            module = "GIS_PROCESSING_TASK",
            type = OperationType.DELETE,
            description = "删除静态瓦片生成任务及其产物")
    public ResponseResult<Void> deleteTask(@PathVariable Long taskId) {
        taskService.deleteTask(taskId);
        return ResponseResult.success();
    }

    @GetMapping("/page")
    @Operation(summary = "分页条件查询 GIS 处理任务")
    @OperationLog(
            module = "GIS_PROCESSING_TASK",
            type = OperationType.QUERY,
            description = "分页条件查询 GIS 处理任务",
            recordResponse = true)
    public ResponseResult<PageResult<List<GisProcessingTaskSummaryVO>>> getTaskPage(
            @RequestParam(defaultValue = "1") Integer current,
            @RequestParam(defaultValue = "10") Integer size,
            @RequestParam(required = false) String taskNo,
            @RequestParam(required = false) String taskName,
            @Parameter(description = "处理类型：TERRAIN、IMAGERY、VECTOR") @RequestParam(required = false)
                    String processingType,
            @Parameter(description = "输入来源：UPLOAD、WORKSPACE、MANAGED_FILE")
                    @RequestParam(required = false)
                    String sourceType,
            @Parameter(description = "任务状态：QUEUED、RUNNING、COMPLETED、PARTIAL_FAILED、FAILED")
                    @RequestParam(required = false)
                    String taskStatus,
            @RequestParam(required = false) Long dataSetId,
            @Parameter(description = "创建开始时间，ISO 日期时间格式")
                    @RequestParam(required = false)
                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
                    LocalDateTime createTimeStart,
            @Parameter(description = "创建结束时间，ISO 日期时间格式")
                    @RequestParam(required = false)
                    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
                    LocalDateTime createTimeEnd) {
        return ResponseResult.success(
                taskService.getTaskPage(
                        current,
                        size,
                        taskNo,
                        taskName,
                        processingType,
                        sourceType,
                        taskStatus,
                        dataSetId,
                        createTimeStart,
                        createTimeEnd));
    }

    @GetMapping("/{taskId}")
    @Operation(summary = "查询 GIS 处理任务详情", description = "返回业务状态、输入文件和成果操作所需信息")
    @OperationLog(
            module = "GIS_PROCESSING_TASK",
            type = OperationType.QUERY,
            description = "查询 GIS 处理任务详情",
            recordResponse = true)
    public ResponseResult<GisProcessingTaskDetailVO> getTaskDetail(@PathVariable Long taskId) {
        return ResponseResult.success(taskService.getTaskDetail(taskId));
    }

    @PostMapping("/process-managed")
    @Operation(summary = "提交已管理文件切片任务", description = "使用文件元数据管理中的一个或多个 READY 文件生成一个静态瓦片集")
    @OperationLog(
            module = "GIS_PROCESSING_TASK",
            type = OperationType.SUBMIT,
            description = "提交GIS已管理文件切片任务",
            recordResponse = true)
    public ResponseResult<GisBatchProcessingTaskVO> processManaged(
            @Valid @org.springframework.web.bind.annotation.RequestBody
                    GisManagedProcessingRequest request) {
        return ResponseResult.success("已管理文件处理任务已提交", processingService.submitManaged(request));
    }
}
