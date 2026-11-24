package org.ocean.admin.gis.imagery;

import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.processing.GisProcessingWorkspace;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

/** 影像数据处理流程管道 */
@Slf4j
public class ImageryPipeline {

    private final GeoTiffPreprocessor preprocessor;
    private final GeoTiffTileGenerator tileGenerator;

    public ImageryPipeline(GeoTiffPreprocessor preprocessor,
            GeoTiffTileGenerator tileGenerator) {
        this.preprocessor = preprocessor;
        this.tileGenerator = tileGenerator;
    }

    public void execute(List<Path> sources, GisProcessingWorkspace workspace,
            ImageryTileOptions options,
            Consumer<ProgressStage> progressListener) {
        long pipelineStartedAt = System.nanoTime();
        PipelinePhase phase = PipelinePhase.PREPROCESSING;
        boolean successful = false;
        log.info("[Imagery][Pipeline] 开始执行影像处理，源文件: {}, 输出目录: {}",
                sources, workspace.outputPath());
        try {
            GeoTiffTileGenerator.MosaicPlan plan = tileGenerator.plan(sources, options, progressListener);
            var prepared = preprocessor.prepare(plan.sources(), options, progressListener);

            phase = PipelinePhase.TILING;
            tileGenerator.generate(plan, prepared, workspace.outputKey(), workspace.outputPath(),
                    options, progressListener);
            successful = true;
        } catch (Exception ex) {
            log.error("[Imagery][Pipeline] 影像处理失败，阶段: {}, 源文件: {}",
                    phase.displayName, sources, ex);
            throw new IllegalStateException("影像集合处理失败: " + ex.getMessage(), ex);
        } finally {
            log.info("[Imagery][Pipeline] 影像处理流程结束，结果: {}, 最后阶段: {}, 总耗时: {} ms",
                    successful ? "成功" : "失败", phase.displayName,
                    elapsedMillis(pipelineStartedAt));
        }
    }

    private long elapsedMillis(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    private enum PipelinePhase {
        PREPROCESSING("预处理"),
        TILING("切片");

        private final String displayName;

        PipelinePhase(String displayName) {
            this.displayName = displayName;
        }
    }
}
