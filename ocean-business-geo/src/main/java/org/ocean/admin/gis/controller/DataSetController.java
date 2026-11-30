package org.ocean.admin.gis.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import jakarta.validation.Valid;
import org.ocean.admin.gis.dto.GisDataSetProcessingRequest;
import org.ocean.admin.gis.service.GisClipExportService;
import org.ocean.admin.gis.service.ProcessingService;
import org.ocean.admin.gis.util.FileDownloadUtil;
import org.ocean.admin.gis.vo.GisBatchProcessingTaskVO;
import org.ocean.admin.kernel.audit.CurrentOperator;
import org.ocean.admin.kernel.audit.OperationLog;
import org.ocean.admin.kernel.audit.OperationType;
import org.ocean.admin.kernel.common.PageResult;
import org.ocean.admin.kernel.common.ResponseResult;
import org.ocean.admin.gis.service.DataSetService;
import org.ocean.admin.gis.vo.GisDataSetVO;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.util.List;

/**
 * 数据集接口
 *
 * @author DeepOcean
 * @since 2026-09-11
 */
@RestController
@RequestMapping("/api/gis/dataSet")
@Tag(name = "数据集管理", description = "数据集管理接口")
@RequiredArgsConstructor
public class DataSetController {

    private final DataSetService dataSetService;
    private final ProcessingService processingService;
    private final GisClipExportService clipExports;
    private final FileDownloadUtil downloads;

    @PostMapping("/{id}/process")
    @Operation(
            summary = "按数据集生成静态瓦片",
            description =
                    "服务端收集整个数据集的输入；影像生成 PNG/JPEG，地形生成 Quantized Mesh，矢量按已保存样式生成 PNG。返回任务及进度引用")
    @OperationLog(
            module = "GIS_PROCESSING_TASK",
            type = OperationType.SUBMIT,
            description = "提交数据集静态瓦片任务",
            recordResponse = true)
    public ResponseResult<GisBatchProcessingTaskVO> processDataSet(
            @PathVariable Long id, @Valid @RequestBody GisDataSetProcessingRequest request) {
        return ResponseResult.success("数据集处理任务已提交", processingService.submitDataSet(id, request));
    }

    @GetMapping("/categories")
    @Operation(summary = "获取数据集分类及数量", description = "统计全部未删除数据集，不受名称筛选和分页影响")
    public ResponseResult<GisDataSetVO.CategorySummary> getDataSetCategories() {
        return ResponseResult.success(dataSetService.getDataSetCategories());
    }

    @GetMapping("/page")
    @Operation(summary = "获取数据集分页", description = "仅返回数据集基本信息及文件数、文件组数、总大小；不查询文件点位、轮廓或解析状态汇总")
    public ResponseResult<PageResult<List<GisDataSetVO>>> getDataSetPage(
            @RequestParam(defaultValue = "1") Integer current,
            @RequestParam(defaultValue = "10") Integer size,
            @RequestParam(required = false) Long categoryId,
            @RequestParam(required = false) String dataSetName) {
        return ResponseResult.success(
                dataSetService.getDataSetPage(current, size, categoryId, dataSetName));
    }

    @GetMapping("/query")
    @Operation(summary = "获取全部数据集列表")
    public ResponseResult<List<GisDataSetVO>> getDataSets(
            @RequestParam(required = false) Long categoryId,
            @RequestParam(required = false) String dataSetName) {
        return ResponseResult.success(dataSetService.getDataSets(categoryId, dataSetName));
    }

    @PostMapping("/create")
    @Operation(summary = "创建数据集")
    @OperationLog(
            module = "GIS_DATASET",
            type = OperationType.INSERT,
            description = "创建数据集",
            recordResponse = true)
    public ResponseResult<GisDataSetVO> createDataset(@RequestBody GisDataSetVO reqVO) {
        GisDataSetVO created = dataSetService.createDataset(reqVO);
        return ResponseResult.success("创建成功", created);
    }

