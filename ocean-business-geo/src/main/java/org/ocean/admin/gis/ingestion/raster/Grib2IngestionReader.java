package org.ocean.admin.gis.ingestion.raster;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.RasterIngestionReader;
import org.ocean.admin.gis.service.GdalDatasetReader.ReaderException;

/** 读取 GRIB 子数据集并保留逐波段的网格检查。 */
public final class Grib2IngestionReader implements RasterIngestionReader {
    @Override
    public void readMetadata(Source source) throws Exception {
        source.inspect(GisFileFormat.GRIB2.driverNames(), Grib2IngestionReader::checkReportedGrid);
    }

    /** GRIB 容器可能报告统一尺寸，实际网格不一致通过波段试读的原生警告识别。 */
    public static void checkReportedGrid(int band, String warning) {
        if (warning.contains("Georeferencing of band") && warning.contains("data access may be incomplete")) {
            throw new ReaderException("INCONSISTENT_RASTER_GRID",
                    "波段 " + band + " 的实际网格与容器不一致，定位或读取可能不完整: " + warning);
        }
    }
}
