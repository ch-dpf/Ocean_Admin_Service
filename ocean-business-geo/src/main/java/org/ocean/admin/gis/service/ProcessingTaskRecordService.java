package org.ocean.admin.gis.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import lombok.RequiredArgsConstructor;
import org.ocean.admin.gis.dto.GisProcessingParameters;
import org.ocean.admin.gis.dto.ImageryProcessingParameters;
import org.ocean.admin.gis.dto.TaskStatus;
import org.ocean.admin.gis.dto.TerrainProcessingParameters;
import org.ocean.admin.gis.entity.GisProcessingInput;
import org.ocean.admin.gis.entity.GisProcessingTask;
import org.ocean.admin.gis.entity.GisTileSet;
import org.ocean.admin.gis.entity.GisTileSetArchive;
import org.ocean.admin.gis.mapper.GisProcessingInputMapper;
import org.ocean.admin.gis.mapper.GisProcessingTaskMapper;
import org.ocean.admin.gis.mapper.GisTileSetMapper;
import org.ocean.admin.gis.mapper.GisTileSetArchiveMapper;
import org.ocean.admin.gis.mapper.GisPublicationMapper;
import org.ocean.admin.gis.entity.GisPublication;
import org.ocean.admin.gis.processing.GisProcessingStorageService;
import org.ocean.admin.gis.processing.GisInputSourceType;
import org.ocean.admin.gis.processing.GisProcessingType;
import org.ocean.admin.gis.progress.RealtimeProgressService;
import org.ocean.admin.gis.vo.GisProcessingTaskDetailVO;
import org.ocean.admin.gis.vo.GisProcessingTaskSummaryVO;
import org.ocean.admin.kernel.common.PageResult;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/** GIS 处理任务的持久化查询及生命周期状态更新。 */
@Service
@RequiredArgsConstructor
public class ProcessingTaskRecordService {

    private final GisDictionaryService dictionaries;
    private final GisProcessingTaskMapper taskMapper;
    private final GisProcessingInputMapper inputMapper;
    private final GisTileSetMapper tileSetMapper;
    private final GisTileSetArchiveMapper archiveMapper;
    private final ObjectMapper objectMapper;
    private final GisPublicationMapper publicationMapper;
    private final GisProcessingStorageService storageService;
    private final RealtimeProgressService progressService;

    private GisTileSet readyTiles(Long taskId) {
        var task = getRequired(taskId);
        var tiles = tileSetMapper.selectByTaskId(taskId);
        if (task.getTaskStatus() != TaskStatus.COMPLETED
                || tiles == null
                || !"READY".equals(tiles.getTileSetStatus())) {
            throw new IllegalStateException("处理成果尚未就绪");
        }
        return tiles;
    }

