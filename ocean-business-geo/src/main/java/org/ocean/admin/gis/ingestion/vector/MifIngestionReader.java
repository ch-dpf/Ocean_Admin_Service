package org.ocean.admin.gis.ingestion.vector;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.VectorIngestionReader;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.regex.Pattern;

/** 无属性列的 MIF 可以单文件接入。 */
public final class MifIngestionReader implements VectorIngestionReader {
    private static final Pattern NO_COLUMNS = Pattern.compile("(?im)^\\s*Columns\\s+0\\s*$");

    @Override
    public GisFileFormat format() {
        return GisFileFormat.MIF;
    }

    @Override
    public Set<String> requiredCompanions(Path entry) {
        try (InputStream stream = Files.newInputStream(entry)) {
            String header = new String(stream.readNBytes(65536), StandardCharsets.ISO_8859_1);
            if (NO_COLUMNS.matcher(header).find()) {
                return Set.of();
            }
            return format().requiredExtensions();
        } catch (IOException ex) {
            throw new ReadException("SOURCE_READ_FAILED", "无法读取 MIF 结构头");
        }
    }

    @Override
    public ReadOptions readOptions(JsonNode options, String explicitSourceCrs) {
        return new ReadOptions(explicitSourceCrs);
    }
}
