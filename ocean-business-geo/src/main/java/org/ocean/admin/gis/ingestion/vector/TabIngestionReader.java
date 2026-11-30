package org.ocean.admin.gis.ingestion.vector;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.VectorIngestionReader;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 读取 TAB 描述中的数据文件引用，由受控目录校验实际路径。 */
public final class TabIngestionReader implements VectorIngestionReader {
    private static final Pattern FILE_REFERENCE = Pattern.compile("(?im)^\\s*File\\s+\"([^\"]+)\"");
    private static final Pattern NATIVE_TABLE =
            Pattern.compile("(?im)^\\s*Type\\s+NATIVE(?:\\s|$)");

    @Override
    public GisFileFormat format() {
        return GisFileFormat.TAB;
    }

    @Override
    public ReadOptions readOptions(JsonNode options, String explicitSourceCrs) {
        return new ReadOptions(explicitSourceCrs);
    }

    public static List<String> references(Path entry) throws IOException {
        if (Files.size(entry) > 1024 * 1024) {
            throw new ReadException("INVALID_TAB", "TAB 描述文件超过安全读取限额");
        }
        String content = Files.readString(entry, StandardCharsets.ISO_8859_1);
        var matches = FILE_REFERENCE.matcher(content);
        List<String> references = new ArrayList<>();
        while (matches.find()) {
            references.add(matches.group(1));
        }
        // 原生二进制表通过同名 DAT/MAP/ID 隐式定位数据文件。
        if (references.isEmpty() && !NATIVE_TABLE.matcher(content).find()) {
            throw new ReadException("INVALID_TAB_REFERENCE", "TAB 没有可核验的本地数据文件引用");
        }
        return references;
    }
}
