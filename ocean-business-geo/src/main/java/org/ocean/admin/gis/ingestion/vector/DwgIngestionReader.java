package org.ocean.admin.gis.ingestion.vector;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.VectorIngestionReader;
import tools.jackson.databind.JsonNode;

/** DWG 由当前环境中可用的 CAD 或 DWG 驱动读取。 */
public final class DwgIngestionReader implements VectorIngestionReader {
    @Override
    public GisFileFormat format() {
        return GisFileFormat.DWG;
    }

    @Override
    public ReadOptions readOptions(JsonNode options, String explicitSourceCrs) {
        if (explicitSourceCrs == null) {
            throw new ReadException("MISSING_CRS", "CAD 必须明确提供 sourceCrs");
        }
        return new ReadOptions(explicitSourceCrs);
    }
}
