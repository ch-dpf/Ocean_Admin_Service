package org.ocean.admin.gis.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.ocean.admin.gis.dto.GisUploadChunkCommand;
import org.ocean.admin.gis.service.FileUploadService;
import org.ocean.admin.kernel.audit.OperationLog;
import org.ocean.admin.kernel.audit.OperationType;
import org.ocean.admin.kernel.common.ResponseResult;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriUtils;

import org.ocean.admin.kernel.audit.CurrentOperator;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** GIS 文件分块流式上传入口。 */
@Tag(name = "GIS文件上传", description = "GIS文件分块流式上传接口")
@RestController
@RequestMapping("/api/gis/uploads")
@RequiredArgsConstructor
public class FileUploadController {

    private final FileUploadService fileUploadService;

    @PostMapping("/batches")
    @Operation(summary = "初始化GIS上传文件清单")
    @OperationLog(module = "GIS_FILE_UPLOAD", type = OperationType.SUBMIT, description = "初始化GIS上传批次")
    public ResponseResult<Map<String, Object>> initializeUploadBatch(
            @RequestBody GisUploadChunkCommand.BatchRequest command, HttpServletRequest request) {
        return ResponseResult.success(fileUploadService.initializeUploadBatch(command, operatorId(request)));
    }

    @PostMapping("/batches/{requestId}/finish")
    @Operation(summary = "封存GIS上传清单并提交接入任务")
    @OperationLog(module = "GIS_FILE_UPLOAD", type = OperationType.SUBMIT, description = "封存GIS上传清单")
    public ResponseResult<Map<String, Object>> sealUploadBatch(
            @PathVariable String requestId, HttpServletRequest request) {
        return ResponseResult.success(fileUploadService.sealUploadBatch(requestId, operatorId(request)));
    }

    @PostMapping(value = "/chunks", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    @Operation(summary = "分块上传GIS文件",
            description = "同一文件按偏移发送分片，不同文件可并行传输。接入进度和结果通过gis.progress推送。")
    @OperationLog(module = "GIS_FILE_UPLOAD", type = OperationType.SUBMIT,
            description = "分块流式上传GIS文件", recordResponse = true)
    public ResponseResult<Map<String, Object>> receiveChunk(
            @RequestHeader("Upload-Request-Id") String requestId,
            @RequestHeader("Upload-Data-Set-Id") Long dataSetId,
            @RequestHeader("Upload-File-Index") Integer fileIndex,
            @RequestHeader("Upload-File-Count") Integer fileCount,
            @RequestHeader("Upload-File-Name") String encodedFileName,
            @RequestHeader("Upload-File-Size") Long fileSize,
            @RequestHeader("Upload-Total-Size") Long totalSize,
            @RequestHeader("Upload-Offset") Long offset,
            @RequestHeader("Upload-Chunk-Size") Long chunkSize,
            @RequestHeader(value = "Upload-Vector-Placement", required = false) String vectorPlacement,
            HttpServletRequest request) throws IOException {
        long contentLength = request.getContentLengthLong();
        if (contentLength >= 0 && contentLength != chunkSize) {
            throw new IllegalArgumentException(
                    "Content-Length必须与Upload-Chunk-Size一致");
        }
        String fileName = UriUtils.decode(encodedFileName, StandardCharsets.UTF_8);
        GisUploadChunkCommand command = new GisUploadChunkCommand(
                requestId,
                dataSetId,
                fileIndex,
                fileCount,
                fileName,
                fileSize,
                totalSize,
                offset,
                chunkSize,
                vectorPlacement);
        return ResponseResult.success(fileUploadService.receiveChunk(
                command, request.getInputStream(), operatorId(request)));
    }

    private Long operatorId(HttpServletRequest request) {
        Object current = request.getAttribute(CurrentOperator.REQUEST_ATTRIBUTE);
        return current instanceof CurrentOperator operator ? operator.userId() : null;
    }
}
