package org.ocean.admin.gis.ingestion.vector;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.VectorIngestionReader;
import tools.jackson.databind.JsonNode;

/** 由 GPX 驱动提供航点、路线和轨迹图层。 */
public final class GpxIngestionReader implements VectorIngestionReader {
    @Override
    public GisFileFormat format() {
        return GisFileFormat.GPX;
    }

    @Override
    public ReadOptions readOptions(JsonNode options, String explicitSourceCrs) {
        return new ReadOptions(explicitSourceCrs);
    }
}
