package org.ocean.admin.gis.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.ocean.admin.gis.entity.GisVectorFeature;
import org.ocean.admin.gis.entity.GisVectorLayer;
import org.ocean.admin.gis.entity.GisVectorDataSetStyle;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.ocean.admin.gis.vo.GisVectorVO;

import java.util.List;

/** 预览瓦片查询及影响范围变更日志持久化。 */
@Mapper
public interface GisVectorTileMapper {
    /**
     * 记录要素变更及其影响范围。
     *
     * @param dataSetId 数据集编号
     * @param resourceId 矢量资源编号
     * @param requestJson 待保存的变更请求 JSON
     * @param applied 本次变更是否已应用
     * @param before 变更前的几何 JSON
     * @param after 变更后的几何 JSON
     * @return 新建变更记录的编号
     */
    @Select(
            value =
                    """
INSERT INTO ocean_gis.gis_vector_change(data_set_id,resource_id,request,applied,bounds)
SELECT #{dataSetId},#{resourceId},CAST(#{requestJson} AS jsonb),#{applied},
    ST_Envelope(ST_Collect(ST_Transform(ST_Force2D(ST_Intersection(ST_SetSRID(ST_GeomFromGeoJSON(shape),4326),
        ST_MakeEnvelope(-180,-85.0511287798066,180,85.0511287798066,4326))),3857)))
FROM (VALUES(CAST(#{before} AS text)),(CAST(#{after} AS text))) input(shape)
WHERE shape IS NOT NULL RETURNING id
""",
            affectData = true)
    @org.apache.ibatis.annotations.Options(
            flushCache = org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    long recordFeatureChange(
            @Param("dataSetId") Long dataSetId,
            @Param("resourceId") Long resourceId,
            @Param("requestJson") String requestJson,
            @Param("applied") boolean applied,
            @Param("before") String before,
            @Param("after") String after);

    /**
     * 读取数据集中尚未应用的要素变更。
     *
     * @param id 数据集编号
     * @return 符合查询条件的记录列表
     */
    @Select(
            "SELECT id,resource_id,request::text AS request_json FROM ocean_gis.gis_vector_change"
                + " WHERE data_set_id=#{id} AND NOT applied ORDER BY id")
    List<GisVectorVO.PendingChange> pendingChanges(Long id);

    /**
     * 将指定变更标记为已应用并清空暂存请求。
     *
     * @param id 变更记录编号
     * @return 受影响的记录数
     */
    @Update("UPDATE ocean_gis.gis_vector_change SET applied=true,request=NULL WHERE id=#{id}")
    int completeChange(long id);

    /**
     * 查询数据集最后一条变更的编号。
     *
     * @param id 数据集编号
     * @return 最新变更编号，无变更时为 0
     */
    @Select("SELECT COALESCE(max(id),0) FROM ocean_gis.gis_vector_change WHERE data_set_id=#{id}")
    long latestChange(Long id);

    /**
     * 读取游标之后的变更和影响范围。
     *
     * @param id 数据集编号
     * @param after 上一个已处理记录的游标编号
     * @return 变更列表的 JSON 文本
     */
    @Select(
            """
SELECT COALESCE(jsonb_agg(jsonb_build_object('id',id::text,'globalChange',global_change,'bounds',
    CASE WHEN bounds IS NULL THEN NULL ELSE jsonb_build_array(ST_XMin(Box3D(bounds)),ST_YMin(Box3D(bounds)),
        ST_XMax(Box3D(bounds)),ST_YMax(Box3D(bounds))) END) ORDER BY id),'[]'::jsonb)::text
FROM (SELECT * FROM ocean_gis.gis_vector_change WHERE data_set_id=#{id} AND id>#{after} ORDER BY id LIMIT 257) c
""")
    String changes(@Param("id") Long id, @Param("after") long after);

    /**
     * 计算指定瓦片范围内最新的变更版本。
     *
     * @param id 数据集编号
     * @param z 瓦片缩放级别
     * @param x 瓦片列号
     * @param y 瓦片行号
     * @param margin 瓦片范围的扩展比例
     * @return 影响指定瓦片的最新变更编号，无变更时为 0
     */
    @Select(
            """
SELECT COALESCE(max(id),0) FROM ocean_gis.gis_vector_change
WHERE data_set_id=#{id} AND (global_change OR ST_Intersects(bounds,
    ST_Expand(ST_TileEnvelope(#{z},#{x},#{y}),40075016.68557849/power(2,#{z})*#{margin})))
""")
    long tileRevision(
            @Param("id") Long id,
            @Param("z") int z,
            @Param("x") int x,
            @Param("y") int y,
            @Param("margin") double margin);

    /**
     * 读取与瓦片范围相交的候选图层。
     *
     * @param id 数据集编号
     * @param bbox 查询使用的空间边界框
     * @return 符合查询条件的记录列表
     */
    List<GisVectorLayer> tileLayers(@Param("id") Long id, @Param("b") double[] bbox);

    /**
     * 按要素游标读取与瓦片范围相交的要素。
     *
     * @param layerId 矢量图层编号
     * @param after 上一个已处理记录的游标编号
     * @param bbox 查询使用的空间边界框
     * @return 符合查询条件的记录列表
     */
    @Select(
            "SELECT id,layer_id,source_layer_id,ST_AsGeoJSON(geom,15,0) AS"
                + " geometry_json,properties::text AS properties_json,source_feature_id::text AS"
                + " source_feature_id,source_feature_index,source_geometry_path,classification_rule_key,version"
                + " FROM ocean_gis.gis_vector_feature WHERE layer_id=#{layerId} AND deleted=0 AND"
                + " id>#{after} AND"
                + " ST_Intersects(geom,ST_MakeEnvelope(#{b[0]},#{b[1]},#{b[2]},#{b[3]},4326)) ORDER"
                + " BY id LIMIT 100")
    List<GisVectorFeature> tileFeatures(
            @Param("layerId") Long layerId, @Param("after") long after, @Param("b") double[] bbox);

    /**
     * 查询生成预览瓦片所需的数据集样式状态。
     *
     * @param dataSetId 数据集编号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisVectorDataSetStyle tileState(@Param("dataSetId") Long dataSetId);

    /**
     * 为当前事务设置查询超时时间、JIT 和执行计划缓存选项。
     *
     * @param milliseconds 超时毫秒数
     * @return 数据库返回的事务配置值
     */
    String setTileQueryTimeout(@Param("milliseconds") int milliseconds);

    /**
     * 按样式和字节限制生成数据集的矢量瓦片。
     *
     * @param dataSetId 数据集编号
     * @param policy 瓦片生成策略的 JSON 定义
     * @param z 瓦片缩放级别
     * @param x 瓦片列号
     * @param y 瓦片行号
     * @param maxBytes 瓦片输出的字节上限
     * @return 符合条件的记录，未找到时返回 null
     */
    GisVectorVO.TilePayload dataSetTile(
            @Param("dataSetId") Long dataSetId,
            @Param("policyJson") String policy,
            @Param("z") int z,
            @Param("x") int x,
            @Param("y") int y,
            @Param("maxBytes") int maxBytes);
}
