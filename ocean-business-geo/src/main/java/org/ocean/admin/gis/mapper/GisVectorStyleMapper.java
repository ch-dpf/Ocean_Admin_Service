package org.ocean.admin.gis.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.ocean.admin.gis.entity.GisVectorStyle;
import org.ocean.admin.gis.entity.GisVectorDataSetStyle;
import org.ocean.admin.gis.entity.GisVectorGroup;
import org.ocean.admin.gis.entity.GisVectorStyleScheme;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.annotations.Delete;

import java.util.List;

/** 矢量分类、显示修订和样式配置持久化。 */
@Mapper
public interface GisVectorStyleMapper {
    /**
     * 批量更新数据集的图层分组规则。
     *
     * @param snapshot 应用到数据集的规则快照
     * @return 受影响的记录数
     */
    @Update(
            """
UPDATE ocean_gis.gis_vector_dataset_style SET definition=CAST(#{definitionJson} AS jsonb),
    cartography=CAST(#{cartographyJson} AS jsonb),template_checksum=#{templateChecksum},
    template_id=#{templateId},template_version=#{templateVersion},
    data_revision=data_revision+1,display_revision=display_revision+1,style_version=style_version+1,
    update_time=CURRENT_TIMESTAMP WHERE id=#{id}
""")
    int replaceDataSetRules(GisVectorDataSetStyle snapshot);

    /** 只启用从未人工配置的未分类图层，不覆盖已有样式和主动隐藏的图层。 */
    @Update(
            """
UPDATE ocean_gis.gis_vector_layer l SET enabled=true,style_mode='INHERIT_TARGET_GROUP',
    presentation_version=presentation_version+1,update_time=CURRENT_TIMESTAMP
FROM ocean_gis.gis_vector_group g
WHERE l.data_set_id=#{dataSetId} AND g.data_set_id=l.data_set_id AND g.id=l.group_id
  AND g.node_type='UNKNOWN_CLASSIFICATION' AND l.deleted=0 AND l.layer_status='READY'
  AND l.style_mode='UNCONFIGURED' AND l.assignment_mode='AUTO' AND l.presentation_version=1
""")
    int enableUnconfiguredLayers(Long dataSetId);

    /**
     * 检查数据集是否存在分组样式或其他展示引用。
     *
     * @param dataSetId 数据集编号
     * @return 存在展示引用时返回 true
     */
    @Select(
            """
SELECT EXISTS(SELECT 1 FROM ocean_gis.gis_file_meta WHERE data_set_id=#{dataSetId} \
AND vector_dataset_style_id IS NOT NULL)
    OR EXISTS(SELECT 1 FROM ocean_gis.gis_vector_layer WHERE data_set_id=#{dataSetId})
    OR EXISTS(SELECT 1 FROM ocean_gis.gis_vector_style s JOIN ocean_gis.gis_vector_group g ON g.id=s.group_id \
WHERE g.data_set_id=#{dataSetId})
""")
    boolean hasPlacementReferences(Long dataSetId);

    /**
     * 删除数据集的分组记录。
     *
     * @param dataSetId 数据集编号
     * @return 受影响的记录数
     */
    @Delete("DELETE FROM ocean_gis.gis_vector_group WHERE data_set_id=#{dataSetId}")
    int deleteDataSetGroups(Long dataSetId);

    /**
     * 查询指定数据集的样式方案。
     *
     * @param id 记录编号
     * @return 符合查询条件的记录列表
     */
    @Select(
            "SELECT *,definition::text AS definition_json FROM ocean_gis.gis_vector_style_scheme"
                + " WHERE data_set_id=#{id} ORDER BY id")
    List<GisVectorStyleScheme> schemes(Long id);

    /**
     * 查询指定数据集可选的样式方案。
     *
     * @param id 记录编号
     * @return 符合查询条件的记录列表
     */
    @Select(
            """
SELECT s.id,s.name,s.version,
  COALESCE((SELECT jsonb_agg(color ORDER BY layer_order,color) FROM (
    SELECT color,MIN(layer_order) AS layer_order FROM (
      SELECT COALESCE(g.config #>> '{override,symbol,fillColor}',style #>> '{symbol,fillColor}') AS color,
             COALESCE((style->>'renderOrder')::numeric,0) AS layer_order
      FROM jsonb_array_elements(s.definition #> '{cartography,defaults,styles}') AS styles(style)
      LEFT JOIN LATERAL (
        SELECT value AS config FROM jsonb_each(s.definition #> '{cartography,groups}')
        WHERE value->>'styleKey'=style->>'id' ORDER BY key LIMIT 1
      ) g ON true
      WHERE style->>'geometryType'='POLYGON'
    ) fills WHERE color ~ '^#[0-9a-fA-F]{6}$'
    GROUP BY color ORDER BY layer_order,color LIMIT 3
  ) palette),'[]'::jsonb)::text AS definition_json
FROM ocean_gis.gis_vector_style_scheme s WHERE s.data_set_id=#{id} ORDER BY s.id
""")
    List<GisVectorStyleScheme> schemeOptions(Long id);

