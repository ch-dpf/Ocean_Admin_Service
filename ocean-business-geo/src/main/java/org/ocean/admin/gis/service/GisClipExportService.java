package org.ocean.admin.gis.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.entity.GisDataSet;
import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.entity.GisFileGroup;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.entity.GisVectorResource;
import org.ocean.admin.gis.mapper.GisDataSetMapper;
import org.ocean.admin.gis.mapper.GisFileMetaMapper;
import org.ocean.admin.gis.processing.GisProcessingType;
import org.ocean.admin.gis.processing.config.GisProcessingProperties;
import org.ocean.admin.gis.processing.input.ControlledWorkspaceResolver;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/** 按同一边界预览源文件并裁剪，空间匹配由隔离进程读取源文件完成。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class GisClipExportService {
    private static final long MAX_BOUNDARY_BYTES = 20L * 1024 * 1024;
    private static final long MAX_PREVIEW_BYTES = 64L * 1024 * 1024;
    private static final int MAX_PREVIEWS = 64;
    private static final Duration PREVIEW_TIMEOUT = Duration.ofSeconds(50);
    private static final Duration PREVIEW_TTL = Duration.ofMinutes(10);
    private static final Duration DOWNLOAD_TTL = Duration.ofMinutes(30);

    private final GisDataSetMapper dataSetMapper;
    private final GisFileMetaMapper files;
    private final FileGroupService fileGroups;
    private final VectorResourceService vectorResources;
    private final GeoPackageStore geoPackages;
    private final ControlledWorkspaceResolver workspace;
    private final EpsgService epsg;
    private final GdalDatasetReader reader;
    private final GisStorageService storage;
    private final GisProcessingProperties properties;
    private final ObjectMapper json;
    private final PlatformTransactionManager transactions;

    private final Semaphore previewSlots = new Semaphore(2);
    private final Map<String, Preview> previews = new LinkedHashMap<>();
    private final Map<String, PendingClip> pending = new ConcurrentHashMap<>();

    public record PendingClip(Path file, String fileName, long sizeBytes, long expiresAt) {}

    private record Boundary(byte[] content, boolean rectangle, boolean crossesDateline) {}

    private record Preview(
            Long dataSetId,
            Long operatorId,
            boolean vector,
            Boundary boundary,
            Map<Long, SourceVersion> matches,
            long expiresAt) {}

    private record Candidate(
            GisFileMeta entry,
            GisFileGroup group,
            List<GisFileMeta> members,
            GisVectorResource resource) {}

    private record SourceVersion(Long sourceId, Long revision, List<SourceFile> members) {}

    private record ClipSource(
            GisFileMeta entry, SourceVersion version, JsonNode options, JsonNode definition) {}

    /** 版本同时约束登记修订和物理文件，硬链接或复制前后都可复核。 */
    private record SourceFile(
            Path path,
            Path relativePath,
            long size,
            FileTime modifiedAt,
            Object fileKey,
            String workspaceSha256) {
        void verify() throws IOException {
            BasicFileAttributes current =
                    Files.readAttributes(
                            path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!current.isRegularFile()
                    || current.size() != size
                    || !current.lastModifiedTime().equals(modifiedAt)
                    || !Objects.equals(current.fileKey(), fileKey)) {
                throw new IOException("源文件已变化");
            }
        }
    }

    /** 一次遍历候选源，返回全部命中项及各自的文件版本。 */
    public ObjectNode preview(
            Long dataSetId,
            Long operatorId,
            MultipartFile upload,
            Double west,
            Double south,
            Double east,
            Double north)
            throws IOException {
        if (!previewSlots.tryAcquire()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "范围查询繁忙，请稍后重试");
        }
        long deadline = System.nanoTime() + PREVIEW_TIMEOUT.toNanos();
        Runnable heartbeat =
                () -> {
                    if (Thread.currentThread().isInterrupted() || System.nanoTime() >= deadline) {
                        throw new ResponseStatusException(
                                HttpStatus.GATEWAY_TIMEOUT, "范围查询超时，请稍后重试");
                    }
                };
        Path directory = null;
        try {
            GisDataSet dataSet = dataSet(dataSetId);
            boolean vector = isVector(dataSet);
            Boundary boundary = boundary(upload, west, south, east, north, vector);
            List<Candidate> candidates = candidates(dataSetId, vector, null);
            if (candidates.size() > properties.getDataSetMaxInputGroups()) {
                throw new IllegalArgumentException("数据集的裁剪来源过多，请减少同一数据集内的文件");
            }

            directory = Files.createTempDirectory(runtimeRoot(), "preview-");
            ObjectNode request = request(directory, boundary, vector, true);
            ArrayNode inputs = (ArrayNode) request.path("inputs");
            ObjectNode response = json.createObjectNode();
            ArrayNode skipped = response.putArray("skipped");
            Map<String, ClipSource> prepared = new LinkedHashMap<>();
            long remainingBytes = properties.getGdalMaxOutputBytes() - boundary.content().length;
            for (Candidate candidate : candidates) {
                heartbeat.run();
                GisFileGroup group = candidate.group();
                if (group != null && !"COMPLETE".equals(group.getAssemblyStatus())) {
                    String reason =
                            switch (Objects.toString(group.getErrorCode(), "")) {
                                case "MISSING_CRS" -> "源文件缺少坐标系，请检查文件组读取配置";
                                case "MISSING_GEOLOCATION" -> "源文件缺少空间定位信息";
                                default -> "文件组缺件或解析受阻，请检查文件组状态";
                            };
                    addSkipped(skipped, candidate.entry(), reason);
                    continue;
                }
                try {
                    ClipSource source = resolve(candidate);
                    ObjectNode input = json.createObjectNode();
                    remainingBytes -=
                            stageInput(directory, source, input, remainingBytes, false, heartbeat);
                    inputs.add(input);
                    prepared.put(source.entry().getId().toString(), source);
                } catch (ControlledWorkspaceResolver.SourceException ex) {
                    addSkipped(skipped, candidate.entry(), ex.getMessage());
                } catch (IOException | IllegalArgumentException ex) {
                    addSkipped(skipped, candidate.entry(), "源文件或读取配置不可用，请检查文件组");
                    log.debug("裁剪预览未能准备来源: fileId={}", candidate.entry().getId(), ex);
                }
            }
            long stagedBytes =
                    properties.getGdalMaxOutputBytes() - boundary.content().length - remainingBytes;
            JsonNode result;
            try {
                result = reader.executeClipPreview(directory, request, stagedBytes, heartbeat);
            } catch (GdalDatasetReader.ReaderException ex) {
                heartbeat.run();
                throw ex;
            }
            heartbeat.run();
            for (JsonNode item : result.path("skipped")) {
                ClipSource source = prepared.get(item.path("id").asText());
                if (source != null) {
                    addSkipped(skipped, source.entry(), item.path("reason").asText());
                }
            }
            Map<Long, SourceVersion> matches = new LinkedHashMap<>();
            ArrayNode records = response.putArray("records");
            long totalSize = 0;
            for (JsonNode id : result.path("matched")) {
                ClipSource source = prepared.get(id.asText());
                if (source == null) {
                    throw new IllegalStateException("范围查询返回了未知来源");
                }
                try {
                    for (SourceFile member : source.version().members()) {
                        member.verify();
                    }
                } catch (IOException ex) {
                    addSkipped(skipped, source.entry(), "源文件在查询期间发生变化，请检查文件组");
                    continue;
                }
                GisFileMeta entry = source.entry();
                matches.put(entry.getId(), source.version());
                records.addObject()
                        .put("id", entry.getId().toString())
                        .put("originalName", entry.getOriginalName())
                        .put("extension", entry.getExtension())
                        .put("sizeBytes", entry.getSizeBytes().toString());
                totalSize = Math.addExact(totalSize, entry.getSizeBytes());
            }
            response.put("total", matches.size()).put("totalSize", Long.toString(totalSize));
            if (boundary.crossesDateline()) {
                return response.putNull("previewToken")
                        .put("exportRestriction", "跨 180° 经线的框选请拆分后分别裁剪导出");
            }
            if (matches.isEmpty()) {
                return response.putNull("previewToken");
            }
            String token = UUID.randomUUID().toString().replace("-", "");
            storePreview(
                    token,
                    new Preview(
                            dataSetId,
                            operatorId,
                            vector,
                            boundary,
                            matches,
                            System.currentTimeMillis() + PREVIEW_TTL.toMillis()));
            return response.put("previewToken", token);
        } finally {
            try {
                cleanupDirectory(directory);
            } finally {
                previewSlots.release();
            }
        }
    }

    /** 只裁剪预览锁定的来源与边界，任一来源失效时要求重新查询。 */
    public ObjectNode clipExport(Long dataSetId, Long operatorId, String token, String targetCrs)
            throws IOException {
        Preview preview;
        synchronized (previews) {
            preview = previews.get(token);
        }
        if (preview == null
                || preview.expiresAt() <= System.currentTimeMillis()
                || !preview.dataSetId().equals(dataSetId)
                || !preview.operatorId().equals(operatorId)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "命中文件预览已失效，请重新查询");
        }
        GisDataSet dataSet = dataSet(dataSetId);
        if (preview.vector() != isVector(dataSet)) {
            throw sourceChanged();
        }
        String rasterOutputCrs = preview.vector() ? null : epsg.rasterOutputCode(targetCrs);
        List<ClipSource> sources = currentSources(preview);
        Path directory = Files.createTempDirectory(runtimeRoot(), "clip-");
        boolean succeeded = false;
        try {
            Path work = Files.createDirectory(directory.resolve("work"));
            ObjectNode request = request(work, preview.boundary(), preview.vector(), false);
            if (!preview.vector()) {
                request.put("targetCrs", rasterOutputCrs);
            }
            ArrayNode inputs = (ArrayNode) request.path("inputs");
            long remainingBytes =
                    properties.getGdalMaxOutputBytes() - preview.boundary().content().length;
            Runnable heartbeat = () -> {};
            for (ClipSource source : sources) {
                try {
                    remainingBytes -=
                            stageInput(
                                    work,
                                    source,
                                    inputs.addObject(),
                                    remainingBytes,
                                    true,
                                    heartbeat);
                } catch (IOException ex) {
                    currentSources(preview);
                    throw ex;
                }
            }
            long copiedBytes =
                    properties.getGdalMaxOutputBytes()
                            - preview.boundary().content().length
                            - remainingBytes;
            Path output =
                    directory.resolve(preview.vector() ? "clip-output.geojson" : "clip-output");
            JsonNode result;
            try {
                result =
                        reader.executeClipExport(
                                work, output, request, copiedBytes, heartbeat, stage -> {});
            } catch (GdalDatasetReader.ReaderException ex) {
                currentSources(preview);
                throw ex;
            }
            currentSources(preview);
            String clipToken = UUID.randomUUID().toString().replace("-", "");
            String suffix = ".tif";
            if (preview.vector()) {
                suffix = ".geojson";
            } else if (result.path("rasterCount").asInt() > 1) {
                suffix = ".zip";
            }
            String fileName =
                    dataSet.getDataSetName() + "-裁剪导出-" + clipToken.substring(0, 8) + suffix;
            long size = Files.size(output);
            ObjectNode response =
                    json.createObjectNode()
                            .put("clipToken", clipToken)
                            .put("fileName", fileName)
                            .put("sizeBytes", size)
                            .put("sourceCount", result.path("sourceCount").asInt());
            if (preview.vector()) {
                response.put("featureCount", result.path("featureCount").asLong());
            } else {
                response.put("targetCrs", rasterOutputCrs)
                        .put("rasterCount", result.path("rasterCount").asInt());
                if (result.has("width")) {
                    response.put("width", result.path("width").asInt())
                            .put("height", result.path("height").asInt());
                }
            }
            pending.put(
                    clipToken,
                    new PendingClip(
                            output,
                            fileName,
                            size,
                            System.currentTimeMillis() + DOWNLOAD_TTL.toMillis()));
            succeeded = true;
            return response;
        } finally {
            if (!succeeded) {
                cleanupDirectory(directory);
            }
        }
    }

    private List<ClipSource> currentSources(Preview preview) {
        List<ClipSource> current = new ArrayList<>();
        for (Candidate candidate :
                candidates(preview.dataSetId(), preview.vector(), preview.matches().keySet())) {
            try {
                ClipSource source = resolve(candidate);
                if (!source.version().equals(preview.matches().get(source.entry().getId()))) {
                    throw sourceChanged();
                }
                current.add(source);
            } catch (IOException | IllegalArgumentException ex) {
                throw sourceChanged();
            }
        }
        if (current.size() != preview.matches().size()) {
            throw sourceChanged();
        }
        return current;
    }

    /** 在短事务内固定组修订和配件清单，文件读取在事务外执行。 */
    private List<Candidate> candidates(Long dataSetId, boolean vector, Set<Long> selected) {
        TransactionTemplate reads = new TransactionTemplate(transactions);
        reads.setReadOnly(true);
        reads.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return reads.execute(status -> readCandidates(dataSetId, vector, selected));
    }

    /** 登记数据只用于限定当前数据集、入口和配件，裁剪不读取已存轮廓。 */
    private List<Candidate> readCandidates(Long dataSetId, boolean vector, Set<Long> selected) {
        Map<Long, GisFileMeta> entries = new LinkedHashMap<>();
        Map<Long, List<GisFileMeta>> members = new LinkedHashMap<>();
        for (GisFileMeta file : files.selectDataSetProcessingFiles(dataSetId)) {
            entries.put(file.getId(), file);
            if (file.getFileGroupId() != null) {
                members.computeIfAbsent(file.getFileGroupId(), id -> new ArrayList<>()).add(file);
            }
        }
        List<Candidate> result = new ArrayList<>();
        if (vector) {
            for (GisVectorResource resource : vectorResources.clipSources(dataSetId)) {
                Long fileId = resource.getSourceFileId();
                if ((selected == null || selected.contains(fileId))
                        && entries.containsKey(fileId)) {
                    result.add(new Candidate(entries.get(fileId), null, List.of(), resource));
                }
            }
        } else {
            for (GisFileGroup group : fileGroups.clipRasterGroups(dataSetId)) {
                Long fileId = group.getEntryFileId();
                if ((selected == null || selected.contains(fileId))
                        && entries.containsKey(fileId)) {
                    result.add(
                            new Candidate(
                                    entries.get(fileId),
                                    group,
                                    members.getOrDefault(group.getId(), List.of()),
                                    null));
                }
            }
        }
        return result;
    }

    private ClipSource resolve(Candidate candidate) throws IOException {
        GisFileMeta entry = candidate.entry();
        if (candidate.resource() != null) {
            GisVectorResource resource = candidate.resource();
            String key = storage.vectorKey(resource.getDataSetId(), resource.getId(), "gpkg");
            if (!key.equals(resource.getStorageKey())) {
                throw new IllegalArgumentException("原始矢量快照存储键无效");
            }
            SourceFile file =
                    sourceFile(geoPackages.path(key), Path.of(resource.getId() + ".gpkg"), null);
            return new ClipSource(
                    entry,
                    new SourceVersion(resource.getId(), resource.getDataVersion(), List.of(file)),
                    null,
                    json.readTree(resource.getDefinitionJson()));
        }
        GisFileGroup group = candidate.group();
        if (!"COMPLETE".equals(group.getAssemblyStatus())
                || !"READY".equals(entry.getFileStatus())
                || !Objects.equals(group.getId(), entry.getFileGroupId())
                || !GisFileFormat.GEOTIFF
                        .entryExtensions()
                        .contains(GisFileFormat.extension(entry.getMemberPath()))) {
            throw new IllegalArgumentException("栅格文件组入口不可读取");
        }
        List<SourceFile> sources = new ArrayList<>();
        sources.add(sourceFile(entry));
        for (GisFileMeta member : candidate.members()) {
            if (entry.getId().equals(member.getId())
                    || !GisFileFormat.GEOTIFF.acceptsMember(member.getMemberPath())) {
                continue;
            }
            String extension = GisFileFormat.extension(member.getMemberPath());
            if ("ovr".equals(extension) || "tab".equals(extension)) {
                continue;
            }
            sources.add(sourceFile(member));
        }
        return new ClipSource(
                entry,
                new SourceVersion(group.getId(), group.getInputRevision(), List.copyOf(sources)),
                group.getReadOptionsJson() == null
                        ? null
                        : json.readTree(group.getReadOptionsJson()),
                null);
    }

    private SourceFile sourceFile(GisFileMeta member) {
        String checksum = null;
        if ("WORKSPACE".equals(member.getSourceType())) {
            checksum = member.getSha256();
            if (checksum == null || !checksum.matches("[A-Fa-f0-9]{64}")) {
                throw new IllegalArgumentException("工作区文件缺少有效的登记摘要");
            }
        }
        return sourceFile(
                workspace.resolveFile(member),
                GdalDatasetReader.memberPath(member.getMemberPath()),
                checksum);
    }

    private SourceFile sourceFile(Path path, Path relative, String workspaceSha256) {
        BasicFileAttributes attributes = workspace.fileAttributes(path);
        return new SourceFile(
                path,
                relative,
                attributes.size(),
                attributes.lastModifiedTime(),
                attributes.fileKey(),
                workspaceSha256);
    }

    /** 只暴露已登记成员，暂存配额计算实际复制的字节数。 */
    private long stageInput(
            Path directory,
            ClipSource source,
            ObjectNode input,
            long remainingBytes,
            boolean verifyWorkspace,
            Runnable heartbeat)
            throws IOException {
        Path staged = directory.resolve("source");
        if (source.definition() == null) {
            staged = staged.resolve(source.entry().getId().toString());
        }
        List<SourceFile> members = source.version().members();
        List<Path> created = new ArrayList<>();
        long stagedBytes = 0;
        try {
            for (SourceFile member : members) {
                heartbeat.run();
                member.verify();
                Path target = staged.resolve(member.relativePath());
                Files.createDirectories(target.getParent());
                stagedBytes +=
                        stageSource(
                                member,
                                target,
                                remainingBytes - stagedBytes,
                                verifyWorkspace,
                                heartbeat);
                created.add(target);
                member.verify();
            }
        } catch (IOException | RuntimeException ex) {
            for (Path path : created) {
                Files.deleteIfExists(path);
            }
            throw ex;
        }
        input.put("path", staged.resolve(members.getFirst().relativePath()).toString())
                .put("fileId", source.entry().getId().toString());
        if (source.definition() == null) {
            if (source.options() != null) {
                input.set("options", source.options());
            }
        } else {
            input.put("format", source.definition().path("sourceFormat").asText());
            var layers = input.putArray("layers");
            for (JsonNode layer : source.definition().path("layers")) {
                layers.addObject()
                        .put("name", layer.path("name").asText())
                        .put("table", layer.path("table").asText())
                        .set("sourceCrs", layer.path("sourceCrs"));
            }
        }
        return stagedBytes;
    }

    private long stageSource(
            SourceFile member,
            Path target,
            long remainingBytes,
            boolean verifyWorkspace,
            Runnable heartbeat)
            throws IOException {
        String expectedDigest = verifyWorkspace ? member.workspaceSha256() : null;
        if (expectedDigest == null) {
            try {
                Files.createLink(target, member.path());
                return 0;
            } catch (FileAlreadyExistsException ex) {
                throw ex;
            } catch (IOException | UnsupportedOperationException | SecurityException ex) {
                // 跨文件系统或无法创建硬链接时，按暂存配额复制。
            }
        }
        if (member.size() > remainingBytes) {
            throw stagingLimit();
        }
        // 工作区文件可原位修改，导出只读取与登记摘要一致的独立副本。
        MessageDigest digest = null;
        if (expectedDigest != null) {
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException ex) {
                throw new IllegalStateException("无法初始化源文件摘要校验", ex);
            }
        }
        long copied = 0;
        boolean created = false;
        try {
            try (InputStream input =
                            Files.newInputStream(member.path(), LinkOption.NOFOLLOW_LINKS);
                    OutputStream output =
                            Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                created = true;
                byte[] buffer = new byte[1024 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    heartbeat.run();
                    if (count > remainingBytes - copied) {
                        throw stagingLimit();
                    }
                    output.write(buffer, 0, count);
                    if (digest != null) {
                        digest.update(buffer, 0, count);
                    }
                    copied += count;
                }
            }
            if (copied != member.size()
                    || (digest != null
                            && !expectedDigest.equalsIgnoreCase(
                                    HexFormat.of().formatHex(digest.digest())))) {
                throw sourceChanged();
            }
        } catch (IOException | RuntimeException ex) {
            if (created) {
                try {
                    Files.deleteIfExists(target);
                } catch (IOException cleanup) {
                    ex.addSuppressed(cleanup);
                }
            }
            throw ex;
        }
        return copied;
    }

    private static IllegalArgumentException stagingLimit() {
        return new IllegalArgumentException("暂存文件超过空间限额，请减少数据集内的源文件");
    }

    private static ResponseStatusException sourceChanged() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "命中的源文件已变化或不可读取，请重新查询");
    }

    private static void addSkipped(ArrayNode skipped, GisFileMeta entry, String reason) {
        skipped.addObject()
                .put("id", entry.getId().toString())
                .put("originalName", entry.getOriginalName())
                .put("reason", reason);
    }

    private ObjectNode request(Path directory, Boundary boundary, boolean vector, boolean preview)
            throws IOException {
        String operation = preview ? "CLIP_PREVIEW" : "CLIP_EXPORT";
        if (vector) {
            operation = "VECTOR_" + operation;
        }
        Path cutline = directory.resolve("boundary.geojson");
        Files.write(cutline, boundary.content());
        ObjectNode request =
                json.createObjectNode()
                        .put("packageOperation", operation)
                        .put("rectangle", boundary.rectangle());
        request.putArray("inputs");
        request.putObject("cutline").put("file", cutline.toString());
        return request;
    }

    private Boundary boundary(
            MultipartFile upload,
            Double west,
            Double south,
            Double east,
            Double north,
            boolean vector)
            throws IOException {
        boolean hasBounds = west != null || south != null || east != null || north != null;
        boolean hasUpload = upload != null && !upload.isEmpty();
        if (hasUpload == hasBounds) {
            throw new IllegalArgumentException("请上传 GeoJSON 边界或提供框选范围，两者只能选一种");
        }
        JsonNode collection;
        if (hasBounds) {
            if (west == null
                    || south == null
                    || east == null
                    || north == null
                    || !Double.isFinite(west)
                    || !Double.isFinite(south)
                    || !Double.isFinite(east)
                    || !Double.isFinite(north)
                    || Math.abs(west) > 180
                    || Math.abs(east) > 180
                    || south < -90
                    || north > 90
                    || south >= north
                    || west.doubleValue() == east.doubleValue()
                    || (west == 180 && east == -180)) {
                throw new IllegalArgumentException("框选经纬度范围无效");
            }
            ObjectNode rectangle = json.createObjectNode().put("type", "FeatureCollection");
            ArrayNode features = rectangle.putArray("features");
            if (west < east) {
                addRectangle(features, west, south, east, north);
            } else {
                if (west < 180) {
                    addRectangle(features, west, south, 180, north);
                }
                if (east > -180) {
                    addRectangle(features, -180, south, east, north);
                }
            }
            collection = rectangle;
        } else {
            if (upload.getSize() > MAX_BOUNDARY_BYTES) {
                throw new IllegalArgumentException("裁剪边界文件超过 20MB 上限");
            }
            String name =
                    upload.getOriginalFilename() == null
                            ? ""
                            : upload.getOriginalFilename().trim().toLowerCase(Locale.ROOT);
            if (!name.endsWith(".geojson") && !name.endsWith(".json")) {
                throw new IllegalArgumentException("裁剪边界仅支持 GeoJSON 文件");
            }
            try (InputStream input = upload.getInputStream()) {
                collection = json.readTree(input);
            } catch (IOException | RuntimeException ex) {
                throw new IllegalArgumentException("裁剪边界不是有效的 GeoJSON 文件");
            }
            if (collection == null
                    || !"FeatureCollection".equals(collection.path("type").asText())
                    || !collection.path("features").isArray()
                    || collection.path("features").isEmpty()) {
                throw new IllegalArgumentException("裁剪边界须为非空 GeoJSON 要素集合");
            }
            if (collection.hasNonNull("crs")) {
                throw new IllegalArgumentException("裁剪边界必须使用 WGS84 经纬度");
            }
            for (JsonNode feature : collection.path("features")) {
                JsonNode geometry = feature.path("geometry");
                if (!Set.of("LineString", "MultiLineString", "Polygon", "MultiPolygon")
                        .contains(geometry.path("type").asText())) {
                    throw new IllegalArgumentException("请使用线或面作为裁剪边界");
                }
                validateBoundaryEdges(geometry.path("coordinates"));
            }
            if (!vector) {
                collection = GdalClipExporter.polygonizeBoundary(collection, json);
            }
        }
        byte[] content = json.writeValueAsBytes(collection);
        if (content.length > MAX_BOUNDARY_BYTES) {
            throw new IllegalArgumentException("裁剪边界转换后超过 20MB 上限");
        }
        return new Boundary(content, hasBounds, hasBounds && west > east);
    }

    private static void addRectangle(
            ArrayNode features, double west, double south, double east, double north) {
        ObjectNode feature = features.addObject().put("type", "Feature");
        feature.putObject("properties");
        ArrayNode ring =
                feature.putObject("geometry")
                        .put("type", "Polygon")
                        .putArray("coordinates")
                        .addArray();
        ring.addArray().add(west).add(south);
        ring.addArray().add(east).add(south);
        ring.addArray().add(east).add(north);
        ring.addArray().add(west).add(north);
        ring.addArray().add(west).add(south);
    }

    /** 跨日期变更线的上传边须先切分，标准经纬度坐标序为经度、纬度。 */
    private static void validateBoundaryEdges(JsonNode coordinates) {
        if (!coordinates.isArray() || coordinates.isEmpty()) {
            throw new IllegalArgumentException("裁剪边界坐标为空或无效");
        }
        double previousLongitude = Double.NaN;
        double previousLatitude = Double.NaN;
        for (JsonNode child : coordinates) {
            if (child.isArray()
                    && child.size() >= 2
                    && child.get(0).isNumber()
                    && child.get(1).isNumber()) {
                double longitude = child.get(0).asDouble();
                double latitude = child.get(1).asDouble();
                if (!Double.isFinite(longitude)
                        || Math.abs(longitude) > 180
                        || !Double.isFinite(latitude)
                        || Math.abs(latitude) > 90) {
                    throw new IllegalArgumentException("裁剪边界必须使用有效的 WGS84 经纬度");
                }
                double longitudeSpan = Math.abs(longitude - previousLongitude);
                // 从 -180° 到 180° 的水平边明确表示全经度范围，与全球框选保持一致。
                boolean fullWidthEdge = longitudeSpan == 360 && latitude == previousLatitude;
                if (longitudeSpan > 180 && !fullWidthEdge) {
                    throw new IllegalArgumentException("请先在 180° 经线拆分上传边界");
                }
                previousLongitude = longitude;
                previousLatitude = latitude;
            } else {
                validateBoundaryEdges(child);
            }
        }
    }

    private GisDataSet dataSet(Long id) {
        GisDataSet dataSet = dataSetMapper.selectById(id);
        if (dataSet == null) {
            throw new IllegalArgumentException("数据集不存在或已删除");
        }
        return dataSet;
    }

    private static boolean isVector(GisDataSet dataSet) {
        return GisProcessingType.VECTOR.categoryId().equals(dataSet.getCategoryId());
    }

    private Path runtimeRoot() throws IOException {
        return Files.createDirectories(storage.resolveKey("runtime/clip-exports"));
    }

    private void storePreview(String token, Preview preview) {
        synchronized (previews) {
            previews.values().removeIf(item -> item.expiresAt() <= System.currentTimeMillis());
            long bytes =
                    previews.values().stream()
                            .mapToLong(item -> item.boundary().content().length)
                            .sum();
            while (previews.size() >= MAX_PREVIEWS
                    || bytes + preview.boundary().content().length > MAX_PREVIEW_BYTES) {
                String oldest = previews.keySet().iterator().next();
                bytes -= previews.remove(oldest).boundary().content().length;
            }
            previews.put(token, preview);
        }
    }

    /** 按令牌取出待下载产物，令牌只能使用一次。 */
    public PendingClip take(String token) {
        PendingClip clip = pending.remove(token);
        if (clip == null) {
            throw new IllegalArgumentException("裁剪导出结果不存在或已失效，请重新提交");
        }
        if (clip.expiresAt() <= System.currentTimeMillis()) {
            discard(clip);
            throw new IllegalArgumentException("裁剪导出结果已过期，请重新提交");
        }
        return clip;
    }

    public void discard(PendingClip clip) {
        cleanupDirectory(clip.file().getParent());
    }

    /** 释放到期的预览状态及临时下载文件。 */
    public void cleanupExpired() {
        long now = System.currentTimeMillis();
        synchronized (previews) {
            previews.values().removeIf(item -> item.expiresAt() <= now);
        }
        for (var entry : pending.entrySet()) {
            if (entry.getValue().expiresAt() <= now
                    && pending.remove(entry.getKey(), entry.getValue())) {
                discard(entry.getValue());
            }
        }
    }

    private void cleanupDirectory(Path directory) {
        if (directory == null) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        } catch (java.nio.file.NoSuchFileException ignored) {
            // 隔离读取上下文已清理临时目录。
        } catch (IOException ex) {
            log.warn("裁剪暂存目录清理失败: {}", directory, ex);
        }
    }
}
