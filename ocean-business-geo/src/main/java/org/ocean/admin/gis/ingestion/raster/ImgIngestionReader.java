package org.ocean.admin.gis.ingestion.raster;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.RasterIngestionReader;
import org.ocean.admin.gis.service.GdalDatasetReader.ReaderException;

import java.util.Locale;

/** 通过 HFA 读取 IMG 以及随组登记的外置数据。 */
public final class ImgIngestionReader implements RasterIngestionReader {
    @Override
    public void readMetadata(Source source) throws Exception {
        try {
            source.inspect(GisFileFormat.IMG.driverNames());
        } catch (Exception ex) {
            if (!(ex instanceof ReaderException) && isExternalDataFailure(ex.getMessage())) {
                throw new ReaderException(
                        "MISSING_REQUIRED_MEMBERS", "GDAL Java 无法读取数据源: " + ex.getMessage());
            }
            throw ex;
        }
    }

    public static boolean isExternalDataFailure(String message) {
        return message != null && message.toLowerCase(Locale.ROOT).contains(".ige");
    }
}