    /**
     * 按编号查询样式方案。
     *
     * @param id 记录编号
     * @return 符合条件的记录，未找到时返回 null
     */
    @Select(
            "SELECT *,definition::text AS definition_json FROM ocean_gis.gis_vector_style_scheme"
                + " WHERE id=#{id}")
    GisVectorStyleScheme scheme(Long id);

    /**
     * 创建样式方案。
     *
     * @param scheme 样式方案记录
     * @return 受影响的记录数
     */
    @Insert(
            "INSERT INTO ocean_gis.gis_vector_style_scheme(id,data_set_id,name,definition)"
                + " VALUES(#{id},#{dataSetId},#{name},CAST(#{definitionJson} AS jsonb))")
    int insertScheme(GisVectorStyleScheme scheme);

    /**
     * 更新样式方案。
     *
     * @param scheme 样式方案记录
     * @return 受影响的记录数
     */
    @Update(
            "UPDATE ocean_gis.gis_vector_style_scheme SET"
                + " name=#{name},definition=CAST(#{definitionJson} AS"
                + " jsonb),version=version+1,update_time=CURRENT_TIMESTAMP WHERE id=#{id} AND"
                + " version=#{version}")
    int updateScheme(GisVectorStyleScheme scheme);

    /**
     * 按预期版本删除样式方案。
     *
     * @param id 记录编号
     * @param version 用于匹配记录的版本号
     * @return 受影响的记录数
     */
    @Delete("DELETE FROM ocean_gis.gis_vector_style_scheme WHERE id=#{id} AND version=#{version}")
    int deleteScheme(@Param("id") Long id, @Param("version") long version);

    /**
     * 读取数据集中所有要素级制图配置。
     *
     * @param id 记录编号
     * @return 要素级制图配置的 JSON 文本
     */
    @Select(
            "SELECT COALESCE(jsonb_object_agg(s.feature_id::text,s.definition),'{}'::jsonb)::text"
                + " FROM ocean_gis.gis_vector_style s JOIN ocean_gis.gis_vector_feature f ON"
                + " f.id=s.feature_id JOIN ocean_gis.gis_vector_layer l ON l.id=f.layer_id WHERE"
                + " l.data_set_id=#{id} AND l.deleted=0 AND f.deleted=0 AND s.scope='FEATURE'")
    String allFeatureCartography(Long id);

    /**
     * 读取数据集的当前样式。
     *
     * @param dataSetId 数据集编号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisVectorDataSetStyle dataSetStyle(@Param("dataSetId") Long dataSetId);

    /**
     * 锁定数据集的当前样式记录。
     *
     * @param dataSetId 数据集编号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisVectorDataSetStyle lockDataSetStyle(@Param("dataSetId") Long dataSetId);

    /**
     * 创建数据集样式。
     *
     * @param style 待写入的样式记录
     * @return 受影响的记录数
     */
    int insertDataSetStyle(@Param("s") GisVectorDataSetStyle style);

    /**
     * 批量创建矢量分组。
     *
     * @param groups 待写入的矢量分组列表
     * @return 受影响的记录数
     */
    int insertGroups(@Param("groups") List<GisVectorGroup> groups);

    /**
     * 查询数据集的矢量分组。
     *
     * @param dataSetId 数据集编号
     * @return 符合查询条件的记录列表
     */
    List<GisVectorGroup> groups(@Param("dataSetId") Long dataSetId);

    /**
     * 读取指定数据集中的矢量分组。
     *
     * @param dataSetId 数据集编号
     * @param id 记录编号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisVectorGroup group(@Param("dataSetId") Long dataSetId, @Param("id") Long id);

    /**
     * 更新分组的启用状态。
     *
     * @param id 记录编号
     * @param enabled 分组的新启用状态
     * @return 受影响的记录数
     */
    int setGroupEnabled(@Param("id") Long id, @Param("enabled") boolean enabled);

