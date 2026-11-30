package org.ocean.admin.gis.ingestion.vector;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.VectorIngestionReader;
import tools.jackson.databind.JsonNode;

/** Shapefile 使用同组的索引、属性表和可选投影文件。 */
public final class ShpIngestionReader implements VectorIngestionReader {
    @Override
    public GisFileFormat format() {
        return GisFileFormat.SHP;
    }

    @Override
    public ReadOptions readOptions(JsonNode options, String explicitSourceCrs) {
        return new ReadOptions(explicitSourceCrs);
    }
}