    /** 路径只由已校验的坐标及服务端格式生成，并限制在任务的实际瓦片目录内。 */
    private Path artifactFile(GisTileSet tiles, String relative) {
        try {
            var root = storageService.resolveTiles(tiles.getOutputKey()).toRealPath();
            var file = root.resolve(relative).toRealPath();
            if (!file.startsWith(root) || !Files.isRegularFile(file)) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "成果文件不可用");
            }
            return file;
        } catch (NoSuchFileException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "成果文件不存在", e);
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "成果读取失败", e);
        }
    }

    public Path vectorArtifact(Long taskId, String relative) {
        var tiles = readyTiles(taskId);
        if (tiles.getTileType() != GisProcessingType.VECTOR) {
            throw new IllegalArgumentException("该成果不是矢量瓦片");
        }
        if (!relative.matches("(manifest|style)\\.json|[0-9]{1,2}/[0-9]+/[0-9]+\\.(mvt|png)")) {
            throw new IllegalArgumentException("非法矢量成果路径");
        }
        if ((relative.endsWith(".png") && !"PNG".equals(tiles.getOutputFormat()))
                || (relative.endsWith(".mvt") && !"MVT".equals(tiles.getOutputFormat()))) {
            throw new IllegalArgumentException("请求格式与任务成果不一致");
        }
        return artifactFile(tiles, relative);
    }

    public JsonNode vectorManifest(Long taskId) throws java.io.IOException {
        var manifest =
                (ObjectNode)
                        objectMapper.readTree(vectorArtifact(taskId, "manifest.json").toFile());
        String extension = "PNG".equals(manifest.path("format").asText()) ? "png" : "mvt";
        manifest.put("tiles", "/api/gis/task/" + taskId + "/vector/{z}/{x}/{y}." + extension);
        manifest.put("style", "/api/gis/task/" + taskId + "/vector/style.json");
        manifest.put("tileVersion", "static-" + taskId);
        return manifest;
    }

    /** 只抽取定位与渲染字段，清单中的输入来源和存储信息留在服务端。 */
    public ObjectNode previewMetadata(Long taskId, boolean meshLayer) {
        var tiles = readyTiles(taskId);
        var format = tiles.getOutputFormat();
        if (meshLayer && !"QUANTIZED_MESH".equals(format)) {
            throw new IllegalArgumentException("该成果不是量化地形");
        }
        JsonNode manifest = previewManifest(tiles);
        var info = objectMapper.createObjectNode();
        info.set("bounds", manifest.path("bounds"));
        if (meshLayer) {
            for (var key :
                    List.of(
                            "format",
                            "version",
                            "scheme",
                            "projection",
                            "available",
                            "extensions")) {
                if (manifest.has(key)) {
                    info.set(key, manifest.get(key));
                }
            }
            info.putArray("tiles").add("{z}/{x}/{y}.terrain");
            return info;
        }
        info.put("format", format);
        info.put("projection", tiles.getTargetCrs());
        info.put("tileProfile", tiles.getTileProfile());
        info.put("minZoom", tiles.getMinZoom());
        info.put("maxZoom", tiles.getMaxZoom());
        info.put("tileSize", manifest.path("tileSize").asInt(256));
        if ("HEIGHTMAP_PNG16".equals(format)) {
            info.set("available", manifest.path("available"));
        }
        if ("MVT".equals(format)) {
            info.set("style", manifest.path("scheme").path("definition"));
            info.put("displayMaxZoom", manifest.path("displayMaxZoom").asInt(tiles.getMaxZoom()));
        }
        return info;
    }

    private JsonNode previewManifest(GisTileSet tiles) {
        var name =
                tiles.getTileType() == GisProcessingType.TERRAIN ? "layer.json" : "manifest.json";
        var file = artifactFile(tiles, name);
        try {
            return objectMapper.readTree(file.toFile());
        } catch (JacksonException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "成果预览信息读取失败", e);
        }
    }

    /** 按经纬度取最高可用层级的最近高程节点。空值表示成果无覆盖或该节点无数据。 */
    public Integer previewElevation(Long taskId, double longitude, double latitude) {
        if (!Double.isFinite(longitude)
                || !Double.isFinite(latitude)
                || Math.abs(longitude) > 180
                || Math.abs(latitude) > 90) {
            throw new IllegalArgumentException("经纬度超出有效范围");
        }
        var tiles = readyTiles(taskId);
        if (!"HEIGHTMAP_PNG16".equals(tiles.getOutputFormat())) {
            throw new IllegalArgumentException("该成果不是高程栅格");
        }
        var manifest = previewManifest(tiles);
        var bounds = manifest.path("bounds");
        var levels = manifest.path("available");
        if (bounds.size() != 4 || !levels.isArray()) {
            throw new IllegalStateException("成果缺少范围或层级信息");
        }
        if (longitude < bounds.get(0).asDouble()
                || longitude > bounds.get(2).asDouble()
                || latitude < bounds.get(1).asDouble()
                || latitude > bounds.get(3).asDouble()) {
            return null;
        }
        for (int z = Math.min(levels.size() - 1, tiles.getMaxZoom());
                z >= tiles.getMinZoom();
                z--) {
            double span = Math.scalb(180.0, -z);
            double col = (longitude + 180) / span, row = (latitude + 90) / span;
            for (var range : levels.get(z)) {
                int endX = range.path("endX").asInt(), endY = range.path("endY").asInt();
                if (col < range.path("startX").asInt()
                        || col > endX + 1.0
                        || row < range.path("startY").asInt()
                        || row > endY + 1.0) {
                    continue;
                }
                // 节点覆盖闭区间，东、北边界仍可读取最后一列或第一行。
                int x = Math.min((int) col, endX), y = Math.min((int) row, endY);
                Path file = previewTile(tiles, z, x, y, "png");
                try {
                    var raster = readHeightmap(file);
                    int px = (int) Math.round((col - x) * (raster.getWidth() - 1));
                    int py = (int) Math.round((1.0 - (row - y)) * (raster.getHeight() - 1));
                    int raw = raster.getSample(px, py, 0);
                    return raw == 32769 ? null : (int) (short) raw;
                } catch (IOException ex) {
                    throw new ResponseStatusException(
                            HttpStatus.INTERNAL_SERVER_ERROR, "高程读取失败", ex);
                }
            }
        }
        return null;
    }

    /** 坐标按成果原有编号方案读取，扩展名须与实际格式一致。 */
    private Path previewTile(GisTileSet tiles, int z, int x, int y, String ext) {
        String expected =
                switch (tiles.getOutputFormat()) {
                    case "HEIGHTMAP_PNG16", "PNG" -> "png";
                    case "JPEG", "JPG" -> "jpg";
                    case "MVT" -> "mvt";
                    case "QUANTIZED_MESH" -> "terrain";
                    default -> throw new IllegalArgumentException("不支持该成果格式");
                };
        int offset = "MVT".equals(tiles.getOutputFormat()) ? 1 : 0;
        if (!expected.equals(ext)
                || z < 0
                || z > 30
                || z < Math.max(0, tiles.getMinZoom() - offset)
                || z > Math.max(0, tiles.getMaxZoom() - offset)) {
            throw new IllegalArgumentException("请求的瓦片格式或层级无效");
        }
        long rows = 1L << z;
        if (x < 0
                || y < 0
                || x >= ("EPSG:4326".equals(tiles.getTargetCrs()) ? 2 * rows : rows)
                || y >= rows) {
            throw new IllegalArgumentException("请求的瓦片坐标无效");
        }
        return artifactFile(tiles, z + "/" + x + "/" + y + "." + ext);
    }

    public Resource readPreviewTile(Long taskId, int z, int x, int y, String ext) {
        var tiles = readyTiles(taskId);
        Path file;
        try {
            file = previewTile(tiles, z, x, y, ext);
        } catch (ResponseStatusException e) {
            // 多幅影像的联合范围中可能有空洞，切片器只写入被源影像覆盖的瓦片。
            if (tiles.getTileType() == GisProcessingType.IMAGERY
                    && e.getCause() instanceof NoSuchFileException
                    && Files.isDirectory(storageService.resolveTiles(tiles.getOutputKey()))) {
                return null;
            }
            throw e;
        }
        if (!"HEIGHTMAP_PNG16".equals(tiles.getOutputFormat())) {
            return new FileSystemResource(file);
        }
        try {
            return new ByteArrayResource(shadeHeightmap(file, z, y));
        } catch (IOException e) {
            throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "高程瓦片读取失败", e);
        }
    }

    /** PNG16 以补码记录米制高程；无数据像素透明，东西向像元间距随纬度变化。 */
    private static byte[] shadeHeightmap(Path file, int z, int tmsY) throws IOException {
        var raster = readHeightmap(file);
        var shaded = new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB);
        double span = 180.0 / (1L << z);
        double dy = span * 111320 / 255;
        for (int row = 0; row < 256; row++) {
            double latitude = -90 + (tmsY + 1 - row / 255.0) * span;
            double dx = dy * Math.max(0.001, Math.cos(Math.toRadians(latitude)));
            for (int col = 0; col < 256; col++) {
                short h = (short) raster.getSample(col, row, 0);
                if (h == (short) 32769) {
                    continue;
                }
                int left = Math.max(0, col - 1), right = Math.min(255, col + 1);
                int up = Math.max(0, row - 1), down = Math.min(255, row + 1);
                double east =
                        (height(raster, right, row, h) - height(raster, left, row, h))
                                / ((right - left) * dx);
                double north =
                        (height(raster, col, up, h) - height(raster, col, down, h))
                                / ((down - up) * dy);
                double light =
                        (0.5 * east - 0.5 * north + 0.7071)
                                / Math.sqrt(1 + east * east + north * north);
                int gray = (int) (55 + 195 * Math.max(0, Math.min(1, light)));
                shaded.setRGB(col, row, 0xff000000 | gray * 0x010101);
            }
        }
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(shaded, "png", bytes);
        return bytes.toByteArray();
    }

    private static java.awt.image.Raster readHeightmap(Path file) throws IOException {
        var image = ImageIO.read(file.toFile());
        if (image == null
                || image.getRaster().getNumBands() != 1
                || image.getSampleModel().getSampleSize(0) != 16
                || image.getWidth() != 256
                || image.getHeight() != 256) {
            throw new IOException("高程瓦片格式无效");
        }
        return image.getRaster();
    }

    private static int height(java.awt.image.Raster raster, int x, int y, short fallback) {
        short value = (short) raster.getSample(x, y, 0);
        return value == (short) 32769 ? fallback : value;
    }

    /** 发布、归档和删除共用任务行锁，事务调用方持有锁直到完成操作。 */
    public GisProcessingTask getRequiredForUpdate(Long taskId) {
        if (taskMapper.lockActiveTask(taskId) == null) {
            throw new IllegalArgumentException("GIS处理任务不存在或已删除: " + taskId);
        }
        return getRequired(taskId);
    }

    @Transactional(rollbackFor = Exception.class)
    public void renameTask(Long taskId, String taskName) {
        String name = trimToNull(taskName);
        if (name == null || name.length() > 200) {
            throw new IllegalArgumentException("任务名称去除首尾空白后必须为1到200个字符");
        }
        getRequiredForUpdate(taskId);
        int updated =
                taskMapper.update(
                        null,
                        new LambdaUpdateWrapper<GisProcessingTask>()
                                .eq(GisProcessingTask::getId, taskId)
                                .set(GisProcessingTask::getTaskName, name)
                                .set(GisProcessingTask::getUpdateTime, LocalDateTime.now()));
        if (updated != 1) {
            throw new IllegalStateException("任务重命名失败");
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public void deleteTask(Long taskId) {
        GisProcessingTask task = getRequiredForUpdate(taskId);
        if (!task.getTaskStatus().isTerminal()) {
            throw new IllegalStateException("排队中或处理中的静态瓦片生成任务不能删除");
        }
        GisTileSet tileSet = tileSetMapper.selectByTaskId(taskId);
        if (tileSet == null) {
            throw new IllegalStateException("处理任务关联的瓦片集不存在");
        }
        if (publicationMapper.selectCount(
                        new LambdaQueryWrapper<GisPublication>()
                                .eq(GisPublication::getSourceTaskId, taskId)
                                .eq(GisPublication::getStatus, PublicationRecordService.PUBLISHED))
                > 0) {
            throw new IllegalStateException("任务存在已发布服务，请先停用服务后再删除");
        }
        List<GisTileSetArchive> archives = archiveMapper.selectAllByTaskId(taskId);
        if (archives.stream().anyMatch(archive -> !archive.getArchiveStatus().isTerminal())) {
            throw new IllegalStateException("任务正在归档，请等待归档结束后再删除");
        }
        // 文件系统不参与数据库事务；清理失败保留记录并返回错误，允许再次清理。
        storageService.deleteTaskArtifacts(task, tileSet, archives);
        archiveMapper.deleteByTaskPermanently(taskId);
        publicationMapper.deleteByTaskPermanently(taskId);
        inputMapper.delete(
                new LambdaQueryWrapper<GisProcessingInput>()
                        .eq(GisProcessingInput::getTaskId, taskId));
        if (tileSetMapper.deleteById(tileSet.getId()) != 1
                || taskMapper.deletePermanently(taskId) != 1) {
            throw new IllegalStateException("任务及瓦片集删除失败");
        }
    }

    public PageResult<List<GisProcessingTaskSummaryVO>> getTaskPage(
            Integer current,
            Integer size,
            String taskNo,
            String taskName,
            String processingType,
            String sourceType,
            String taskStatus,
            Long dataSetId,
            LocalDateTime createTimeStart,
            LocalDateTime createTimeEnd) {
        long currentPage = current == null || current < 1 ? 1L : current;
        long pageSize = size == null || size < 1 ? 10L : Math.min(size, 100);
        String normalizedTaskNo = trimToNull(taskNo);
        String normalizedTaskName = trimToNull(taskName);
        GisProcessingType normalizedProcessingType = normalizeProcessingType(processingType);
        GisInputSourceType normalizedSourceType = normalizeSourceType(sourceType);
        TaskStatus normalizedStatus = normalizeStatus(taskStatus);
        if (createTimeStart != null
                && createTimeEnd != null
                && createTimeStart.isAfter(createTimeEnd)) {
            throw new IllegalArgumentException("创建开始时间不能晚于创建结束时间");
        }

        LambdaQueryWrapper<GisProcessingTask> query =
                new LambdaQueryWrapper<GisProcessingTask>()
                        .like(
                                normalizedTaskNo != null,
                                GisProcessingTask::getTaskNo,
                                normalizedTaskNo)
                        .like(
                                normalizedTaskName != null,
                                GisProcessingTask::getTaskName,
                                normalizedTaskName)
                        .eq(
                                normalizedProcessingType != null,
                                GisProcessingTask::getProcessingType,
                                normalizedProcessingType)
                        .eq(
                                normalizedSourceType != null,
                                GisProcessingTask::getSourceType,
                                normalizedSourceType)
                        .eq(
                                normalizedStatus != null,
                                GisProcessingTask::getTaskStatus,
                                normalizedStatus)
                        .ge(
                                createTimeStart != null,
                                GisProcessingTask::getCreateTime,
                                createTimeStart)
                        .le(createTimeEnd != null, GisProcessingTask::getCreateTime, createTimeEnd)
                        .orderByDesc(GisProcessingTask::getCreateTime);
        if (dataSetId != null) {
            query.apply(
                    "EXISTS (SELECT 1 FROM ocean_gis.gis_processing_input pi "
                            + "WHERE pi.task_id = gis_processing_task.id "
                            + "AND pi.source_data_set_id = {0})",
                    dataSetId);
        }
        Page<GisProcessingTask> page =
                taskMapper.selectPage(new Page<>(currentPage, pageSize), query);
        Map<Long, String> formatsByTaskId =
                page.getRecords().isEmpty()
                        ? Map.of()
                        : tileSetMapper
                                .selectList(
                                        new LambdaQueryWrapper<GisTileSet>()
                                                .select(
                                                        GisTileSet::getTaskId,
                                                        GisTileSet::getOutputFormat)
                                                .in(
                                                        GisTileSet::getTaskId,
                                                        page.getRecords().stream()
                                                                .map(GisProcessingTask::getId)
                                                                .toList()))
                                .stream()
                                .collect(
                                        Collectors.toMap(
                                                GisTileSet::getTaskId,
                                                GisTileSet::getOutputFormat));
        List<GisProcessingTaskSummaryVO> records =
                page.getRecords().stream()
                        .map(task -> toSummary(task, formatsByTaskId.get(task.getId())))
                        .toList();
        enrichArchiveStatus(records);
        return new PageResult<>(page.getCurrent(), page.getSize(), page.getTotal(), records);
    }

    public GisProcessingTaskDetailVO getTaskDetail(Long taskId) {
        GisProcessingTask task = getRequired(taskId);
        List<GisProcessingInput> inputs = inputMapper.selectByTaskId(taskId);
        GisTileSet tileSet = tileSetMapper.selectByTaskId(taskId);
        if (tileSet == null) {
            throw new IllegalStateException("处理任务关联的瓦片集不存在: " + taskId);
        }
        var summary =
                new GisProcessingTaskDetailVO.TaskVO(
                        task.getId(),
                        task.getTaskName(),
                        task.getProcessingType(),
                        task.getTaskStatus(),
                        task.getStartTime(),
                        task.getFinishTime(),
                        failureHint(task.getTaskStatus().name(), task.getErrorMessage()));
        return new GisProcessingTaskDetailVO(
                summary,
                inputs.stream()
                        .map(
                                input ->
                                        new GisProcessingTaskDetailVO.InputVO(
                                                input.getId(),
                                                input.getInputStatus(),
                                                input.getOriginalName(),
                                                input.getExtension(),
                                                input.getSizeBytes(),
                                                failureHint(
                                                        input.getInputStatus(),
                                                        input.getErrorMessage())))
                        .toList(),
                new GisProcessingTaskDetailVO.TileSetVO(
                        tileSet.getId(), tileSet.getTileSetStatus(), tileSet.getOutputFormat()));
    }

    public void insert(GisProcessingTask task) {
        if (taskMapper.insertTask(task) != 1) {
            throw new IllegalStateException("GIS处理任务创建失败");
        }
    }

    public GisProcessingTask getRequired(Long taskId) {
        GisProcessingTask task = taskMapper.selectTaskById(taskId);
        if (task == null) {
            throw new IllegalArgumentException("GIS处理任务不存在或已删除: " + taskId);
        }
        return task;
    }

    public void markRunning(Long taskId) {
        int updated =
                taskMapper.update(
                        null,
                        new LambdaUpdateWrapper<GisProcessingTask>()
                                .eq(GisProcessingTask::getId, taskId)
                                .eq(GisProcessingTask::getTaskStatus, TaskStatus.QUEUED)
                                .set(GisProcessingTask::getTaskStatus, TaskStatus.RUNNING)
                                .set(GisProcessingTask::getStartTime, LocalDateTime.now())
                                .set(GisProcessingTask::getUpdateTime, LocalDateTime.now()));
        if (updated != 1) {
            throw new IllegalStateException("GIS处理任务无法进入运行状态: " + taskId);
        }
    }

    public void incrementCompleted(Long taskId) {
        increment(taskId, "completed_count = completed_count + 1", true);
    }

    public void incrementFailed(Long taskId) {
        increment(taskId, "failed_count = failed_count + 1", false);
    }

    private void increment(Long taskId, String countSql, boolean success) {
        int updated =
                taskMapper.update(
                        null,
                        new LambdaUpdateWrapper<GisProcessingTask>()
                                .eq(GisProcessingTask::getId, taskId)
                                .eq(GisProcessingTask::getTaskStatus, TaskStatus.RUNNING)
                                .setSql(countSql)
                                .set(GisProcessingTask::getUpdateTime, LocalDateTime.now()));
        if (updated != 1) {
            throw new IllegalStateException("GIS处理任务进度更新失败: " + taskId + ", success=" + success);
        }
    }

    @Transactional(rollbackFor = Exception.class)
    public GisProcessingTask finish(Long taskId) {
        GisProcessingTask task = getRequired(taskId);
        if (task.getCompletedCount() + task.getFailedCount() != task.getTotalCount()) {
            throw new IllegalStateException("GIS处理任务仍有未处理项，不能进入终态: " + taskId);
        }
        TaskStatus status =
                task.getFailedCount() == 0
                        ? TaskStatus.COMPLETED
                        : task.getCompletedCount() == 0
                                ? TaskStatus.FAILED
                                : TaskStatus.PARTIAL_FAILED;
        int updated =
                taskMapper.update(
                        null,
                        new LambdaUpdateWrapper<GisProcessingTask>()
                                .eq(GisProcessingTask::getId, taskId)
                                .eq(GisProcessingTask::getTaskStatus, TaskStatus.RUNNING)
                                .set(GisProcessingTask::getTaskStatus, status)
                                .set(GisProcessingTask::getFinishTime, LocalDateTime.now())
                                .set(GisProcessingTask::getUpdateTime, LocalDateTime.now()));
        if (updated != 1) {
            throw new IllegalStateException("GIS处理任务结束状态更新失败: " + taskId);
        }
        inputMapper.detachTaskFileReferences(taskId);
        task.setTaskStatus(status);
        return task;
    }

    @Transactional(rollbackFor = Exception.class)
    public void markFailed(Long taskId, String errorMessage) {
        int updated =
                taskMapper.update(
                        null,
                        new LambdaUpdateWrapper<GisProcessingTask>()
                                .eq(GisProcessingTask::getId, taskId)
                                .notIn(
                                        GisProcessingTask::getTaskStatus,
                                        TaskStatus.COMPLETED,
                                        TaskStatus.PARTIAL_FAILED,
                                        TaskStatus.FAILED)
                                .setSql(
                                        "failed_count = GREATEST(failed_count, "
                                                + "total_count - completed_count)")
                                .set(GisProcessingTask::getTaskStatus, TaskStatus.FAILED)
                                .set(
                                        GisProcessingTask::getErrorMessage,
                                        abbreviate(errorMessage, 1000))
                                .set(GisProcessingTask::getFinishTime, LocalDateTime.now())
                                .set(GisProcessingTask::getUpdateTime, LocalDateTime.now()));
        if (updated > 0) {
            inputMapper.detachTaskFileReferences(taskId);
        }
    }

    private GisProcessingTaskSummaryVO toSummary(GisProcessingTask task, String outputFormat) {
        GisProcessingTaskSummaryVO result = new GisProcessingTaskSummaryVO();
        result.setId(task.getId());
        result.setTaskNo(task.getTaskNo());
        result.setTaskName(task.getTaskName());
        result.setProcessingType(task.getProcessingType());
        result.setOutputFormat(outputFormat);
        result.setSourceType(task.getSourceType());
        result.setSourceTypeName(
                dictionaries.label("inputSourceType", task.getSourceType().name()));
        result.setPriority(task.getPriority());
        result.setTotalCount(task.getTotalCount());
        result.setCompletedCount(task.getCompletedCount());
        result.setFailedCount(task.getFailedCount());
        result.setTaskStatus(task.getTaskStatus());
        result.setErrorMessage(failureHint(task.getTaskStatus().name(), task.getErrorMessage()));
        result.setStartTime(task.getStartTime());
        result.setFinishTime(task.getFinishTime());
        result.setCreateTime(task.getCreateTime());
        result.setUpdateTime(task.getUpdateTime());
        return result;
    }

    private void enrichArchiveStatus(List<GisProcessingTaskSummaryVO> records) {
        if (records.isEmpty()) {
            return;
        }
        List<Long> taskIds = records.stream().map(GisProcessingTaskSummaryVO::getId).toList();
        Map<Long, GisTileSetArchive> archivesByTaskId =
                archiveMapper
                        .selectList(
                                new LambdaQueryWrapper<GisTileSetArchive>()
                                        .in(GisTileSetArchive::getProcessingTaskId, taskIds))
                        .stream()
                        .collect(
                                Collectors.toMap(
                                        GisTileSetArchive::getProcessingTaskId,
                                        Function.identity()));
        records.forEach(
                record -> {
                    GisTileSetArchive archive = archivesByTaskId.get(record.getId());
                    if (archive == null) {
                        record.setArchiveProgress(0);
                        record.setArchiveDownloadAvailable(false);
                        return;
                    }
                    record.setArchiveNo(archive.getArchiveNo());
                    record.setArchiveStatus(archive.getArchiveStatus());
                    record.setArchiveProgress(archiveProgress(archive));
                    record.setArchiveDownloadAvailable(
                            archive.getArchiveStatus() == TaskStatus.COMPLETED
                                    && archive.getStorageKey() != null);
                });
    }

    private Integer archiveProgress(GisTileSetArchive archive) {
        if (archive.getArchiveStatus() == TaskStatus.COMPLETED) {
            return 100;
        }
        var snapshot = progressService.getCached(archive.getArchiveNo());
        if (snapshot == null
                || snapshot.revision().epoch() != archive.getProgressEpoch()
                || snapshot.status() != archive.getArchiveStatus()) {
            return null;
        }
        return snapshot.metricPercent("PACKED_BYTES", "PACKED_FILES");
    }

    public GisProcessingParameters readParameters(GisProcessingTask task) {
        try {
            GisProcessingType type = task.getProcessingType();
            if (task.getParameterSchemaVersion() == null || task.getParameterSchemaVersion() < 2) {
                return readLegacyParameters(type, task.getParametersJson());
            }
            return switch (type) {
                case TERRAIN -> readTerrainParameters(task);
                case IMAGERY ->
                        normalizeImageryParameters(
                                task,
                                objectMapper.readValue(
                                        task.getParametersJson(),
                                        ImageryProcessingParameters.class));
                case VECTOR ->
                        objectMapper.readValue(
                                task.getParametersJson(),
                                GisProcessingParameters.VectorProcessingParameters.class);
            };
        } catch (JacksonException ex) {
            throw new IllegalStateException("处理任务参数快照无法解析: " + task.getId(), ex);
        }
    }

    private TerrainProcessingParameters readTerrainParameters(GisProcessingTask task)
            throws JacksonException {
        JsonNode parameters = objectMapper.readTree(task.getParametersJson());
        if (parameters instanceof ObjectNode objectParameters) {
            ObjectNode normalized = objectParameters.deepCopy();
            if (task.getParameterSchemaVersion() != null && task.getParameterSchemaVersion() < 5) {
                moveLegacyField(normalized, "minDepth", "minZoom");
                moveLegacyField(normalized, "maxDepth", "maxZoom");
            }
            if (task.getParameterSchemaVersion() == null || task.getParameterSchemaVersion() < 6) {
                putTextIfMissing(normalized, "targetCrs", "EPSG:4326");
                putTextIfMissing(normalized, "tileProfile", "TMS");
                putTextIfMissing(normalized, "outputFormat", "QUANTIZED_MESH");
                if ("GEODETIC".equalsIgnoreCase(normalized.path("tileProfile").asText())) {
                    normalized.put("tileProfile", "TMS");
                }
            }
            parameters = normalized;
        }
        return objectMapper.treeToValue(parameters, TerrainProcessingParameters.class);
    }

    private void putTextIfMissing(ObjectNode parameters, String name, String value) {
        if (!parameters.has(name) || parameters.path(name).asText().isBlank()) {
            parameters.put(name, value);
        }
    }

    private void moveLegacyField(ObjectNode parameters, String legacyName, String currentName) {
        if (!parameters.has(currentName) && parameters.has(legacyName)) {
            parameters.set(currentName, parameters.get(legacyName));
        }
        parameters.remove(legacyName);
    }

    private GisProcessingParameters readLegacyParameters(
            GisProcessingType type, String parametersJson) throws JacksonException {
        JsonNode json = objectMapper.readTree(parametersJson);
        return switch (type) {
            case TERRAIN -> TerrainProcessingParameters.defaults();
            case IMAGERY ->
                    new ImageryProcessingParameters(
                            "EPSG:3857",
                            "XYZ",
                            textOrDefault(json, "outputFormat", "PNG"),
                            integerOrNull(json, "minZoom"),
                            integerOrNull(json, "maxZoom"),
                            textOrDefault(json, "resampling", null),
                            booleanOrNull(json, "transparent"),
                            null);
            case VECTOR -> throw new IllegalArgumentException("该任务没有静态矢量数据与样式快照，请重新创建任务");
        };
    }

    private ImageryProcessingParameters normalizeImageryParameters(
            GisProcessingTask task, ImageryProcessingParameters parameters) {
        if (task.getParameterSchemaVersion() != null && task.getParameterSchemaVersion() >= 4) {
            return parameters;
        }
        return new ImageryProcessingParameters(
                "EPSG:3857",
                task.getParameterSchemaVersion() != null && task.getParameterSchemaVersion() >= 3
                        ? parameters.tileProfile()
                        : "XYZ",
                parameters.outputFormat(),
                parameters.minZoom(),
                parameters.maxZoom(),
                parameters.resampling(),
                parameters.transparent(),
                parameters.raster());
    }

    private String textOrDefault(JsonNode json, String field, String defaultValue) {
        JsonNode value = json.path(field);
        return value.isString() && !value.asText().isBlank() ? value.asText() : defaultValue;
    }

    private Integer integerOrNull(JsonNode json, String field) {
        JsonNode value = json.path(field);
        return value.isNumber() ? value.asInt() : null;
    }

    private Boolean booleanOrNull(JsonNode json, String field) {
        JsonNode value = json.path(field);
        return value.isBoolean() ? value.asBoolean() : null;
    }

    /** 仅输出固定业务提示，不拼接引擎异常、文件路径和参数。 */
    static String failureHint(String status, String error) {
        if (!"FAILED".equals(status) && !"PARTIAL_FAILED".equals(status)) {
            return null;
        }
        if (error != null && (error.contains("不存在") || error.contains("缺失"))) {
            return "处理所需的数据不完整，请检查输入文件后重新提交。";
        }
        if (error != null && (error.contains("格式") || error.contains("不支持"))) {
            return "数据格式或处理参数不受支持，请检查后重新提交。";
        }
        return "处理未能完成，请检查输入数据后重试。";
    }

    private GisProcessingType normalizeProcessingType(String value) {
        String normalized = upperTrimToNull(value);
        if (normalized == null) {
            return null;
        }
        try {
            dictionaries.requireItem("processingType", normalized);
            return GisProcessingType.valueOf(normalized);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("处理类型只能为 TERRAIN、IMAGERY 或 VECTOR", ex);
        }
    }

    private GisInputSourceType normalizeSourceType(String value) {
        String normalized = upperTrimToNull(value);
        if (normalized == null) {
            return null;
        }
        try {
            dictionaries.requireItem("inputSourceType", normalized);
            return GisInputSourceType.valueOf(normalized);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("输入来源只能为 UPLOAD、WORKSPACE 或 MANAGED_FILE", ex);
        }
    }

    private TaskStatus normalizeStatus(String value) {
        String normalized = upperTrimToNull(value);
        if (normalized == null) {
            return null;
        }
        try {
            dictionaries.requireItem("taskStatus", normalized);
            return TaskStatus.valueOf(normalized);
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(
                    "任务状态只能为 QUEUED、RUNNING、COMPLETED、PARTIAL_FAILED 或 FAILED", ex);
        }
    }

    private String upperTrimToNull(String value) {
        String normalized = trimToNull(value);
        return normalized == null ? null : normalized.toUpperCase(Locale.ROOT);
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private String abbreviate(String value, int maxLength) {
        return value == null || value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
