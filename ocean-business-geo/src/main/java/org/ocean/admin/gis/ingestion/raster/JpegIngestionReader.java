package org.ocean.admin.gis.ingestion.raster;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.RasterIngestionReader;

/** 使用 JPEG 驱动读取图像及随组登记的定位信息。 */
public final class JpegIngestionReader implements RasterIngestionReader {
    @Override
    public void readMetadata(Source source) throws Exception {
        source.inspect(GisFileFormat.JPG.driverNames());
    }
}
