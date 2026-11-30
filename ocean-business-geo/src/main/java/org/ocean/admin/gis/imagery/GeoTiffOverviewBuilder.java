package org.ocean.admin.gis.imagery;

import org.geotools.gce.geotiff.GeoTiffReader;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.image.RenderedImage;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;

/** 使用标准 ImageIO 接口生成 GeoTools 可识别的外部多页 TIFF overview。 */
public class GeoTiffOverviewBuilder {

    private static final int OVERVIEW_FACTOR = 2;
    private static final int TIFF_TILE_SIZE = 256;
    private static final long BIG_TIFF_THRESHOLD = 3_500_000_000L;

    public int build(
            Path baseTiff,
            RenderedImage base,
            int minimumSize,
            ImageryTileOptions.Resampling resampling)
            throws IOException {
        Path source = baseTiff.toAbsolutePath().normalize();
        Path overview = overviewPath(source);
        Path temporary = overview.resolveSibling(overview.getFileName() + ".tmp");
        Files.deleteIfExists(temporary);

        ImageWriter writer = null;
        try {
            List<OverviewSize> levels =
                    overviewSizes(base.getWidth(), base.getHeight(), minimumSize);
            if (levels.isEmpty()) {
                Files.deleteIfExists(overview);
                return 0;
            }

            writer = tiffSequenceWriter();
            try (ImageOutputStream output = ImageIO.createImageOutputStream(temporary.toFile())) {
                if (output == null) {
                    throw new IOException("无法创建外部 overview 输出流: " + temporary);
                }
                writer.setOutput(output);
                writer.prepareWriteSequence(null);
                boolean forceBigTiff =
                        levels.stream().mapToLong(size -> 4L * size.width() * size.height()).sum()
                                >= BIG_TIFF_THRESHOLD;
                RenderedImage previous = base;
                Object interpolation =
                        resampling == ImageryTileOptions.Resampling.NEAREST
                                ? RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR
                                : RenderingHints.VALUE_INTERPOLATION_BILINEAR;
                // 从内存中的上一级逐级缩小，预乘透明度使无效像素不向邻域渗色。
                for (var size : levels) {
                    var image =
                            new BufferedImage(
                                    size.width(), size.height(), BufferedImage.TYPE_4BYTE_ABGR_PRE);
                    var graphics = image.createGraphics();
                    try {
                        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, interpolation);
                        var transform =
                                AffineTransform.getScaleInstance(
                                        (double) size.width() / previous.getWidth(),
                                        (double) size.height() / previous.getHeight());
                        transform.translate(-previous.getMinX(), -previous.getMinY());
                        graphics.drawRenderedImage(previous, transform);
                    } finally {
                        graphics.dispose();
                    }
                    writer.writeToSequence(
                            new IIOImage(image, null, null),
                            writeParameters(writer, image, forceBigTiff));
                    previous = image;
                }
                writer.endWriteSequence();
                output.flush();
            }
            moveAtomically(temporary, overview);
            return levels.size();
        } catch (Exception ex) {
            Files.deleteIfExists(temporary);
            if (ex instanceof IOException ioException) {
                throw ioException;
            }
            throw new IOException("构建外部 GeoTIFF overview 失败: " + ex.getMessage(), ex);
        } finally {
            if (writer != null) {
                writer.dispose();
            }
        }
    }

    public int validate(Path baseTiff, int minimumSize) throws IOException {
        GeoTiffReader reader = null;
        try {
            reader = new GeoTiffReader(baseTiff.toFile());
            int width = reader.getOriginalGridRange().getSpan(0);
            int height = reader.getOriginalGridRange().getSpan(1);
            int expected = overviewSizes(width, height, minimumSize).size();
            double[][] resolutions = reader.getResolutionLevels();
            int actual = resolutions == null ? 0 : Math.max(0, resolutions.length - 1);
            if (actual < expected) {
                throw new IOException(
                        "GeoTIFF overview 数量不足，期望" + expected + "层，实际" + actual + "层");
            }
            return actual;
        } finally {
            if (reader != null) {
                reader.dispose();
            }
        }
    }

    public Path overviewPath(Path baseTiff) {
        return baseTiff.resolveSibling(baseTiff.getFileName() + ".ovr");
    }

    private List<OverviewSize> overviewSizes(int width, int height, int minimumSize) {
        List<OverviewSize> levels = new ArrayList<>();
        int currentWidth = width;
        int currentHeight = height;
        while (Math.max(currentWidth, currentHeight) > minimumSize) {
            currentWidth = Math.max(1, (currentWidth + OVERVIEW_FACTOR - 1) / OVERVIEW_FACTOR);
            currentHeight = Math.max(1, (currentHeight + OVERVIEW_FACTOR - 1) / OVERVIEW_FACTOR);
            levels.add(new OverviewSize(currentWidth, currentHeight));
        }
        return levels;
    }

    private ImageWriter tiffSequenceWriter() throws IOException {
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("TIFF");
        ImageWriter fallback = null;
        while (writers.hasNext()) {
            ImageWriter candidate = writers.next();
            if (!candidate.canWriteSequence()) {
                candidate.dispose();
                continue;
            }
            if (candidate.getClass().getName().toLowerCase(Locale.ROOT).contains("geosolutions")) {
                if (fallback != null) {
                    fallback.dispose();
                }
                return candidate;
            }
            if (fallback == null) {
                fallback = candidate;
            } else {
                candidate.dispose();
            }
        }
        if (fallback != null) {
            return fallback;
        }
        throw new IOException("当前 JVM 没有支持多页写入的 TIFF ImageWriter");
    }

    private ImageWriteParam writeParameters(
            ImageWriter writer, RenderedImage image, boolean forceBigTiff) {
        ImageWriteParam parameters = writer.getDefaultWriteParam();
        if (parameters.canWriteCompressed()) {
            String compression = preferredCompression(parameters.getCompressionTypes());
            if (compression != null) {
                parameters.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
                parameters.setCompressionType(compression);
            }
        }
        if (parameters.canWriteTiles()) {
            parameters.setTilingMode(ImageWriteParam.MODE_EXPLICIT);
            parameters.setTiling(
                    Math.min(TIFF_TILE_SIZE, image.getWidth()),
                    Math.min(TIFF_TILE_SIZE, image.getHeight()),
                    0,
                    0);
        }
        if (forceBigTiff) {
            enableBigTiff(parameters);
        }
        return parameters;
    }

    private String preferredCompression(String[] compressionTypes) {
        if (compressionTypes == null) {
            return null;
        }
        for (String preferred : List.of("Deflate", "LZW")) {
            for (String available : compressionTypes) {
                if (preferred.equalsIgnoreCase(available)) {
                    return available;
                }
            }
        }
        return null;
    }

    private void enableBigTiff(ImageWriteParam parameters) {
        try {
            Method method = parameters.getClass().getMethod("setForceToBigTIFF", boolean.class);
            method.invoke(parameters, true);
        } catch (ReflectiveOperationException ignored) {
            // 标准 ImageIO writer 没有 BigTIFF 扩展时保持其默认行为。
        }
    }

    private void moveAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(
                    source,
                    target,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException ex) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private record OverviewSize(int width, int height) {}
}
