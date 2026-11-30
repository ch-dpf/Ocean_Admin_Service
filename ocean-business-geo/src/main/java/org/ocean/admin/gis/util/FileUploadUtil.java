package org.ocean.admin.gis.util;

import org.ocean.admin.gis.service.GisStorageService;

import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.config.FileUploadConfig;
import org.ocean.admin.gis.config.TaskExecutionConfig.IngestionCapacity;
import org.ocean.admin.gis.dto.GisStoredFile;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.charset.StandardCharsets;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongConsumer;
import java.util.function.Consumer;

/** GIS 文件上传的批量校验与文件暂存、转存。 */
@Slf4j
@Component
public class FileUploadUtil {

    private static final long MAX_FILE_SIZE = 500L * 1024 * 1024;
    private static final String UPLOAD_LOCK_PREFIX = "ocean-admin:gis:upload-lock:";
    private static final Duration LEASE_TTL = Duration.ofMinutes(1);
    private static final DefaultRedisScript<Long> UNLOCK =
            new DefaultRedisScript<>(
                    """
if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
return 0
""",
                    Long.class);
    private static final DefaultRedisScript<Long> RENEW =
            new DefaultRedisScript<>(
                    """
if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('PEXPIRE', KEYS[1], ARGV[2]) end
return 0
""",
                    Long.class);
    private final GisStorageService pathResolver;
    private final int streamBufferSize;
    private final StringRedisTemplate redis;
    private final IngestionCapacity capacity;
    private final ConcurrentHashMap<String, String> uploadLeases = new ConcurrentHashMap<>();

    public FileUploadUtil(
            GisStorageService pathResolver,
            FileUploadConfig uploadConfig,
            @Qualifier("progressRedisTemplate") StringRedisTemplate redis,
            IngestionCapacity capacity) {
        this.pathResolver = pathResolver;
        this.redis = redis;
        this.capacity = capacity;
        long configuredBufferSize = uploadConfig.getStreamBufferSize().toBytes();
        if (configuredBufferSize < 8 * 1024 || configuredBufferSize > 16L * 1024 * 1024) {
            throw new IllegalArgumentException("GIS上传流缓冲区必须在8KiB到16MiB之间");
        }
        this.streamBufferSize = Math.toIntExact(configuredBufferSize);
    }