    @PutMapping("/update")
    @Operation(summary = "更新数据集")
    @OperationLog(module = "GIS_DATASET", type = OperationType.UPDATE, description = "更新数据集")
    public ResponseResult<String> updateDataset(@RequestBody GisDataSetVO reqVO) {
        dataSetService.updateDataset(reqVO);
        return ResponseResult.success("更新成功");
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "删除数据集")
    @OperationLog(module = "GIS_DATASET", type = OperationType.DELETE, description = "删除数据集")
    public ResponseResult<String> deleteDataset(@PathVariable Long id) {
        dataSetService.deleteDataset(id);
        return ResponseResult.success("删除成功");
    }

    @GetMapping("/{id}")
    @Operation(summary = "获取数据集详情")
    public ResponseResult<GisDataSetVO> getDataset(@PathVariable Long id) {
        return ResponseResult.success(dataSetService.getDatasetDetail(id));
    }

    @GetMapping("/{id}/footprints")
    @Operation(summary = "获取数据集详情（概略范围）", description = "返回所有可用图层经纬度外接矩形的并集，保留分离区域和矩形间的空白。")
    public ResponseResult<GisDataSetVO> getDatasetFootprints(@PathVariable Long id) {
        return ResponseResult.success(dataSetService.getDatasetFootprints(id));
    }

    @PostMapping("/{id}/clip-preview")
    @Operation(summary = "预览裁剪边界命中的源文件")
    public ResponseResult<?> clipPreview(
            @PathVariable Long id,
            @RequestPart(value = "clipFile", required = false) MultipartFile clipFile,
            @RequestParam(required = false) Double west,
            @RequestParam(required = false) Double south,
            @RequestParam(required = false) Double east,
            @RequestParam(required = false) Double north,
            HttpServletRequest request)
            throws Exception {
        return ResponseResult.success(
                clipExports.preview(id, operatorId(request), clipFile, west, south, east, north));
    }

    @PostMapping("/{id}/clip-export")
    @Operation(
            summary = "按预览结果裁剪导出数据集",
            description =
                    "提交命中文件预览令牌。栅格按所选 EPSG 裁剪，多组 GeoTIFF 打包为 ZIP。"
                            + "矢量上传线提取重合线段，上传面裁剪相交面，结果汇总为单个 WGS84 GeoJSON。"
                            + "返回一次性下载令牌。")
    @OperationLog(module = "GIS_DATA_SET", type = OperationType.EXPORT, description = "数据集按范围裁剪导出")
    public ResponseResult<?> clipExport(
            @PathVariable Long id,
            @RequestParam String previewToken,
            @Parameter(description = "栅格输出 EPSG 编码，矢量使用 WGS84，无需传入") @RequestParam(required = false)
                    String targetCrs,
            HttpServletRequest request)
            throws Exception {
        return ResponseResult.success(
                "裁剪导出完成", clipExports.clipExport(id, operatorId(request), previewToken, targetCrs));
    }

    private static Long operatorId(HttpServletRequest request) {
        if (request.getAttribute(CurrentOperator.REQUEST_ATTRIBUTE)
                instanceof CurrentOperator operator) {
            return operator.userId();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
    }

    /** 裁剪导出下载直链：令牌一次性使用，文件在响应写出后立即删除。 */
    @GetMapping("/clip-export/{token}/download")
    @Operation(summary = "下载裁剪导出的 GeoTIFF 或 GeoJSON", description = "令牌由裁剪导出接口返回，仅可使用一次。")
    @OperationLog(module = "GIS_DATA_SET", type = OperationType.EXPORT, description = "下载裁剪导出文件")
    public void downloadClip(
            @Parameter(description = "裁剪导出令牌", required = true) @PathVariable String token,
            HttpServletRequest request,
            HttpServletResponse response)
            throws Exception {
        var clip = clipExports.take(token);
        try {
            downloads.writeTemporaryPathToResponse(clip.file(), clip.fileName(), request, response);
        } finally {
            clipExports.discard(clip);
        }
    }
}
