package org.ocean.admin.gis.ingestion.raster;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.RasterIngestionReader;

/** 通过 GIF 或 BIGGIF 驱动读取集合及波段信息。 */
public final class GifIngestionReader implements RasterIngestionReader {
    @Override
    public void readMetadata(Source source) throws Exception {
        source.inspect(GisFileFormat.GIF.driverNames());
    }
}
