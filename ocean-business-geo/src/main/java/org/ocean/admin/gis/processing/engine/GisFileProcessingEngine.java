package org.ocean.admin.gis.processing.engine;

import org.ocean.admin.gis.progress.ProgressStage;
import org.ocean.admin.gis.processing.GisProcessingWorkspace;
import org.ocean.admin.gis.processing.GisProcessingType;
import org.ocean.admin.gis.dto.GisProcessingParameters;

import java.nio.file.Path;
import java.util.List;
import java.util.function.Consumer;

/** 将多个文件或目录输入处理为统一瓦片集的引擎契约。 */
public interface GisFileProcessingEngine {

    /**
     * 返回当前引擎负责的任务类型。
     *
     * @return 引擎支持的处理类型
     */
    GisProcessingType type();

    /**
     * 校验任务输入的文件名、扩展名以及实际内容。
     *
     * @param originalName 上传时的原始文件名
     * @param extension 输入文件的扩展名
     * @param inputPath 实际输入文件的路径
     */
    void validate(String originalName, String extension, Path inputPath);

    /** 使用任务参数处理多个输入文件并生成一个统一瓦片集。 */
    void process(List<Path> inputPaths, GisProcessingWorkspace workspace,
            GisProcessingParameters parameters, Consumer<ProgressStage> progressListener);

    /** 使用任务参数处理目录输入。 */
    default void processFolder(Path inputFolder, GisProcessingWorkspace workspace,
            GisProcessingParameters parameters,
            Consumer<ProgressStage> progressListener) {
        throw new UnsupportedOperationException(type().name() + "引擎不支持目录输入");
    }
}
