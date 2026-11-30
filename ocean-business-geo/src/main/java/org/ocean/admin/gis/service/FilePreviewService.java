package org.ocean.admin.gis.service;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.entity.GisFileGroup;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 按文件组修订读取预览，缓存只保存可重建的描述与概览。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class FilePreviewService {
    private static final String CACHE_ROOT = "cache/file-previews/v1";
    private final FileGroupService groups;
    private final FileFormatService formats;
    private final GdalDatasetReader reader;
    private final VectorResourceService vectors;
    private final GisStorageService storage;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;
    private final Semaphore rendering = new Semaphore(2, true);
    private final ConcurrentHashMap<CacheRevision, CompletableFuture<Void>> queued =
            new ConcurrentHashMap<>();
    private final ThreadPoolExecutor preparation =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(8),
                    Thread.ofPlatform().daemon().name("gis-preview-cache").factory());

    public record Request(String layerKey, Integer band) {}

    public record Image(byte[] bytes, String mediaType) {}

    record CacheInvalidated(Long dataSetId, Long groupId, Long revision) {}

    private record CacheRevision(Long dataSetId, Long groupId, Long revision) {}

    private record Source(GisFileGroup requested, GisFileGroup effective) {
        String revision() {
            return requested.getInputRevision()
                    + "-"
                    + effective.getId()
                    + "-"
                    + effective.getInputRevision()
                    + "-"
                    + effective.getEntryFileId();
        }

        CacheRevision cache() {
            return new CacheRevision(
                    effective.getDataSetId(), effective.getId(), effective.getInputRevision());
        }
    }

    public JsonNode describe(Long groupId, Long owner) throws IOException {
        Source source = source(groupId, owner, null);
        GisFileGroup group = source.effective();
        List<GisFileMeta> members = groups.members(group.getId());
        GisFileFormat format = GisFileFormat.valueOf(group.getFormat());
        String name =
                members.stream()
                        .filter(file -> Objects.equals(file.getId(), group.getEntryFileId()))
                        .findFirst()
                        .orElseThrow(() -> new IllegalArgumentException("主文件不存在"))
                        .getOriginalName();
        JsonNode descriptor;
        acquire();
        try {
            if (format.isVector()) {
                descriptor = describeVector(group);
            } else {
                try (var context = openRaster(source, members, false)) {
                    ObjectNode raster =
                            ((ObjectNode) context.packageResult().deepCopy()).put("kind", "RASTER");
                    raster.remove("overviewRetryAfter");
                    descriptor = raster;
                    if (!context.cachedPreview()) {
                        queue(source);
                    }
                }
            }
            source(groupId, owner, source.revision());
        } finally {
            rendering.release();
        }
        return json.createObjectNode()
                .put("groupId", groupId.toString())
                .put("revision", source.revision())
                .put("name", name)
                .put("format", group.getFormat())
                .set("descriptor", descriptor);
    }

    private JsonNode describeVector(GisFileGroup group) throws IOException {
        var layers = vectors.sourceLayers(group.getEntryFileId());
        if (layers.isEmpty()) {
            throw new IllegalArgumentException("尚未生成原始集合快照，请先在原始文件页生成");
        }
        JsonNode descriptions = vectors.describePreview(group.getEntryFileId());
        ObjectNode descriptor = json.createObjectNode().put("kind", "VECTOR");
        var items = descriptor.putArray("layers");
        for (var layer : layers) {
            ObjectNode item = items.addObject();
            JsonNode capabilities = descriptions.path(layer.getTableName());
            if (capabilities.isObject()) {
                item.setAll((ObjectNode) capabilities);
            }
            item.put("key", layer.getId().toString())
                    .put("name", layer.getLayerName())
                    .put("resourceId", layer.getResourceId().toString())
                    .put(
                            "total",
                            layer.getFeatureCount() == null
                                    ? null
                                    : layer.getFeatureCount().toString());
            JsonNode fields = json.readTree(layer.getSchemaJson()).path("fields");
            var names = item.putArray("fields");
            if (fields.isObject()) {
                fields.propertyNames().forEach(names::add);
            } else {
                for (JsonNode field : fields) {
                    names.add(field.path("name").asText());
                }
            }
        }
        return descriptor;
    }

    public JsonNode features(
            Long groupId, Long owner, String revision, String layerKey, long after, int limit)
            throws IOException {
        Source source = source(groupId, owner, revision);
        if (!GisFileFormat.valueOf(source.effective().getFormat()).isVector()) {
            throw new IllegalArgumentException("不是矢量集合");
        }
        acquire();
        try {
            Long entry = source.effective().getEntryFileId();
            var layer =
                    vectors.sourceLayers(entry).stream()
                            .filter(item -> item.getId().toString().equals(layerKey))
                            .findFirst()
                            .orElseThrow(() -> new IllegalArgumentException("预览集合不存在"));
            JsonNode result = vectors.previewSource(layer.getId(), after, limit);
            source(groupId, owner, source.revision());
            if (vectors.sourceLayers(entry).stream()
                    .noneMatch(
                            current ->
                                    current.getId().equals(layer.getId())
                                            && current.getResourceId()
                                                    .equals(layer.getResourceId()))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "原始快照已变化，请重新打开预览");
            }
            return result;
        } finally {
            rendering.release();
        }
    }

    public Image image(
            Long groupId,
            Long owner,
            String revision,
            Request options,
            double[] bbox,
            String crs,
            int width,
            int height)
            throws IOException {
        if (width < 1 || height < 1 || width > 2048 || height > 2048) {
            throw new IllegalArgumentException("预览尺寸须为1至2048");
        }
        Source source = source(groupId, owner, revision);
        GisFileGroup group = source.effective();
        if (!GisFileFormat.valueOf(group.getFormat()).isRaster()) {
            throw new IllegalArgumentException("不是栅格数据");
        }
        acquire();
        try (var context = openForImage(source, groups.members(group.getId()), bbox == null)) {
            JsonNode layer = layer(context.packageResult(), options.layerKey());
            if (!layer.path("imageAvailable").asBoolean()) {
                throw new IllegalArgumentException(
                        layer.path("imageReason").asText("该集合没有可显示的数值波段"));
            }
            if (bbox != null && !layer.path("mapAvailable").asBoolean()) {
                throw new IllegalArgumentException("数据尚不具备地图定位信息");
            }
            byte[] bytes;
            String mime = "image/png";
            if (bbox == null && options.band() == null && layer.path("nativeImage").asBoolean()) {
                bytes = context.previewOriginalImage();
                mime =
                        switch (group.getFormat()) {
                            case "JPG" -> "image/jpeg";
                            case "GIF" -> "image/gif";
                            default -> "image/png";
                        };
            } else {
                ObjectNode request =
                        renderOptions(options, layer)
                                .put("action", "RENDER")
                                .put("width", width)
                                .put("height", height);
                if (bbox != null) {
                    request.set("bbox", json.valueToTree(bbox));
                    request.put("crs", crs);
                }
                context.preview(request);
                bytes = context.previewImage();
            }
            context.verifySources();
            source(groupId, owner, source.revision());
            return new Image(bytes, mime);
        } finally {
            rendering.release();
        }
    }

    private ObjectNode renderOptions(Request options, JsonNode layer) {
        ObjectNode result = json.createObjectNode().put("layerKey", options.layerKey());
        if (options.band() != null) {
            boolean valid = false;
            for (JsonNode band : layer.path("bands")) {
                if (band.path("band").asInt() == options.band()
                        && band.path("renderable").asBoolean()) {
                    valid = true;
                }
            }
            if (!valid) {
                throw new IllegalArgumentException("选择的内容不可显示");
            }
            result.putArray("bands").add(options.band());
        }
        return result;
    }

    private JsonNode layer(JsonNode descriptor, String key) {
        for (JsonNode layer : descriptor.path("layers")) {
            if (layer.path("key").asText().equals(key)) {
                return layer;
            }
        }
        throw new IllegalArgumentException("预览集合不存在");
    }

    private Source source(Long groupId, Long owner, String revision) {
        if (owner == null) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
        }
        GisFileGroup requested = groups.findPreviewGroup(groupId);
        if (requested == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "文件组不存在或已删除");
        }
        GisFileGroup effective = requested;
        if (requested.getDuplicateOfGroupId() != null) {
            effective = groups.findPreviewGroup(requested.getDuplicateOfGroupId());
            if (effective == null
                    || !Objects.equals(
                            requested.getMatchedRevision(), effective.getInputRevision())) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "重复记录所对应的来源已修订，请直接打开规范文件组");
            }
        }
        if (effective.getEntryFileId() == null) {
            throw new IllegalArgumentException("文件组尚未识别主入口");
        }
        Source source = new Source(requested, effective);
        if (revision != null && !revision.equals(source.revision())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "文件组来源已修订，请重新打开预览");
        }
        return source;
    }

    private GdalDatasetReader.ReadContext openRaster(
            Source source, List<GisFileMeta> members, boolean buildOverview) {
        GisFileGroup group = source.effective();
        String unavailable = formats.availabilityError(GisFileFormat.valueOf(group.getFormat()));
        if (unavailable != null) {
            throw new IllegalArgumentException(unavailable);
        }
        if (Set.of("INCOMPLETE", "UNKNOWN").contains(group.getAssemblyStatus())) {
            throw new IllegalArgumentException("文件组缺件或尚未识别，不能准备预览");
        }
        CacheRevision cache = source.cache();
        return reader.preparePreview(
                group,
                members,
                cachePath(cache.dataSetId(), cache.groupId(), cache.revision()),
                buildOverview);
    }

    private GdalDatasetReader.ReadContext openForImage(
            Source source, List<GisFileMeta> members, boolean wholeImage) {
        var context = openRaster(source, members, false);
        if (context.cachedPreview()) {
            return context;
        }
        var pending = queue(source);
        JsonNode first = context.packageResult().path("layers").path(0);
        long pixels = first.path("width").asLong() * first.path("height").asLong();
        boolean largeTiff =
                members.size() == 1
                        && "GEOTIFF".equals(source.effective().getFormat())
                        && first.path("mapAvailable").asBoolean()
                        && pixels > 8192L * 8192;
        if (!wholeImage || !largeTiff) {
            return context;
        }
        // 首张全图等待已合并的准备任务，避免生成概览的同时从原始分辨率扫描同一份影像。
        try {
            pending.get(GdalPreviewRenderer.OVERVIEW_BUILD_SECONDS + 3L, TimeUnit.SECONDS);
        } catch (TimeoutException | ExecutionException ex) {
            return context;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            context.close();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "预览读取已中断", ex);
        }
        if (!Files.isRegularFile(
                context.previewCache().resolve("descriptor.json"), LinkOption.NOFOLLOW_LINKS)) {
            return context;
        }
        context.close();
        return openRaster(source, members, false);
    }

    private void acquire() {
        try {
            if (!rendering.tryAcquire(5, TimeUnit.SECONDS)) {
                throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "预览读取繁忙，请稍后重试");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "预览读取已中断", ex);
        }
    }

    private CompletableFuture<Void> queue(Source source) {
        CacheRevision cache = source.cache();
        var pending = new CompletableFuture<Void>();
        var existing = queued.putIfAbsent(cache, pending);
        if (existing != null) {
            return existing;
        }
        try {
            preparation.execute(
                    () -> {
                        try {
                            build(source);
                        } finally {
                            queued.remove(cache, pending);
                            pending.complete(null);
                        }
                    });
        } catch (RejectedExecutionException ex) {
            queued.remove(cache, pending);
            pending.completeExceptionally(ex);
        }
        return pending;
    }

    private void build(Source source) {
        CacheRevision cache = source.cache();
        Path temporary = null;
        try {
            // 固定数量的锁文件让共享存储上的实例互斥，锁生命周期独立于可删除的缓存目录。
            Path lockPath =
                    storage.resolveKey(
                            "runtime/preview-cache-locks/"
                                    + Math.floorMod(cache.groupId(), 256)
                                    + ".lock");
            Files.createDirectories(lockPath.getParent());
            try (var channel =
                            FileChannel.open(
                                    lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                    var lock = channel.lock()) {
                GisFileGroup group = source.effective();
                if (!sameRevision(group, groups.findPreviewGroup(group.getId()))) {
                    return;
                }
                var members = groups.members(group.getId());
                try (var context = openRaster(source, members, true)) {
                    if (context.cachedPreview()) {
                        return;
                    }
                    Path staging = storage.resolveKey("cache/file-previews/staging");
                    Files.createDirectories(staging);
                    temporary = Files.createTempDirectory(staging, "preview-");
                    json.writeValue(
                            temporary.resolve("descriptor.json").toFile(), context.packageResult());
                    if (members.size() == 1
                            && Files.isRegularFile(
                                    context.previewOverview(), LinkOption.NOFOLLOW_LINKS)) {
                        Files.move(context.previewOverview(), temporary.resolve("overview.tif"));
                    }
                    Path prepared = temporary;
                    Path target = context.previewCache();
                    // 与删除、释放及修改读取配置共用行锁，防止提交后的清理被旧任务反向创建。
                    transactions.executeWithoutResult(
                            status -> {
                                if (!sameRevision(group, groups.lockPreviewGroup(group.getId()))
                                        || groups.members(group.getId()).stream()
                                                .anyMatch(
                                                        file ->
                                                                !"RETAINED"
                                                                        .equals(
                                                                                file
                                                                                        .getRawRetention()))) {
                                    return;
                                }
                                context.verifySources();
                                try {
                                    Files.createDirectories(target.getParent());
                                    if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                                        deleteCache(target);
                                    }
                                    Files.move(prepared, target, StandardCopyOption.ATOMIC_MOVE);
                                } catch (IOException ex) {
                                    throw new IllegalStateException("无法发布预览缓存", ex);
                                }
                            });
                }
            }
        } catch (OverlappingFileLockException ignored) {
            // 同一 JVM 已有任务持有对应锁。
        } catch (IOException | RuntimeException ex) {
            log.debug("未能准备文件组预览缓存: {}", cache.groupId(), ex);
        } finally {
            if (temporary != null) {
                deleteCache(temporary);
            }
        }
    }

    private boolean sameRevision(GisFileGroup expected, GisFileGroup current) {
        return current != null
                && Objects.equals(expected.getInputRevision(), current.getInputRevision())
                && Objects.equals(expected.getEntryFileId(), current.getEntryFileId())
                && current.getDuplicateOfGroupId() == null;
    }

    @TransactionalEventListener
    public void onCacheInvalidated(CacheInvalidated event) {
        try {
            Path directory = cachePath(event.dataSetId(), event.groupId(), null);
            if (event.revision() == null) {
                deleteCache(directory);
            } else {
                for (Path revision : numberedDirectories(directory)) {
                    if (Long.parseLong(revision.getFileName().toString()) <= event.revision()) {
                        deleteCache(revision);
                    }
                }
            }
        } catch (RuntimeException ex) {
            log.warn("提交后清理文件组预览缓存失败，将由定时任务重试: {}", event, ex);
        }
    }

    /** 补做崩溃或目录暂时占用时未完成的删除，并回收旧修订。 */
    @Scheduled(fixedDelay = 300000, initialDelay = 60000)
    public void cleanup() {
        Path root = storage.resolveKey(CACHE_ROOT);
        for (Path dataset : numberedDirectories(root)) {
            for (Path directory : numberedDirectories(dataset)) {
                Long groupId = Long.valueOf(directory.getFileName().toString());
                GisFileGroup group = groups.findPreviewGroup(groupId);
                if (group == null
                        || !group.getDataSetId().toString().equals(dataset.getFileName().toString())
                        || group.getEntryFileId() == null
                        || group.getDuplicateOfGroupId() != null
                        || groups.members(groupId).stream()
                                .anyMatch(file -> !"RETAINED".equals(file.getRawRetention()))) {
                    deleteCache(directory);
                    continue;
                }
                for (Path revision : numberedDirectories(directory)) {
                    if (Long.parseLong(revision.getFileName().toString())
                            < group.getInputRevision()) {
                        deleteCache(revision);
                    }
                }
            }
        }
        cleanupTemporary(storage.resolveKey("cache/file-previews/staging"), "preview-");
        cleanupTemporary(storage.resolveKey(GdalDatasetReader.PREVIEW_READ_ROOT), "group-");
    }

    private void cleanupTemporary(Path directory, String prefix) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (var paths = Files.list(directory)) {
            long cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1);
            for (Path path :
                    paths.filter(item -> item.getFileName().toString().startsWith(prefix))
                            .toList()) {
                try {
                    if (Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis()
                            < cutoff) {
                        deleteCache(path);
                    }
                } catch (java.nio.file.NoSuchFileException ignored) {
                    // 缓存已完成发布，暂存目录已移走。
                }
            }
        } catch (IOException ex) {
            log.warn("清理过期预览暂存目录失败: {}", directory, ex);
        }
    }

    private List<Path> numberedDirectories(Path parent) {
        if (!Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
            return List.of();
        }
        try (var paths = Files.list(parent)) {
            return paths.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS))
                    .filter(
                            path -> {
                                try {
                                    return Long.parseLong(path.getFileName().toString()) >= 0;
                                } catch (NumberFormatException ex) {
                                    return false;
                                }
                            })
                    .toList();
        } catch (IOException ex) {
            log.warn("无法遍历预览缓存目录: {}", parent, ex);
            return List.of();
        }
    }

    private Path cachePath(Long dataSet, Long group, Long revision) {
        String key = CACHE_ROOT + "/" + dataSet;
        if (group != null) {
            key += "/" + group;
        }
        if (revision != null) {
            key += "/" + revision;
        }
        return storage.resolveKey(key);
    }

    private void deleteCache(Path path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (var paths = Files.walk(path)) {
            for (Path member : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(member);
            }
        } catch (IOException ex) {
            log.warn("清理预览缓存失败，将由定时任务重试: {}", path, ex);
        }
    }

    @PreDestroy
    public void stop() {
        preparation.shutdownNow();
    }
}
