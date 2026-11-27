package org.ocean.admin.gis.ingestion.raster;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.RasterIngestionReader;

/** 读取 GeoTIFF 网格以及受控定位配套信息。 */
public final class GeoTiffIngestionReader implements RasterIngestionReader {
    @Override
    public void readMetadata(Source source) throws Exception {
        source.inspect(GisFileFormat.GEOTIFF.driverNames());
    }
}