    /** 协调多实例对上传暂存文件和批次清单的写入。 */
    public UploadLease lockUpload(String id) {
        String key = UPLOAD_LOCK_PREFIX + id;
        String token = UUID.randomUUID().toString();
        if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, token, LEASE_TTL))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "上传文件或批次正在处理，请稍后重试");
        }
        uploadLeases.put(key, token);
        return new UploadLease(key, token);
    }

    public final class UploadLease implements AutoCloseable {
        private final String key;
        private final String token;

        private UploadLease(String key, String token) {
            this.key = key;
            this.token = token;
        }

        public void check() {
            if (!token.equals(uploadLeases.get(key))) {
                throw new IllegalStateException("上传执行权已失效，请重试");
            }
        }

        public void assertOwnership() {
            check();
            if (!token.equals(redis.opsForValue().get(key))) {
                throw new IllegalStateException("上传执行权已失效，请重试");
            }
        }

        @Override
        public void close() {
            uploadLeases.remove(key, token);
            try {
                redis.execute(UNLOCK, List.of(key), token);
            } catch (RuntimeException ex) {
                log.warn("上传租约释放失败，等待过期: key={}", key, ex);
            }
        }
    }

    @Scheduled(fixedDelay = 10000)
    public void renewUploadLeases() {
        uploadLeases.forEach(
                (key, token) -> {
                    try {
                        if (!Long.valueOf(1)
                                .equals(
                                        redis.execute(
                                                RENEW,
                                                List.of(key),
                                                token,
                                                Long.toString(LEASE_TTL.toMillis())))) {
                            uploadLeases.remove(key, token);
                        }
                    } catch (RuntimeException ex) {
                        uploadLeases.remove(key, token);
                        log.warn("上传租约续期失败: key={}", key, ex);
                    }
                });
    }

    public String readUploadBatch(String id) {
        return readUploadState(uploadBatchDirectory(id).resolve("batch.json"));
    }

    public void writeUploadBatch(String id, String state) {
        writeUploadState(uploadBatchDirectory(id).resolve("batch.json"), state);
    }

    public long uploadConfirmedOffset(String id, int fileIndex) {
        String value = readUploadState(uploadBatchDirectory(id).resolve(fileIndex + ".offset"));
        return value == null ? 0 : Long.parseLong(value);
    }

    public void confirmUploadOffset(String id, int fileIndex, long offset) {
        writeUploadState(
                uploadBatchDirectory(id).resolve(fileIndex + ".offset"), Long.toString(offset));
    }

    private String readUploadState(Path path) {
        try {
            return Files.readString(path);
        } catch (NoSuchFileException ex) {
            return null;
        } catch (IOException ex) {
            throw new IllegalStateException("读取上传暂存状态失败", ex);
        }
    }

    private void writeUploadState(Path path, String state) {
        Path temporary = path.resolveSibling(path.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(
                    temporary,
                    state,
                    StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.SYNC);
            try {
                Files.move(
                        temporary,
                        path,
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            throw new IllegalStateException("写入上传暂存状态失败", ex);
        } finally {
            deleteQuietly(temporary);
        }
    }

    /** 单个请求块写盘后的状态。 */
    public record ChunkWriteResult(long nextOffset, boolean duplicate, String sha256) {
        public boolean fileCompleted() {
            return sha256 != null;
        }
    }

    public GisStoredFile store(
            Long dataSetId, String taskNo, MultipartFile file, LongConsumer progressListener) {
        validateMultipartFile(file);
        String originalName = safeOriginalName(file.getOriginalFilename());
        String extension = extensionOf(originalName);
        String storageName = UUID.randomUUID().toString().replace("-", "") + "." + extension;
        String storageKey = dataSetStorageKey(dataSetId, storageName);
        Path target = resolveKey(storageKey);
        Path partial = target.resolveSibling(target.getFileName() + ".part");

        try {
            Files.createDirectories(target.getParent());
            String sha256 = copyWithDigest(taskNo, originalName, file, partial, progressListener);
            try {
                Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(partial, target);
            }
            return GisStoredFile.builder()
                    .storageName(storageName)
                    .storageKey(storageKey)
                    .storageType("LOCAL")
                    .sizeBytes(Files.size(target))
                    .sha256(sha256)
                    .build();
        } catch (IOException | NoSuchAlgorithmException ex) {
            deleteQuietly(partial);
            deleteQuietly(target);
            throw new IllegalStateException("文件存储失败: " + originalName, ex);
        }
    }

    /**
     * 将一个应用层分块流式追加到任务暂存文件。
     *
     * <p>允许客户端重试已经写入或部分写入的块，但会逐字节校验重叠区，避免同一 offset
     * 被不同内容覆盖。只有完整读完声明的 chunkSize 后才保留本次新增内容。</p>
     */
    public ChunkWriteResult appendChunk(
            String taskNo,
            int fileIndex,
            long expectedOffset,
            long fileSize,
            long chunkSize,
            InputStream input,
            long confirmedOffset,
            Consumer<ProgressStage> progressListener,
            UploadLease uploadLease) {
        if (input == null) {
            throw new IllegalArgumentException("上传数据流不能为空");
        }
        if (expectedOffset < 0
                || fileSize < 1
                || chunkSize < 1
                || expectedOffset + chunkSize > fileSize) {
            throw new IllegalArgumentException("上传分块范围不合法");
        }

        Path partial = uploadPartialPath(taskNo, fileIndex);
        try {
            Files.createDirectories(partial.getParent());
            if (confirmedOffset > fileSize) {
                throw new IllegalStateException("服务端暂存文件大小超过声明文件大小");
            }
            if (expectedOffset > confirmedOffset) {
                throw new IllegalStateException("上传偏移不连续，服务端下一偏移为" + confirmedOffset);
            }

            boolean duplicate = expectedOffset + chunkSize <= confirmedOffset;
            reportUploadProgress(progressListener, "UPLOADING", confirmedOffset, fileSize);
            byte[] incoming = new byte[streamBufferSize];
            byte[] existing = new byte[streamBufferSize];
            long requestRead = 0L;
            try (FileChannel channel =
                            FileChannel.open(
                                    partial,
                                    StandardOpenOption.CREATE,
                                    StandardOpenOption.READ,
                                    StandardOpenOption.WRITE);
                    var fileLock = channel.tryLock()) {
                if (fileLock == null) {
                    throw new IllegalStateException("文件仍由另一接入请求写入");
                }
                long originalSize = channel.size();
                if (originalSize < confirmedOffset) {
                    throw new IllegalStateException("已确认的上传暂存内容缺失");
                }
                if (originalSize > confirmedOffset) {
                    channel.truncate(confirmedOffset);
                }
                try {
                    while (requestRead < chunkSize) {
                        int wanted = (int) Math.min(incoming.length, chunkSize - requestRead);
                        int read = input.read(incoming, 0, wanted);
                        if (read < 0) {
                            throw new IllegalArgumentException(
                                    "上传分块内容短于声明大小: " + requestRead + "/" + chunkSize);
                        }
                        if (read == 0) {
                            continue;
                        }

                        uploadLease.check();
                        long absolutePosition = expectedOffset + requestRead;
                        int overlap =
                                (int)
                                        Math.min(
                                                read,
                                                Math.max(0L, confirmedOffset - absolutePosition));
                        if (overlap > 0) {
                            readFully(channel, existing, overlap, absolutePosition);
                            for (int index = 0; index < overlap; index++) {
                                if (incoming[index] != existing[index]) {
                                    throw new IllegalArgumentException(
                                            "重试分块与服务端已落盘内容不一致，offset="
                                                    + (absolutePosition + index));
                                }
                            }
                        }
                        if (overlap < read) {
                            writeFully(
                                    channel,
                                    ByteBuffer.wrap(incoming, overlap, read - overlap),
                                    absolutePosition + overlap);
                        }
                        requestRead += read;
                        reportUploadProgress(
                                progressListener,
                                "UPLOADING",
                                Math.max(confirmedOffset, expectedOffset + requestRead),
                                fileSize);
                    }
                    if (input.read() != -1) {
                        throw new IllegalArgumentException("上传分块内容长于声明大小: " + chunkSize);
                    }
                    long flushStarted = System.nanoTime();
                    channel.force(false);
                    capacity.recordStorageLatency(System.nanoTime() - flushStarted);
                    long nextOffset = Math.max(confirmedOffset, expectedOffset + chunkSize);
                    if (nextOffset > confirmedOffset) {
                        uploadLease.assertOwnership();
                        confirmUploadOffset(taskNo, fileIndex, nextOffset);
                    }
                } catch (IOException | RuntimeException ex) {
                    channel.truncate(confirmedOffset);
                    channel.force(false);
                    reportUploadProgress(
                            progressListener, "UPLOAD_ROLLBACK", channel.size(), fileSize);
                    throw ex;
                }
            }

            long nextOffset = Math.max(confirmedOffset, expectedOffset + chunkSize);
            reportUploadProgress(progressListener, "CHUNK_CONFIRMED", nextOffset, fileSize);
            String sha256 = nextOffset == fileSize ? sha256(partial, progressListener) : null;
            return new ChunkWriteResult(nextOffset, duplicate, sha256);
        } catch (IOException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("上传分块写盘失败", ex);
        }
    }

    /** 将完整暂存文件原子转入数据集正式目录；目标名由任务与文件序号确定，便于故障重试。 */
    public GisStoredFile completeStagedFile(
            Long dataSetId,
            String taskNo,
            int fileIndex,
            String originalName,
            long fileSize,
            String sha256,
            Consumer<ProgressStage> progressListener) {
        Path source = uploadPartialPath(taskNo, fileIndex);
        String storageName = uploadStorageName(taskNo, fileIndex, originalName);
        String storageKey = dataSetStorageKey(dataSetId, storageName);
        Path target = resolveKey(storageKey);
        try {
            if (Files.isRegularFile(target) && Files.size(target) == fileSize) {
                return storedFile(
                        storageName, storageKey, fileSize, sha256(target, progressListener));
            }
            if (!Files.isRegularFile(source) || Files.size(source) != fileSize) {
                throw new IllegalStateException("上传暂存文件尚未完整落盘");
            }
            Files.createDirectories(target.getParent());
            move(source, target);
            return storedFile(storageName, storageKey, fileSize, sha256);
        } catch (IOException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("上传文件转入正式目录失败: " + originalName, ex);
        }
    }

    /** 识别“文件已转正但数据库事务尚未提交”的可恢复窗口。 */
    public GisStoredFile findCompletedFile(
            Long dataSetId,
            String taskNo,
            int fileIndex,
            String originalName,
            long fileSize,
            Consumer<ProgressStage> progressListener) {
        String storageName = uploadStorageName(taskNo, fileIndex, originalName);
        String storageKey = dataSetStorageKey(dataSetId, storageName);
        Path target = resolveKey(storageKey);
        try {
            if (!Files.isRegularFile(target) || Files.size(target) != fileSize) {
                return null;
            }
            return storedFile(storageName, storageKey, fileSize, sha256(target, progressListener));
        } catch (IOException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("检查已转存上传文件失败: " + originalName, ex);
        }
    }

    /** 已登记或已转正的请求重试仍须核验分片内容。 */
    public void verifyCompletedChunk(
            Long dataSetId,
            String id,
            int fileIndex,
            String name,
            long offset,
            long chunkSize,
            InputStream input) {
        Path target = resolveKey(uploadStorageKey(dataSetId, id, fileIndex, name));
        byte[] incoming = new byte[streamBufferSize];
        byte[] existing = new byte[streamBufferSize];
        try (FileChannel channel = FileChannel.open(target, StandardOpenOption.READ)) {
            for (long consumed = 0; consumed < chunkSize; ) {
                int wanted = (int) Math.min(incoming.length, chunkSize - consumed);
                int read = input.readNBytes(incoming, 0, wanted);
                if (read != wanted) {
                    throw new IllegalArgumentException("上传分片短于声明大小");
                }
                readFully(channel, existing, read, offset + consumed);
                for (int i = 0; i < read; i++) {
                    if (incoming[i] != existing[i]) {
                        throw new IllegalArgumentException("重试分片与已落盘内容不一致");
                    }
                }
                consumed += read;
            }
            if (input.read() != -1) {
                throw new IllegalArgumentException("上传分片长于声明大小");
            }
        } catch (IOException ex) {
            throw new IllegalStateException("读取已落盘上传文件失败", ex);
        }
    }

    /** 恢复落盘确认后，转正或登记前的中断。 */
    public GisStoredFile recoverCompletedUpload(
            Long dataSetId,
            String id,
            int fileIndex,
            String name,
            long fileSize,
            Consumer<ProgressStage> progressListener) {
        GisStoredFile stored =
                findCompletedFile(dataSetId, id, fileIndex, name, fileSize, progressListener);
        if (stored != null) {
            return stored;
        }
        Path partial = uploadPartialPath(id, fileIndex);
        try {
            if (!Files.isRegularFile(partial) || Files.size(partial) != fileSize) {
                return null;
            }
            return completeStagedFile(
                    dataSetId,
                    id,
                    fileIndex,
                    name,
                    fileSize,
                    sha256(partial, progressListener),
                    progressListener);
        } catch (IOException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("恢复已完成上传文件失败: " + name, ex);
        }
    }

    /** 清理指定文件尚未完成的暂存内容。 */
    public void deleteUploadPartial(String taskNo, int fileIndex) {
        deleteQuietly(uploadPartialPath(taskNo, fileIndex));
    }

    public void deleteUploadWithoutRecord(Long dataSetId, String id, int fileIndex, String name) {
        deleteQuietly(resolveKey(uploadStorageKey(dataSetId, id, fileIndex, name)));
    }

    /** 上传批次超时后递归删除其专属暂存目录；失败时抛出异常供定时任务重试。 */
    public void deleteBatchDirectory(String taskNo) {
        Path directory = uploadBatchDirectory(taskNo);
        if (!Files.exists(directory)) {
            return;
        }
        try {
            Files.walkFileTree(
                    directory,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                                throws IOException {
                            Files.delete(file);
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(Path current, IOException error)
                                throws IOException {
                            if (error != null) {
                                throw error;
                            }
                            Files.delete(current);
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException ex) {
            throw new IllegalStateException("清理上传批次暂存目录失败: " + taskNo, ex);
        }
    }

    /** 校验磁盘当前可用空间是否覆盖新批次预留量与安全余量。 */
    public void ensureFreeSpace(long requiredBytes) {
        if (requiredBytes < 0) {
            throw new IllegalArgumentException("磁盘预留空间不能为负数");
        }
        Path stagingRoot = resolveKey("runtime/uploads");
        try {
            Files.createDirectories(stagingRoot);
            long usable = Files.getFileStore(stagingRoot).getUsableSpace();
            if (usable < requiredBytes) {
                throw new IllegalStateException(
                        "GIS上传存储空间不足，需要" + requiredBytes + "字节，可用" + usable + "字节");
            }
        } catch (IOException ex) {
            throw new IllegalStateException("无法检查GIS上传存储空间", ex);
        }
    }

    public void deleteStored(String storageKey) {
        delete(resolveKey(storageKey));
    }

    /**
     * 将正式文件先原子移入待删除区；数据库提交后再清理，回滚时恢复原路径。
     */
    public void stageStoredForTransactionalDeletion(List<String> storageKeys) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || !TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("物理文件删除必须在数据库事务中执行");
        }
        String deletionId = UUID.randomUUID().toString().replace("-", "");
        Path deletionDirectory = resolveKey("runtime/deleting/" + deletionId);
        List<StagedDeletion> staged = new ArrayList<>();
        try {
            int index = 0;
            for (String storageKey :
                    storageKeys.stream()
                            .filter(java.util.Objects::nonNull)
                            .filter(key -> !key.isBlank())
                            .distinct()
                            .toList()) {
                Path source = resolveKey(storageKey);
                if (!Files.exists(source)) {
                    continue;
                }
                if (!Files.isRegularFile(source)) {
                    throw new IllegalStateException("待删除存储路径不是文件: " + storageKey);
                }
                Files.createDirectories(deletionDirectory);
                Path target = deletionDirectory.resolve(index++ + "-" + source.getFileName());
                move(source, target);
                staged.add(new StagedDeletion(source, target));
            }
        } catch (IOException | RuntimeException ex) {
            restoreStagedDeletions(staged);
            deleteDirectoryQuietly(deletionDirectory);
            throw ex instanceof RuntimeException runtime
                    ? runtime
                    : new IllegalStateException("文件移入待删除区失败", ex);
        }

        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status == STATUS_COMMITTED) {
                            deleteDirectoryQuietly(deletionDirectory);
                        } else {
                            restoreStagedDeletions(staged);
                            deleteDirectoryQuietly(deletionDirectory);
                        }
                    }
                });
    }

    /** 删除数据集目录，但仅在目录为空时执行。 */
    public void deleteEmptyDataSetDirectory(Long dataSetId) {
        Path directory = resolveKey(dataSetDirectoryKey(dataSetId));
        if (!Files.exists(directory)) {
            return;
        }
        if (!Files.isDirectory(directory)) {
            throw new IllegalStateException("数据集存储路径不是目录: " + directory);
        }
        try {
            Files.delete(directory);
        } catch (DirectoryNotEmptyException ignored) {
            // 数据集仍有文件时保留目录。
        } catch (IOException ex) {
            throw new IllegalStateException("清理数据集空目录失败: " + directory, ex);
        }
    }

    /** 解析已入库的本地文件，并阻止存储根目录之外的路径穿越。 */
    public Path resolveStoredPath(String storageKey) {
        Path path = resolveKey(storageKey);
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("已入库文件不存在: " + storageKey);
        }
        return path;
    }

    public static void validateMultipartFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传文件不能为空");
        }
        if (file.getOriginalFilename() == null || file.getOriginalFilename().isBlank()) {
            throw new IllegalArgumentException("上传文件名不能为空");
        }
        if (file.getSize() > MAX_FILE_SIZE) {
            throw new IllegalArgumentException("单个文件不能超过500MB: " + file.getOriginalFilename());
        }
        extensionOf(file.getOriginalFilename());
    }

    public static String extensionOf(String fileName) {
        int index = fileName.lastIndexOf('.');
        if (index < 1 || index == fileName.length() - 1) {
            throw new IllegalArgumentException("文件扩展名不能为空: " + fileName);
        }
        String extension = fileName.substring(index + 1).toLowerCase(Locale.ROOT);
        if (!extension.matches("[a-z0-9]{1,16}")) {
            throw new IllegalArgumentException("非法文件扩展名: " + extension);
        }
        return extension;
    }

    public static String safeOriginalName(String originalFilename) {
        String normalized = originalFilename.replace('\\', '/');
        String fileName = normalized.substring(normalized.lastIndexOf('/') + 1).trim();
        if (fileName.isEmpty() || ".".equals(fileName) || "..".equals(fileName)) {
            throw new IllegalArgumentException("非法上传文件名: " + originalFilename);
        }
        return fileName;
    }

    private Path resolveKey(String key) {
        return pathResolver.resolveKey(key);
    }

    private String dataSetStorageKey(Long dataSetId, String storageName) {
        return dataSetDirectoryKey(dataSetId) + "/" + pathResolver.safeSegment(storageName);
    }

    private String dataSetDirectoryKey(Long dataSetId) {
        if (dataSetId == null || dataSetId <= 0) {
            throw new IllegalArgumentException("数据集ID必须大于0");
        }
        return "datasets/" + pathResolver.safeSegment(String.valueOf(dataSetId)) + "/originals";
    }

    public String uploadStorageKey(
            Long dataSetId, String progressId, int index, String originalName) {
        return dataSetStorageKey(dataSetId, uploadStorageName(progressId, index, originalName));
    }

    public List<String> expiredUploadBatches(Duration idle) {
        Path root = resolveKey("runtime/uploads");
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (var directories = Files.list(root)) {
            return directories
                    .filter(Files::isDirectory)
                    .map(path -> path.getFileName().toString())
                    .filter(id -> id.startsWith("upload_") && isUploadExpired(id, idle))
                    .toList();
        } catch (IOException ex) {
            throw new IllegalStateException("清理上传暂存文件失败", ex);
        }
    }

    public boolean isUploadExpired(String id, Duration idle) {
        Path directory = uploadBatchDirectory(id);
        if (!Files.isDirectory(directory)) {
            return false;
        }
        long threshold = System.currentTimeMillis() - idle.toMillis();
        try (var entries = Files.list(directory)) {
            if (Files.getLastModifiedTime(directory).toMillis() >= threshold) {
                return false;
            }
            return entries.allMatch(
                    path -> {
                        try {
                            return Files.getLastModifiedTime(path).toMillis() < threshold;
                        } catch (IOException ex) {
                            return false;
                        }
                    });
        } catch (NoSuchFileException ex) {
            return false;
        } catch (IOException ex) {
            throw new IllegalStateException("检查上传暂存时效失败: " + id, ex);
        }
    }

    private Path uploadPartialPath(String taskNo, int fileIndex) {
        return uploadBatchDirectory(taskNo).resolve(fileIndex + ".part");
    }

    private Path uploadBatchDirectory(String taskNo) {
        return resolveKey("runtime/uploads/" + pathResolver.safeSegment(taskNo));
    }

    private String uploadStorageName(String taskNo, int fileIndex, String originalName) {
        String stableId =
                UUID.nameUUIDFromBytes((taskNo + ":" + fileIndex).getBytes(StandardCharsets.UTF_8))
                        .toString()
                        .replace("-", "");
        return stableId + "." + extensionOf(originalName);
    }

    private GisStoredFile storedFile(
            String storageName, String storageKey, long fileSize, String sha256) {
        return GisStoredFile.builder()
                .storageName(storageName)
                .storageKey(storageKey)
                .storageType("LOCAL")
                .sizeBytes(fileSize)
                .sha256(sha256)
                .build();
    }

    private void move(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(source, target);
        }
    }

    private void readFully(FileChannel channel, byte[] target, int length, long position)
            throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(target, 0, length);
        long current = position;
        while (buffer.hasRemaining()) {
            int read = channel.read(buffer, current);
            if (read < 0) {
                throw new IOException("暂存文件重叠区读取不完整");
            }
            current += read;
        }
    }

    private void writeFully(FileChannel channel, ByteBuffer buffer, long position)
            throws IOException {
        long current = position;
        while (buffer.hasRemaining()) {
            current += channel.write(buffer, current);
        }
    }

    private String sha256(Path path, Consumer<ProgressStage> progressListener)
            throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        long total = Files.size(path);
        long completed = 0;
        reportUploadProgress(progressListener, "VERIFYING", 0, total);
        try (InputStream input = Files.newInputStream(path);
                DigestInputStream digestInput = new DigestInputStream(input, digest)) {
            byte[] buffer = new byte[streamBufferSize];
            int read;
            while ((read = digestInput.read(buffer)) != -1) {
                completed += read;
                reportUploadProgress(progressListener, "VERIFYING", completed, total);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private void reportUploadProgress(
            Consumer<ProgressStage> listener, String step, long completed, long total) {
        if (listener == null) {
            return;
        }
        try {
            String message =
                    switch (step) {
                        case "UPLOADING" -> "接收文件字节";
                        case "CHUNK_CONFIRMED" -> "分块已确认落盘";
                        case "VERIFYING" -> "校验文件完整性";
                        case "UPLOAD_ROLLBACK" -> "分块接收失败，恢复已确认偏移";
                        default -> step;
                    };
            listener.accept(
                    ProgressStage.determinate(step, message, completed, total, ProgressUnit.BYTE));
        } catch (RuntimeException ex) {
            log.debug("上传工作量回报失败: step={}, reason={}", step, ex.getMessage());
        }
    }

    private void truncateQuietly(Path path, long size) {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.WRITE)) {
            channel.truncate(size);
        } catch (IOException cleanupEx) {
            log.warn("回滚失败上传分块失败: path={}, size={}", path, size, cleanupEx);
        }
    }

    private String copyWithDigest(
            String taskNo,
            String originalName,
            MultipartFile file,
            Path target,
            LongConsumer progressListener)
            throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = file.getInputStream();
                DigestInputStream digestInput = new DigestInputStream(input, digest);
                OutputStream output = Files.newOutputStream(target)) {
            byte[] buffer = new byte[1024 * 1024];
            long copiedBytes = 0;
            int read;
            while ((read = digestInput.read(buffer)) != -1) {
                output.write(buffer, 0, read);
                copiedBytes += read;
                if (progressListener != null) {
                    try {
                        progressListener.accept(copiedBytes);
                    } catch (RuntimeException progressEx) {
                        log.debug(
                                "文件存储进度回报失败: taskNo={}, file={}, error={}",
                                taskNo,
                                originalName,
                                progressEx.getMessage());
                    }
                }
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private void delete(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ex) {
            throw new IllegalStateException("删除文件失败: " + path, ex);
        }
    }

    private void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException cleanupEx) {
            log.warn("清理文件失败: {}", path, cleanupEx);
        }
    }

    private void restoreStagedDeletions(List<StagedDeletion> staged) {
        for (int index = staged.size() - 1; index >= 0; index--) {
            StagedDeletion deletion = staged.get(index);
            try {
                if (!Files.exists(deletion.staged())) {
                    continue;
                }
                Files.createDirectories(deletion.source().getParent());
                move(deletion.staged(), deletion.source());
            } catch (IOException restoreEx) {
                log.error(
                        "数据库回滚后恢复待删除文件失败: source={}, staged={}",
                        deletion.source(),
                        deletion.staged(),
                        restoreEx);
            }
        }
    }

    private void deleteDirectoryQuietly(Path directory) {
        if (!Files.exists(directory)) {
            return;
        }
        try {
            Files.walkFileTree(
                    directory,
                    new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
                                throws IOException {
                            Files.deleteIfExists(file);
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(Path current, IOException error)
                                throws IOException {
                            if (error != null) {
                                throw error;
                            }
                            Files.deleteIfExists(current);
                            return FileVisitResult.CONTINUE;
                        }
                    });
        } catch (IOException cleanupEx) {
            log.error("清理待删除目录失败: {}", directory, cleanupEx);
        }
    }

    private record StagedDeletion(Path source, Path staged) {}
}
