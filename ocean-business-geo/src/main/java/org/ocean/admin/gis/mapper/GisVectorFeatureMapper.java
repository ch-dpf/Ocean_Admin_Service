package org.ocean.admin.gis.mapper;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.ocean.admin.gis.entity.GisVectorFeature;
import org.ocean.admin.gis.entity.GisVectorLayer;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Delete;
import org.ocean.admin.gis.vo.GisVectorVO;

import java.util.List;

/** 矢量工作图层与要素的空间持久化。 */
@Mapper
public interface GisVectorFeatureMapper {

    /**
     * 更新外部包图层的要素数量、范围和几何类型。
     *
     * @param id 记录编号
     * @param count 要素总数
     * @param extent 图层的空间范围
     * @param types 图层包含的几何类型
     * @return 受影响的记录数
     */
    @Update(
            """
UPDATE ocean_gis.gis_vector_layer SET feature_count=#{count},
    geographic_extent=ST_SetSRID(ST_GeomFromGeoJSON(#{extent}),4326),geometry_types=CAST(#{types} AS jsonb),
    data_version=data_version+1,update_time=CURRENT_TIMESTAMP WHERE id=#{id} AND deleted=0
""")
    int updatePackageLayer(
            @Param("id") Long id,
            @Param("count") long count,
            @Param("extent") String extent,
            @Param("types") String types);

    /**
     * 将矢量资源关联到指定图层。
     *
     * @param layerId 矢量图层编号
     * @param resourceId 矢量资源编号
     * @return 受影响的记录数
     */
    @Update(
            "UPDATE ocean_gis.gis_vector_layer SET"
                + " resource_id=#{resourceId},data_version=data_version+1 WHERE id=#{layerId} AND"
                + " deleted=0")
    int assignResource(@Param("layerId") Long layerId, @Param("resourceId") Long resourceId);

    /**
     * 删除指定图层在数据库中保存的要素。
     *
     * @param layerId 矢量图层编号
     * @return 受影响的记录数
     */
    @Delete("DELETE FROM ocean_gis.gis_vector_feature WHERE layer_id=#{layerId}")
    int purgeLayerFeatures(Long layerId);

    /**
     * 查询数据集下的矢量图层。
     *
     * @param id 记录编号
     * @return 符合查询条件的记录列表
     */
    @Select(
            "SELECT"
                + " id,data_set_id,source_file_id,resource_id,source_layer_id,layer_key,layer_name,"
                + "group_id,original_group_id,"
                + "geometry_type,assignment_mode,enabled,style_mode,presentation_version,"
                + "layer_status,feature_count,data_version"
                + " FROM ocean_gis.gis_vector_layer WHERE data_set_id=#{id} AND deleted=0 AND"
                + " layer_status='READY' ORDER BY id")
    List<GisVectorLayer> dataSetLayers(Long id);

    /**
     * 按要素编号游标批量读取导出记录。
     *
     * @param layerId 矢量图层编号
     * @param after 上一个已处理记录的游标编号
     * @param limit 最多返回的记录数
     * @return 符合查询条件的记录列表
     */
    @Select(
            "SELECT id,layer_id,source_layer_id,ST_AsGeoJSON(geom,15,0) AS"
                + " geometry_json,properties::text AS properties_json,source_feature_id::text AS"
                + " source_feature_id,source_feature_index,source_geometry_path,"
                + "classification_rule_key,version,create_time,update_time"
                + " FROM ocean_gis.gis_vector_feature WHERE layer_id=#{layerId} AND deleted=0 AND"
                + " id>#{after} ORDER BY id LIMIT #{limit}")
    List<GisVectorFeature> exportFeatures(
            @Param("layerId") Long layerId, @Param("after") long after, @Param("limit") int limit);

    /**
     * 判断数据集是否包含外部包存储的图层。
     *
     * @param id 记录编号
     * @return 存在外部包存储图层时返回 true
     */
    @Select(
            "SELECT EXISTS(SELECT 1 FROM ocean_gis.gis_vector_layer l JOIN"
                + " ocean_gis.gis_vector_resource r ON r.id=l.resource_id WHERE l.data_set_id=#{id}"
                + " AND l.deleted=0 AND r.storage_type='GPKG')")
    boolean hasPackageLayers(Long id);

    /**
     * 登记新的矢量图层。
     *
     * @param layer 矢量图层记录
     * @return 受影响的记录数
     */
    int insertLayer(@Param("l") GisVectorLayer layer);

    /**
     * 删除指定来源尚处于提取阶段的图层。
     *
     * @param fileId 来源文件编号
     * @return 受影响的记录数
     */
    int deleteExtractingLayersBySource(@Param("fileId") Long fileId);

    /**
     * 查询指定文件提取出的矢量图层。
     *
     * @param fileId 来源文件编号
     * @return 符合查询条件的记录列表
     */
    List<GisVectorLayer> layersBySource(@Param("fileId") Long fileId);

