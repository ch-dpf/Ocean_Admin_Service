package org.ocean.admin.gis.storage;

import org.ocean.admin.gis.entity.GisVectorFeature;
import org.ocean.admin.gis.entity.GisVectorLayer;
import org.ocean.admin.gis.entity.GisVectorResource;

import java.io.IOException;
import java.util.List;

/** 工作要素的查询与有界导出；事务、版本及写入恢复由业务层统一协调。 */
public interface VectorFeatureStore {
    /**
     * 返回当前实现负责的矢量存储类型。
     *
     * @return 存储类型标识
     */
    String storageType();

    /**
     * 按游标、空间范围或要素编号读取图层要素。
     *
     * @param layer 矢量图层记录
     * @param resource 查询或写入所用的存储资源
     * @param after 上一个已处理记录的游标编号
     * @param limit 最多返回的记录数
     * @param bbox 查询使用的空间边界框
     * @param featureId 矢量要素编号
     * @return 符合查询条件的记录列表
     * @throws IOException 读取、写入或关闭相关资源失败时抛出
     */
    List<GisVectorFeature> features(GisVectorLayer layer, GisVectorResource resource,
            long after, int limit, double[] bbox, Long featureId) throws IOException;

    /**
     * 分批读取指定资源的图层要素并交给导出回调。
     *
     * @param resource 查询或写入所用的存储资源
     * @param layers 需要导出的矢量图层列表
     * @param consumer 接收每批导出要素的回调
     * @throws IOException 读取、写入或关闭相关资源失败时抛出
     */
    void export(GisVectorResource resource, List<GisVectorLayer> layers, BatchConsumer consumer) throws IOException;

    @FunctionalInterface
    interface BatchConsumer {
        /**
         * 处理本批次的导出要素。
         *
         * @param features 当前批次的要素列表
         * @throws IOException 读取、写入或关闭相关资源失败时抛出
         */
        void accept(List<GisVectorFeature> features) throws IOException;
    }
}
