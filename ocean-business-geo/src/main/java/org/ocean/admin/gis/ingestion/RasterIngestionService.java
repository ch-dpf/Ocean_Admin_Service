package org.ocean.admin.gis.ingestion;

import lombok.RequiredArgsConstructor;
import org.ocean.admin.gis.entity.GisFileGroup;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.progress.ProgressUnit;
import org.ocean.admin.gis.service.FileSpatialMetadataService.MetadataOutput;
import org.ocean.admin.gis.service.GdalDatasetReader;
import org.ocean.admin.gis.service.RasterSpatialMetadataExtractor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.function.Consumer;

/** 读取栅格文件组的空间元数据，供详情和切片预检使用。 */
@Service
@RequiredArgsConstructor
public class RasterIngestionService {
    private final GdalDatasetReader datasetReader;
    private final RasterSpatialMetadataExtractor rasterExtractor;

    public void readMetadata(
            GisFileGroup group,
            List<GisFileMeta> members,
            boolean terrain,
            Runnable heartbeat,
            Consumer<ProgressStage> progress,
            MetadataOutput output)
            throws Exception {
        try (var context =
                datasetReader.prepareRasterMetadata(group, members, heartbeat, progress)) {
            progress.accept(
                    ProgressStage.determinate(
                            "METADATA_READING", "读取文件组空间信息", 0, 1, ProgressUnit.OPERATION));
            for (var source : context.rasterMetadata()) {
                heartbeat.run();
                var item = output.add(source.key(), source.name());
                rasterExtractor.extract(source.metadata(), item, terrain);
                output.preserveSource(
                        item, source.sourceCrs(), source.sourceExtent(), source.metadata());
            }
            context.verifySources();
        }
    }
}