    /**
     * 更新矢量图层的处理状态。
     *
     * @param id 记录编号
     * @param status 目标处理状态
     * @return 受影响的记录数
     */
    int setLayerStatus(@Param("id") Long id, @Param("status") String status);

    /**
     * 按数据集、组或来源文件分页查询图层。
     *
     * @param page 分页参数
     * @param dataSetId 数据集编号
     * @param groupId 矢量分组或文件组编号
     * @param sourceFileId 来源文件编号
     * @return 包含记录和分页信息的结果
     */
    Page<GisVectorLayer> pageLayers(
            Page<GisVectorLayer> page,
            @Param("dataSetId") Long dataSetId,
            @Param("groupId") Long groupId,
            @Param("sourceFileId") Long sourceFileId);

    /**
     * 按预期版本更新图层展示配置。
     *
     * @param layer 矢量图层记录
     * @param expected 用于并发控制的预期版本
     * @return 受影响的记录数
     */
    int updatePresentation(@Param("l") GisVectorLayer layer, @Param("expected") long expected);

    /**
     * 查询指定矢量图层。
     *
     * @param id 记录编号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisVectorLayer layer(@Param("id") Long id);

    /**
     * 锁定矢量图层以便后续更新。
     *
     * @param id 记录编号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisVectorLayer lockLayer(@Param("id") Long id);

    /**
     * 根据当前要素重新计算图层统计信息。
     *
     * @param id 记录编号
     * @return 受影响的记录数
     */
    int refreshLayer(@Param("id") Long id);

    /**
     * 删除指定的矢量图层。
     *
     * @param id 记录编号
     * @return 受影响的记录数
     */
    int deleteLayer(@Param("id") Long id);

    /**
     * 返回批量输入中首个几何校验错误。
     *
     * @param items 待校验或写入的要素列表
     * @return 符合条件的记录，未找到时返回 null
     */
    GisVectorVO.GeometryError firstGeometryError(@Param("items") List<GisVectorFeature> items);

    /**
     * 查询批量输入中的几何校验问题。
     *
     * @param items 待校验或写入的要素列表
     * @return 符合查询条件的记录列表
     */
    List<GisVectorVO.GeometryIssue> geometryIssues(@Param("items") List<GisVectorFeature> items);

    /**
     * 批量写入矢量要素。
     *
     * @param items 待校验或写入的要素列表
     * @return 受影响的记录数
     */
    int insertFeatures(@Param("items") List<GisVectorFeature> items);

    /**
     * 按游标和空间范围读取图层要素。
     *
     * @param layerId 矢量图层编号
     * @param afterId 上一批最后一个要素的编号
     * @param limit 最多返回的记录数
     * @param west 查询范围西边界经度
     * @param south 查询范围南边界纬度
     * @param east 查询范围东边界经度
     * @param north 查询范围北边界纬度
     * @return 符合查询条件的记录列表
     */
    List<GisVectorFeature> features(
            @Param("layerId") Long layerId,
            @Param("afterId") long afterId,
            @Param("limit") int limit,
            @Param("west") Double west,
            @Param("south") Double south,
            @Param("east") Double east,
            @Param("north") Double north);

    /**
     * 查询指定图层下的有效要素。
     *
     * @param layerId 矢量图层编号
     * @param id 要素编号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisVectorFeature feature(@Param("layerId") Long layerId, @Param("id") Long id);

    /**
     * 按预期版本更新要素内容。
     *
     * @param feature 待更新的要素记录
     * @param expected 用于并发控制的预期版本
     * @return 受影响的记录数
     */
    int updateFeature(@Param("f") GisVectorFeature feature, @Param("expected") long expected);

    /**
     * 将指定要素移动至目标图层并更新分类规则标识。
     *
     * @param id 要素编号
     * @param oldLayerId 要素当前所属图层的编号
     * @param targetLayerId 要素目标图层的编号
     * @param ruleKey 匹配的分类规则标识
     * @return 受影响的记录数
     */
    int reclassifyFeature(
            @Param("id") Long id,
            @Param("oldLayerId") Long oldLayerId,
            @Param("targetLayerId") Long targetLayerId,
            @Param("ruleKey") String ruleKey);

    /**
     * 按预期版本删除指定图层中的要素。
     *
     * @param layerId 矢量图层编号
     * @param id 要素编号
     * @param expected 用于并发控制的预期版本
     * @return 受影响的记录数
     */
    int deleteFeature(
            @Param("layerId") Long layerId, @Param("id") Long id, @Param("expected") long expected);

    /**
     * 计算数据集所有有效矢量图层的覆盖范围。
     *
     * @param dataSetId 数据集编号
     * @return 覆盖范围的 GeoJSON 文本，无有效图层时返回 null
     */
    String dataSetExtent(@Param("dataSetId") Long dataSetId);
}
