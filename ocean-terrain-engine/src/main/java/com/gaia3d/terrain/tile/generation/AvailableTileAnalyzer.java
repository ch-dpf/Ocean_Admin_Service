/*
 * SPDX-License-Identifier: MPL-2.0
 * 基于 Gaia3D/mago-3d-terrainer v1.14.2-release，已为本库同 JVM 执行改造。
 */
package com.gaia3d.terrain.tile.generation;

import com.gaia3d.terrain.structure.GeographicExtension;
import com.gaia3d.terrain.tile.core.TileRange;
import com.gaia3d.terrain.tile.custom.AvailableTileSet;
import com.gaia3d.terrain.tile.geotiff.GeoTiffCoverageStore;
import com.gaia3d.terrain.util.GaiaGeoTiffUtils;
import com.gaia3d.util.FileUtils;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.geotools.api.referencing.FactoryException;
import org.geotools.api.referencing.crs.CoordinateReferenceSystem;
import org.geotools.api.referencing.crs.GeographicCRS;
import org.geotools.api.referencing.crs.ProjectedCRS;
import org.geotools.api.referencing.operation.MathTransform;
import org.geotools.coverage.grid.GridCoverage2D;
import org.geotools.coverage.grid.io.imageio.geotiff.GeoTiffException;
import org.geotools.referencing.CRS;
import org.joml.Vector2d;
import org.locationtech.jts.geom.GeometryFactory;

import java.io.File;
import java.io.IOException;
import java.util.*;

@Slf4j
@RequiredArgsConstructor
public class AvailableTileAnalyzer {
    private final TerrainTilingContext context;

    public void calculateAvailableTilesForEachDepth() throws IOException, FactoryException {
        List<String> rasterFileNames = resolveInputRasterFileNames();

        if (rasterFileNames.isEmpty()) {
            log.error("No GeoTiff files found in input paths: {}", resolveConfiguredInputPaths());
            throw new RuntimeException(
                    "Error: No GeoTiff files found in input paths: "
                            + resolveConfiguredInputPaths());
        }

        int geoTiffFilesSize = rasterFileNames.size();
        int geoTiffFilesCount = 0;
        context.beginWork("analyzing", "分析高程源文件", geoTiffFilesSize, "FILE");

        TileRange tilesRange = new TileRange();
        tilesRange.setMinTileX(0);
        tilesRange.setMaxTileX(1);
        tilesRange.setMinTileY(0);
        tilesRange.setMaxTileY(0);
        AvailableTileSet availableTileSet = context.getAvailableTileSet();
        List<TileRange> tileRanges =
                availableTileSet
                        .getMapDepthAvailableTileRanges()
                        .computeIfAbsent(0, k -> new java.util.ArrayList<>());
        tileRanges.add(tilesRange);

        GeoTiffCoverageStore geoTiffCoverageStore = context.getGeoTiffCoverageStore();
        for (String geoTiffFileName : rasterFileNames) {
            context.checkCancelled();
            log.info(
                    "[Pre][Resize GeoTiff][{}/{}] resizing geoTiff : {} ",
                    ++geoTiffFilesCount,
                    geoTiffFilesSize,
                    geoTiffFileName);
            if (context.getMapNoUsableGeotiffPaths().containsKey(geoTiffFileName)) {
                context.advanceWork();
                continue;
            }

            GridCoverage2D originalGridCoverage2D =
                    geoTiffCoverageStore.loadGeoTiffGridCoverage2D(geoTiffFileName);
            CoordinateReferenceSystem crsTarget =
                    originalGridCoverage2D.getCoordinateReferenceSystem2D();
            if (!(crsTarget instanceof ProjectedCRS || crsTarget instanceof GeographicCRS)) {
                log.error(
                        "The supplied grid coverage uses an unsupported crs! You are allowed to use"
                            + " only projected and geographic coordinate reference systems");
                throw new GeoTiffException(
                        null,
                        "The supplied grid coverage uses an unsupported crs! You are allowed to use"
                            + " only projected and geographic coordinate reference systems",
                        null);
            }

            Vector2d pixelSizeMeters = GaiaGeoTiffUtils.getPixelSizeMeters(originalGridCoverage2D);

            GeometryFactory gf = new GeometryFactory();
            CoordinateReferenceSystem crsWgs84 = CRS.decode("EPSG:4326", true);
            MathTransform targetToWgs = CRS.findMathTransform(crsTarget, crsWgs84, true);

            GeographicExtension geographicExtension = new GeographicExtension();
            try {
                GaiaGeoTiffUtils.getGeographicExtension(
                        originalGridCoverage2D, gf, targetToWgs, geographicExtension);
            } catch (Exception ex) {
                log.error(
                        "Error calculating geographic extension for geotiff: {}",
                        geoTiffFileName,
                        ex);
                context.advanceWork();
                continue;
            }

            availableTileSet.addAvailableExtensions(pixelSizeMeters.x, geographicExtension);
            context.advanceWork();
        }
        availableTileSet.recombineTileRanges();

        if (context.getMaximumTileDepth() < 0) {
            context.setMaximumTileDepth(availableTileSet.getMaxAvailableDepth());
        }
    }

    public List<String> resolveInputRasterFileNames() {
        Set<String> rasterFileNames = new LinkedHashSet<>();
        for (String inputPath : resolveConfiguredInputPaths()) {
            context.checkCancelled();
            File inputFile = new File(inputPath);
            if (inputFile.exists() && inputFile.isDirectory()) {
                List<String> paths = new ArrayList<>();
                FileUtils.getFilePathsByExtension(inputFile.getAbsolutePath(), ".tif", paths, true);
                rasterFileNames.addAll(paths);

                paths.clear();
                FileUtils.getFilePathsByExtension(
                        inputFile.getAbsolutePath(), ".tiff", paths, true);
                rasterFileNames.addAll(paths);
            } else if (inputFile.exists() && inputFile.isFile()) {
                String lowerName = inputFile.getName().toLowerCase(Locale.ROOT);
                if (lowerName.endsWith(".tif") || lowerName.endsWith(".tiff")) {
                    rasterFileNames.add(inputFile.getAbsolutePath());
                }
            } else {
                log.error("Input path is not exist or not a directory: {}", inputPath);
                throw new RuntimeException(
                        "Error: Input path is not exist or not a directory: " + inputPath);
            }
        }
        return new ArrayList<>(rasterFileNames);
    }

    private List<String> resolveConfiguredInputPaths() {
        if (context.getInputPaths() != null && !context.getInputPaths().isEmpty()) {
            return context.getInputPaths();
        }
        if (context.getInputPath() != null && !context.getInputPath().isBlank()) {
            return List.of(context.getInputPath());
        }
        return List.of();
    }
}
