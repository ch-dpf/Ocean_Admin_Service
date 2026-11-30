package org.ocean.admin.gis.ingestion.vector;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.VectorIngestionReader;
import tools.jackson.databind.JsonNode;

/** DXF 要求显式指定图纸坐标系后才进行空间转换。 */
public final class DxfIngestionReader implements VectorIngestionReader {
    @Override
    public GisFileFormat format() {
        return GisFileFormat.DXF;
    }

    @Override
    public ReadOptions readOptions(JsonNode options, String explicitSourceCrs) {
        if (explicitSourceCrs == null) {
            throw new ReadException("MISSING_CRS", "CAD 必须明确提供 sourceCrs");
        }
        return new ReadOptions(explicitSourceCrs);
    }
}
