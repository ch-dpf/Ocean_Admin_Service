package org.ocean.admin.gis.ingestion;

import org.ocean.admin.gis.entity.GisFileFormat;
import org.ocean.admin.gis.ingestion.raster.GeoTiffIngestionReader;
import org.ocean.admin.gis.ingestion.raster.GifIngestionReader;
import org.ocean.admin.gis.ingestion.raster.Grib2IngestionReader;
import org.ocean.admin.gis.ingestion.raster.ImgIngestionReader;
import org.ocean.admin.gis.ingestion.raster.JpegIngestionReader;
import org.ocean.admin.gis.ingestion.raster.PngIngestionReader;

import java.util.Set;

/** 栅格格式选择本格式的读取规则，隔离进程负责通用的网格及波段检查。 */
public interface RasterIngestionReader {
    void readMetadata(Source source) throws Exception;

    @FunctionalInterface
    interface Source {
        void inspect(Set<String> allowedDrivers, GridWarningCheck check) throws Exception;

        default void inspect(Set<String> allowedDrivers) throws Exception {
            inspect(allowedDrivers, Grib2IngestionReader::checkReportedGrid);
        }
    }

    @FunctionalInterface
    interface GridWarningCheck {
        void check(int band, String warning);
    }

    static RasterIngestionReader forFormat(GisFileFormat format) {
        return switch (format) {
            case GEOTIFF -> new GeoTiffIngestionReader();
            case IMG -> new ImgIngestionReader();
            case JPG -> new JpegIngestionReader();
            case PNG -> new PngIngestionReader();
            case GIF -> new GifIngestionReader();
            case GRIB2 -> new Grib2IngestionReader();
            default -> throw new IllegalArgumentException("文件组格式不支持栅格接入: " + format);
        };
    }
}
