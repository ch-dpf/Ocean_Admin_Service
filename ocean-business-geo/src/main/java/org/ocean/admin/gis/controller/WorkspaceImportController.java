package org.ocean.admin.gis.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.ocean.admin.gis.service.WorkspaceImportService;
import org.ocean.admin.gis.service.IngestionBatchService.IngestionBatchSubmission;
import org.ocean.admin.gis.vo.GisFileMetaVO;
import org.ocean.admin.kernel.audit.CurrentOperator;
import org.ocean.admin.kernel.audit.OperationLog;
import org.ocean.admin.kernel.audit.OperationType;
import org.ocean.admin.kernel.common.ResponseResult;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Tag(name = "GIS工作区接入", description = "查询受控工作区并提交接入任务")
@RestController
@RequestMapping("/api/gis/filemeta")
@RequiredArgsConstructor
public class WorkspaceImportController {
    private final WorkspaceImportService workspaceImports;

    @GetMapping("/workspaces/{workspaceCode}")
    @Operation(summary = "查询服务器工作区根路径", description = "仅查询配置，不扫描目录或校验目录可用性")
    public ResponseResult<GisFileMetaVO.WorkspaceInfo> workspaceInfo(@PathVariable String workspaceCode) {
        return ResponseResult.success(workspaceImports.workspaceInfo(workspaceCode));
    }

    @PostMapping("/workspace-files")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "服务器工作区接入数据")
    @OperationLog(module = "GIS_FILE_META", type = OperationType.SUBMIT, description = "添加数据--工作区数据接入")
    public ResponseResult<IngestionBatchSubmission> submitWorkspaceImport(
            @RequestParam Long dataSetId, @Valid @RequestBody GisFileMetaVO.WorkspaceImportRequest request,
            HttpServletRequest servletRequest) {
        Object current = servletRequest.getAttribute(CurrentOperator.REQUEST_ATTRIBUTE);
        Long operatorId = current instanceof CurrentOperator operator ? operator.userId() : null;
        return ResponseResult.success("已受理工作区接入",
                workspaceImports.submitWorkspaceImport(dataSetId, request, operatorId));
    }
}
