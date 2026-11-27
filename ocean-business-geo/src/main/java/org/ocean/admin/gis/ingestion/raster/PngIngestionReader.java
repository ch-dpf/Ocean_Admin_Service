package org.ocean.admin.gis.ingestion.raster;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.RasterIngestionReader;

/** 保留 PNG 的源波段、调色板及定位信息。 */
public final class PngIngestionReader implements RasterIngestionReader {
    @Override
    public void readMetadata(Source source) throws Exception {
        source.inspect(GisFileFormat.PNG.driverNames());
    }
}
