package org.ocean.admin.gis.terrain.engine;

import org.ocean.admin.gis.progress.ProgressStage;

/** 接收地形引擎的结构化工作量进度。 */
@FunctionalInterface
public interface TerrainProgressListener {

    TerrainProgressListener NO_OP = progress -> { };

    /**
     * 接收地形处理的最新阶段进度。
     *
     * @param stage 当前处理阶段的进度快照
     */
    void onProgress(ProgressStage stage);
}
