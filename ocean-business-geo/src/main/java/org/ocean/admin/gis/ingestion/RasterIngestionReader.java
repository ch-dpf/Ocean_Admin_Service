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
    /**
     * 根据当前栅格格式检查文件并读取元数据。
     *
     * @param source 待检查的栅格数据源
     * @throws Exception 读取输入或检查其元数据失败时抛出
     */
    void readMetadata(Source source) throws Exception;

    @FunctionalInterface
    interface Source {
        /**
         * 使用允许的驱动检查栅格并将网格警告交给回调。
         *
         * @param allowedDrivers 允许使用的栅格驱动名称
         * @param check 网格警告的检查回调
         * @throws Exception 读取输入或检查其元数据失败时抛出
         */
        void inspect(Set<String> allowedDrivers, GridWarningCheck check) throws Exception;

        default void inspect(Set<String> allowedDrivers) throws Exception {
            inspect(allowedDrivers, Grib2IngestionReader::checkReportedGrid);
        }
    }

    @FunctionalInterface
    interface GridWarningCheck {
        /**
         * 检查指定波段的网格警告。
         *
         * @param band 产生警告的波段编号
         * @param warning 驱动报告的网格警告
         */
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
