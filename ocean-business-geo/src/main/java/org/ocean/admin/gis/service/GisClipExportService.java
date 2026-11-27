package org.ocean.admin.gis.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.entity.GisDataSet;
import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.dto.GisFileQuery;
import org.ocean.admin.gis.mapper.GisDataSetMapper;
import org.ocean.admin.gis.processing.GisProcessingType;
import org.ocean.admin.gis.processing.config.GisProcessingProperties;
import org.ocean.admin.gis.vo.GisFileMetaVO;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 根据数据集类别组织裁剪输入，生成可通过一次性令牌下载的临时成果。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class GisClipExportService {

    /** 单次请求允许上传的裁剪边界文件大小上限。 */
    private static final long MAX_UPLOAD_BYTES = 20L * 1024 * 1024;

    /** 待下载产物保留时长；超时未下载连同临时文件一并清理。 */
    private static final java.time.Duration DURATION = java.time.Duration.ofMinutes(30);

    private final GisDataSetMapper dataSetMapper;
    private final FileMetaService fileMetas;
    private final FileGroupService fileGroups;
    private final VectorResourceService vectorResources;
    private final GeoPackageStore geoPackages;
    private final EpsgService epsg;
    private final GdalDatasetReader reader;
    private final GisStorageService storage;
    private final GisProcessingProperties properties;
    private final ObjectMapper json;

    /** 活跃的下载令牌；进程内保存即可，令牌随临时文件一同失效。 */
    private final Map<String, PendingClip> pending = new ConcurrentHashMap<>();

    /** 已生成待下载的临时裁剪产物。 */
    public record PendingClip(Path file, String fileName, long sizeBytes, long expiresAt) { }

    /** 提交裁剪导出：解析裁剪边界、筛选相交源文件并等待工作进程完成。 */
    public ObjectNode clipExport(Long dataSetId, MultipartFile upload, String targetCrs,
                                 Double west, Double south, Double east, Double north,
                                 Runnable heartbeat) throws IOException {
        if (dataSetId == null) throw new IllegalArgumentException("数据集ID不能为空");
        GisDataSet dataSet = dataSetMapper.selectById(dataSetId);
        if (dataSet == null) throw new IllegalArgumentException("数据集不存在或已删除: " + dataSetId);
        String rasterOutputCrs = GisProcessingType.VECTOR.categoryId().equals(dataSet.getCategoryId())
                ? null : epsg.rasterOutputCode(targetCrs);
        boolean hasBounds = west != null || south != null || east != null || north != null;
        if (hasBounds && (west == null || south == null || east == null || north == null))
            throw new IllegalArgumentException("框选裁剪必须同时提供四个坐标");
        if (upload == null || upload.isEmpty()) {
            if (!hasBounds) throw new IllegalArgumentException("请上传裁剪边界文件或提供框选范围");
            return clipByBounds(dataSet, rasterOutputCrs, west, south, east, north, heartbeat);
        }
        if (hasBounds) throw new IllegalArgumentException("上传裁剪文件与框选范围只能选择一种方式");
        if (upload.getSize() > MAX_UPLOAD_BYTES) throw new IllegalArgumentException("裁剪边界文件超过 20MB 上限");
        String name = upload.getOriginalFilename() == null ? "" : upload.getOriginalFilename().trim();
        if (!(name.toLowerCase(Locale.ROOT).endsWith(".geojson") || name.toLowerCase(Locale.ROOT).endsWith(".json")))
            throw new IllegalArgumentException("裁剪边界仅支持 GeoJSON 文件（.geojson / .json）");
        return clipByGeometry(dataSet, upload, rasterOutputCrs, false, heartbeat);
    }

    /** 框选矩形转成临时 GeoJSON 后走同一裁剪链路。 */
    private ObjectNode clipByBounds(GisDataSet dataSet, String targetCrs, double west, double south, double east,
                                    double north, Runnable heartbeat) throws IOException {
        validateLongitudeSpan(west, east);
        if (!Double.isFinite(north) || !Double.isFinite(south) || north <= south
                || north > 90 || south < -90 || west == east || Math.abs(west) > 180 || Math.abs(east) > 180)
            throw new IllegalArgumentException("框选经纬度范围无效");
        // 与上传边界统一为 FeatureCollection 结构，外包矩形提取与工作进程读取共用一套语义。
        String polygon = "{\"type\":\"FeatureCollection\",\"features\":[{\"type\":\"Feature\","
                + "\"properties\":{},\"geometry\":{\"type\":\"Polygon\",\"coordinates\":[[[" +
                west + "," + south + "],[" + east + "," + south + "],[" + east + "," + north + "],[" +
                west + "," + north + "],[" + west + "," + south + "]]]}}]}";
        String name = "clip-" + dataSet.getId() + "-" + System.currentTimeMillis() + ".geojson";
        MultipartFileAdapter upload = new MultipartFileAdapter(name,
                polygon.getBytes(StandardCharsets.UTF_8));
        return clipByGeometry(dataSet, upload, targetCrs, true, heartbeat);
    }

    /** 上传 GeoJSON 的裁剪入口：解析、筛选源文件并驱动工作进程。 */
    private ObjectNode clipByGeometry(GisDataSet dataSet, MultipartFile upload, String targetCrs,
                                      boolean rectangle, Runnable heartbeat) throws IOException {
        JsonNode collection;
        try (InputStream stream = upload.getInputStream()) {
            collection = json.readTree(stream.readAllBytes());
        } catch (IOException | RuntimeException ex) {
            throw new IllegalArgumentException("裁剪边界不是有效的 GeoJSON 文件");
        }
        boolean vector = GisProcessingType.VECTOR.categoryId().equals(dataSet.getCategoryId());
        validateLongitudeSpanOf(collection);
        if (!rectangle) {
            if (collection.hasNonNull("crs")) throw new IllegalArgumentException("裁剪边界必须使用 WGS84 经纬度");
            for (JsonNode feature : collection.path("features")) {
                JsonNode geometry = feature.path("geometry");
                if (!java.util.Set.of("LineString", "MultiLineString", "Polygon", "MultiPolygon")
                        .contains(geometry.path("type").asText())) {
                    throw new IllegalArgumentException("请使用线或面作为裁剪边界");
                }
                validateBoundaryEdges(geometry.path("coordinates"));
            }
        }
        if (!vector) collection = GdalClipExporter.polygonizeBoundary(collection, json);
        Path directory = null;
        try {
            Path root = storage.resolveKey("runtime/clip-exports");
            Files.createDirectories(root);
            directory = Files.createTempDirectory(root, "clip-");
            Path workDirectory = Files.createDirectory(directory.resolve("work"));
            Path cutline = workDirectory.resolve("upload.geojson");
            json.writeValue(cutline.toFile(), collection);
            Path staged = Files.createDirectory(workDirectory.resolve("source"));
            Path output = directory.resolve(vector ? "clip-output.geojson" : "clip-output");
            ObjectNode request = json.createObjectNode()
                    .put("packageOperation", vector ? "VECTOR_CLIP_EXPORT" : "CLIP_EXPORT");
            if (vector) request.put("rectangle", rectangle);
            else request.put("targetCrs", targetCrs);
            var inputs = request.putArray("inputs");
            // Worker 会统计同一目录的暂存文件与输出，源文件准备阶段也使用同一限额。
            long remainingBytes = properties.getGdalMaxOutputBytes() - Files.size(cutline);
            if (vector) {
                var sources = vectorResources.clipSources(dataSet.getId());
                if (sources.isEmpty()) throw new IllegalArgumentException("数据集没有可裁剪的原始矢量快照，请先完成文件组解析");
                for (var source : sources) {
                    Path target = staged.resolve(source.getId() + ".gpkg");
                    String key = storage.vectorKey(dataSet.getId(), source.getId(), "gpkg");
                    if (!key.equals(source.getStorageKey())) {
                        throw new IllegalArgumentException("原始矢量快照的存储键不符合当前目录规范，请检查资产迁移状态");
                    }
                    remainingBytes -= stageSource(geoPackages.path(key), target, remainingBytes);
                    JsonNode definition = json.readTree(source.getDefinitionJson());
                    ObjectNode input = inputs.addObject().put("path", target.toString())
                            .put("fileId", source.getSourceFileId().toString())
                            .put("format", definition.path("sourceFormat").asText());
                    var layers = input.putArray("layers");
                    for (JsonNode layer : definition.path("layers")) {
                        layers.addObject().put("name", layer.path("name").asText())
                                .put("table", layer.path("table").asText())
                                .set("sourceCrs", layer.path("sourceCrs"));
                    }
                }
            } else {
                List<GisFileMeta> sources = selectRasterSources(dataSet.getId(), collection);
                if (sources.isEmpty()) throw new IllegalArgumentException("所选范围内没有有效栅格数据");
                for (GisFileMeta source : sources) {
                    Path groupDirectory = Files.createDirectory(staged.resolve(source.getFileGroupId().toString()));
                    Path entry = null;
                    // 以文件组内名称暂存源文件和登记的掩膜、定位配件，供 GDAL 按原有命名读取。
                    for (GisFileMeta member : fileGroups.members(source.getFileGroupId())) {
                        String name = member.getMemberPath();
                        String extension = GisFileFormat.extension(name);
                        if (!GisFileFormat.GEOTIFF.acceptsMember(name) || "ovr".equals(extension) || "tab".equals(extension)) continue;
                        Path target = groupDirectory.resolve(GdalDatasetReader.memberPath(name));
                        Files.createDirectories(target.getParent());
                        remainingBytes -= stageSource(fileMetas.resolveSourcePath(member), target, remainingBytes);
                        if (source.getId().equals(member.getId())) entry = target;
                    }
                    if (entry == null) throw new IllegalArgumentException("栅格文件组入口不可读取，请检查文件组");
                    var group = fileGroups.getRequired(source.getFileGroupId());
                    ObjectNode input = inputs.addObject().put("path", entry.toString());
                    String options = group.getReadOptionsJson();
                    if (options != null && !options.isBlank()) input.set("options", json.readTree(options));
                }
            }
            request.putObject("cutline").put("file", cutline.toString());
            JsonNode result = reader.executeClipExport(workDirectory, output, request, heartbeat, stage -> { });
            String token = UUID.randomUUID().toString().replace("-", "");
            String suffix = vector ? ".geojson" : result.path("rasterCount").asInt() > 1 ? ".zip" : ".tif";
            String fileName = dataSet.getDataSetName() + "-裁剪导出-" + token.substring(0, 8) + suffix;
            long sizeBytes = Files.size(output);
            pending.put(token, new PendingClip(output, fileName, sizeBytes, System.currentTimeMillis() + DURATION.toMillis()));
            ObjectNode submission = json.createObjectNode().put("clipToken", token).put("fileName", fileName)
                    .put("sizeBytes", sizeBytes).put("sourceCount", result.path("sourceCount").asInt());
            if (vector) return submission.put("featureCount", result.path("featureCount").asLong());
            submission.put("targetCrs", targetCrs).put("rasterCount", result.path("rasterCount").asInt());
            if (result.has("width")) {
                submission.put("width", result.path("width").asInt()).put("height", result.path("height").asInt());
            }
            return submission;
        } catch (IOException ex) {
            cleanupDirectory(directory);
            throw ex;
        } catch (RuntimeException ex) {
            cleanupDirectory(directory);
            throw ex;
        }
    }

    /** 同盘使用硬链接，跨盘复制。工作进程只读取当前会话内的暂存源。 */
    private long stageSource(Path source, Path target, long remainingBytes) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) || !Files.isReadable(source)) {
            throw new IllegalArgumentException("裁剪数据源已失效或不可读取，请检查文件组");
        }
        if (Files.size(source) > remainingBytes) {
            throw new IllegalArgumentException("裁剪暂存文件超过空间限额，请缩小裁剪范围或减少数据集内的源文件");
        }
        try {
            Files.createLink(target, source);
        } catch (IOException | UnsupportedOperationException | SecurityException linkFailure) {
            try (InputStream input = Files.newInputStream(source, LinkOption.NOFOLLOW_LINKS);
                 OutputStream output = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                byte[] buffer = new byte[1024 * 1024];
                long copied = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    if (count > remainingBytes - copied) {
                        throw new IllegalArgumentException("裁剪暂存文件超过空间限额，请减少数据集内的源文件");
                    }
                    output.write(buffer, 0, count);
                    copied += count;
                }
                return copied;
            }
        }
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("裁剪数据源不是普通文件");
        }
        long size = Files.size(target);
        if (size > remainingBytes) {
            throw new IllegalArgumentException("裁剪暂存文件超过空间限额，请减少数据集内的源文件");
        }
        return size;
    }

    /** 裁剪失败时立即清理整个临时目录；成功时目录保留到令牌过期或下载完成。 */
    private void cleanupDirectory(Path directory) {
        if (directory == null) return;
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } catch (IOException ex) {
            log.warn("裁剪导出临时目录清理失败: {}", directory, ex);
        }
    }

    /** 用空间元数据的矩形范围筛选数据集内与裁剪边界相交的 GeoTIFF 入口文件。 */
    private List<GisFileMeta> selectRasterSources(Long dataSetId, JsonNode collection) {
        // envelopeOf 返回 {west, east, south, north}，按下标对应装配查询条件。
        double[] bounds = envelopeOf(collection);
        GisFileQuery query = new GisFileQuery();
        query.setDataSetId(dataSetId);
        query.setWest(bounds[0]);
        query.setEast(bounds[1]);
        query.setSouth(bounds[2]);
        query.setNorth(bounds[3]);
        query.setSpatialRelation("INTERSECTS");
        Map<Long, GisFileMeta> entries = new LinkedHashMap<>();
        // 逐页拉全量：命中文件不设数量上限，超出单页时翻页直到取完。
        for (int current = 1; ; current++) {
            query.setCurrent(current);
            query.setSize(100);
            var page = fileMetas.getFileMetaPage(query);
            for (var record : page.getRecords()) {
                if (!"RETAINED".equals(record.getRawRetention()) || !"READY".equals(record.getFileStatus())) continue;
                if (!"tif".equalsIgnoreCase(record.getExtension()) && !"tiff".equalsIgnoreCase(record.getExtension())) continue;
                if (record.getFileGroupId() == null) continue;
                entries.putIfAbsent(record.getFileGroupId(), toEntity(record));
            }
            int fetched = (current - 1) * 100 + page.getRecords().size();
            if (page.getRecords().isEmpty() || fetched >= page.getTotal()) break;
        }
        return new ArrayList<>(entries.values());
    }

    /** 分页 VO 转回实体，供 resolveSourcePath 解析受控源路径。 */
    private GisFileMeta toEntity(GisFileMetaVO record) {
        GisFileMeta meta = new GisFileMeta();
        meta.setId(record.getId());
        meta.setDataSetId(record.getDataSetId());
        meta.setFileGroupId(record.getFileGroupId());
        meta.setMemberPath(record.getMemberPath());
        meta.setSourceType(record.getSourceType());
        meta.setWorkspaceCode(record.getWorkspaceCode());
        meta.setRelativePath(record.getRelativePath());
        meta.setSourceModifiedAt(record.getSourceModifiedAt());
        meta.setOriginalName(record.getOriginalName());
        meta.setStorageKey(record.getStorageKey());
        meta.setStorageType(record.getStorageType());
        meta.setExtension(record.getExtension());
        meta.setRawRetention(record.getRawRetention());
        meta.setFileStatus(record.getFileStatus());
        return meta;
    }

    /** 裁剪边界整体外包矩形；跨 180° 经线的几何在标准经度区间不连续，明确拒绝。 */
    private double[] envelopeOf(JsonNode collection) {
        double west = Double.POSITIVE_INFINITY, east = Double.NEGATIVE_INFINITY;
        double south = Double.POSITIVE_INFINITY, north = Double.NEGATIVE_INFINITY;
        for (JsonNode feature : collection.path("features")) {
            JsonNode geometry = feature.path("geometry");
            String type = geometry.path("type").asText("");
            if (type.equals("Point") || type.equals("MultiPoint"))
                throw new IllegalArgumentException("裁剪边界不支持点要素，请提供面或线");
            double[] bounds = {west, east, south, north};
            for (JsonNode ring : geometry.path("coordinates")) collect(ring, bounds);
            west = bounds[0]; east = bounds[1]; south = bounds[2]; north = bounds[3];
        }
        return new double[]{west, east, south, north};
    }

    /** 上传的边界须用标准经纬度，跨日期变更线的边须先拆分。 */
    private void validateBoundaryEdges(JsonNode coordinates) {
        double previousLongitude = Double.NaN;
        for (JsonNode child : coordinates) {
            if (child.isArray() && child.size() >= 2 && child.get(0).isNumber() && child.get(1).isNumber()) {
                double longitude = child.get(0).asDouble();
                double latitude = child.get(1).asDouble();
                if (!Double.isFinite(longitude) || Math.abs(longitude) > 180
                        || !Double.isFinite(latitude) || Math.abs(latitude) > 90) {
                    throw new IllegalArgumentException("裁剪边界必须使用有效的 WGS84 经纬度");
                }
                if (Math.abs(longitude - previousLongitude) > 180) {
                    throw new IllegalArgumentException("裁剪范围跨越 180° 经线，请拆分为两个范围分别导出");
                }
                previousLongitude = longitude;
            } else {
                validateBoundaryEdges(child);
            }
        }
    }

    private void collect(JsonNode node, double[] bounds) {
        if (node.isArray() && node.size() >= 2 && node.get(0).isNumber()) {
            double x = node.get(0).asDouble(), y = node.get(1).asDouble();
            bounds[0] = Math.min(bounds[0], x);
            bounds[1] = Math.max(bounds[1], x);
            bounds[2] = Math.min(bounds[2], y);
            bounds[3] = Math.max(bounds[3], y);
            return;
        }
        for (JsonNode child : node) collect(child, bounds);
    }

    private void validateLongitudeSpanOf(JsonNode collection) {
        double[] bounds = envelopeOf(collection);
        validateLongitudeSpan(bounds[0], bounds[1]);
    }

    /** 上传几何或框选范围跨 180° 经线时明确报错，提示拆分范围。 */
    private void validateLongitudeSpan(double west, double east) {
        if (!Double.isFinite(west) || !Double.isFinite(east))
            throw new IllegalArgumentException("裁剪范围没有可识别的经纬度坐标");
        if (east < west) throw new IllegalArgumentException("裁剪范围跨越 180° 经线，请拆分为两个范围分别导出");
    }

    /** 按令牌取出待下载产物；取出即删除，保证每个令牌只可下载一次。 */
    public PendingClip take(String token) {
        PendingClip clip = pending.remove(token);
        if (clip == null) throw new IllegalArgumentException("裁剪导出结果不存在或已失效，请重新提交");
        return clip;
    }

    /** 下载结束后删除产物及其临时目录；失败时保留给过期清理兜底。 */
    public void discard(PendingClip clip) {
        try {
            cleanupDirectory(clip.file().getParent());
        } catch (RuntimeException ex) {
            log.warn("裁剪导出文件下载后清理失败: {}", clip.file(), ex);
        }
    }

    /** 清理过期令牌对应的临时文件；调用方下载完成后也会删除产物。 */
    public void cleanupExpired() {
        long now = System.currentTimeMillis();
        for (var entry : pending.entrySet()) {
            if (entry.getValue().expiresAt > now) continue;
            PendingClip clip = pending.remove(entry.getKey());
            if (clip == null) continue;
            cleanupDirectory(clip.file().getParent());
        }
    }

    /** 上传适配器：把框选矩形包装成与真实上传一致的读取接口。 */
    private record MultipartFileAdapter(String name, byte[] content) implements MultipartFile {
        @Override public String getName() { return "clip"; }
        @Override public String getOriginalFilename() { return name; }
        @Override public String getContentType() { return "application/geo+json"; }
        @Override public boolean isEmpty() { return content.length == 0; }
        @Override public long getSize() { return content.length; }
        @Override public byte[] getBytes() { return content; }
        @Override public InputStream getInputStream() { return new java.io.ByteArrayInputStream(content); }
        @Override public void transferTo(java.io.File target) throws IOException {
            Files.write(target.toPath(), content);
        }
    }
}
