/*
 * SPDX-License-Identifier: MPL-2.0
 * 基于 Gaia3D/mago-3d-terrainer v1.14.2-release，已为本库同 JVM 执行改造。
 */
package com.gaia3d.terrain.tile.generation;

import org.geotools.api.referencing.FactoryException;
import org.geotools.api.referencing.operation.TransformException;
import java.io.IOException;

/** 格式相关生成阶段；公共栅格预处理由任务上下文提供。 */
public interface TerrainTileGenerator extends AutoCloseable {
    /**
     * 使用预处理结果生成地形瓦片。
     *
     * @throws IOException 读取、写入或关闭相关资源失败时抛出
     * @throws FactoryException 无法创建地形处理所需的引用系时抛出
     * @throws TransformException 执行空间坐标转换失败时抛出
     */
    void generate() throws IOException, FactoryException, TransformException;

    /**
     * 关闭生成器并释放任务资源。
     */
    @Override void close();
}