    /**
     * 增加数据集的数据版本或展示版本。
     *
     * @param dataSetId 数据集编号
     * @param data 是否增加数据版本
     * @param display 是否增加展示版本
     * @return 受影响的记录数
     */
    int bumpDataSetRevision(
            @Param("dataSetId") Long dataSetId,
            @Param("data") boolean data,
            @Param("display") boolean display);

    /**
     * 列出图层的样式定义。
     *
     * @param layerId 矢量图层编号
     * @return 符合查询条件的记录列表
     */
    List<GisVectorStyle> styles(@Param("layerId") Long layerId);

    /**
     * 查询指定图层的单条样式。
     *
     * @param layerId 矢量图层编号
     * @param id 记录编号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisVectorStyle style(@Param("layerId") Long layerId, @Param("id") Long id);

    /**
     * 读取图层的默认样式。
     *
     * @param layerId 矢量图层编号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisVectorStyle defaultStyle(@Param("layerId") Long layerId);

    /**
     * 新增矢量样式。
     *
     * @param style 待写入的样式记录
     * @return 受影响的记录数
     */
    int insertStyle(@Param("s") GisVectorStyle style);

    /**
     * 按预期版本更新矢量样式。
     *
     * @param style 待写入的样式记录
     * @param expected 用于并发控制的预期版本
     * @return 受影响的记录数
     */
    int updateStyle(@Param("s") GisVectorStyle style, @Param("expected") long expected);

    /**
     * 清除图层的默认样式标记。
     *
     * @param layerId 矢量图层编号
     * @return 受影响的记录数
     */
    int clearDefaultStyle(@Param("layerId") Long layerId);

    /**
     * 按预期版本将指定样式设为默认。
     *
     * @param layerId 矢量图层编号
     * @param id 记录编号
     * @param expected 用于并发控制的预期版本
     * @return 受影响的记录数
     */
    int setDefaultStyle(
            @Param("layerId") Long layerId, @Param("id") Long id, @Param("expected") long expected);

    /**
     * 按预期版本删除图层样式。
     *
     * @param layerId 矢量图层编号
     * @param id 记录编号
     * @param expected 用于并发控制的预期版本
     * @return 受影响的记录数
     */
    int deleteStyle(
            @Param("layerId") Long layerId, @Param("id") Long id, @Param("expected") long expected);

    /**
     * 读取数据集的分组级制图配置。
     *
     * @param dataSetId 数据集编号
     * @return 分组级制图配置的 JSON 文本
     */
    String groupCartography(@Param("dataSetId") Long dataSetId);

    /**
     * 读取数据集的图层级制图配置。
     *
     * @param dataSetId 数据集编号
     * @return 图层级制图配置的 JSON 文本
     */
    String layerCartography(@Param("dataSetId") Long dataSetId);

    /**
     * 批量读取指定要素的制图配置。
     *
     * @param dataSetId 数据集编号
     * @param ids 待查询记录的编号列表
     * @return 要素级制图配置的 JSON 文本
     */
    String featureCartography(@Param("dataSetId") Long dataSetId, @Param("ids") List<Long> ids);

    /**
     * 检查数据集是否有要素级制图配置。
     *
     * @param dataSetId 数据集编号
     * @return 存在要素级制图配置时返回 true
     */
    boolean hasFeatureCartography(@Param("dataSetId") Long dataSetId);

    /**
     * 查询指定要素所属图层的几何类型。
     *
     * @param dataSetId 数据集编号
     * @param featureId 矢量要素编号
     * @return 要素所属图层的几何类型
     */
    String featureKind(@Param("dataSetId") Long dataSetId, @Param("featureId") Long featureId);

    /**
     * 保存指定作用域和目标的制图配置。
     *
     * @param id 记录编号
     * @param scope 制图配置的作用域
     * @param targetId 制图配置的目标编号
     * @param definition 待保存的定义内容
     * @return 受影响的记录数
     */
    int saveCartography(
            @Param("id") Long id,
            @Param("scope") String scope,
            @Param("targetId") Long targetId,
            @Param("definition") String definition);

    /**
     * 删除指定要素的制图配置。
     *
     * @param featureId 矢量要素编号
     * @return 受影响的记录数
     */
    int deleteFeatureCartography(@Param("featureId") Long featureId);
}
