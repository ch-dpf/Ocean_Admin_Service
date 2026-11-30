package org.ocean.admin.gis.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.ocean.admin.gis.entity.GisVectorResource;
import org.ocean.admin.gis.entity.GisVectorSourceLayer;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** 矢量存储资源、来源快照与引用关系持久化。 */
@Mapper
public interface GisVectorResourceMapper {

    /**
     * 更新工作资源的大小和更新时间。
     *
     * @param id 记录编号
     * @param size 更新后的资源字节数
     * @return 受影响的记录数
     */
    @Update(
            "UPDATE ocean_gis.gis_vector_resource SET"
                + " data_version=data_version+1,checksum=NULL,size_bytes=#{size} WHERE id=#{id} AND"
                + " resource_kind='WORKING'")
    int touchWorkingResource(@Param("id") Long id, @Param("size") long size);

    /**
     * 读取指定的可用矢量资源。
     *
     * @param id 记录编号
     * @return 符合条件的记录，未找到时返回 null
     */
    @Select(
            "SELECT *,definition::text AS definition_json FROM ocean_gis.gis_vector_resource WHERE"
                + " id=#{id} AND status='READY'")
    GisVectorResource resource(Long id);

    /**
     * 查询指定来源文件的可用原始矢量资源。
     *
     * @param fileId 来源文件编号
     * @return 符合条件的记录，未找到时返回 null
     */
    @Select(
            "SELECT *,definition::text AS definition_json FROM ocean_gis.gis_vector_resource WHERE"
                + " source_file_id=#{fileId} AND resource_kind='SOURCE' AND status='READY'")
    GisVectorResource sourceResource(Long fileId);

    /**
     * 查询数据集下的可用矢量资源。
     *
     * @param dataSetId 数据集编号
     * @return 符合查询条件的记录列表
     */
    @Select(
            "SELECT *,definition::text AS definition_json FROM ocean_gis.gis_vector_resource WHERE"
                + " data_set_id=#{dataSetId} AND status='READY' ORDER BY id")
    List<GisVectorResource> resources(Long dataSetId);

    /**
     * 查询数据集可供裁剪的矢量资源。
     *
     * @param dataSetId 数据集编号
     * @return 符合查询条件的记录列表
     */
    @Select(
            """
SELECT r.*, r.definition::text AS definition_json
FROM ocean_gis.gis_vector_resource r
JOIN ocean_gis.gis_file_meta f ON f.id = r.source_file_id AND f.data_set_id = r.data_set_id
JOIN ocean_gis.gis_file_group g ON g.entry_file_id = f.id AND g.id = f.file_group_id
WHERE r.data_set_id = #{dataSetId} AND r.resource_kind = 'SOURCE' AND r.status = 'READY'
  AND f.deleted = 0 AND g.deleted = 0 AND g.duplicate_of_group_id IS NULL
ORDER BY r.id
""")
    List<GisVectorResource> clipSources(@Param("dataSetId") Long dataSetId);

    /**
     * 登记矢量资源。
     *
     * @param resource 查询或写入所用的存储资源
     * @return 受影响的记录数
     */
    @Insert(
            """
INSERT INTO ocean_gis.gis_vector_resource(id,data_set_id,source_file_id,resource_kind,storage_type,\
storage_key,status,data_version,size_bytes,checksum,definition)
VALUES(#{id},#{dataSetId},#{sourceFileId},#{resourceKind},#{storageType},#{storageKey},'READY',\
#{dataVersion},#{sizeBytes},#{checksum},CAST(#{definitionJson} AS jsonb))
""")
    int insertResource(GisVectorResource resource);

    /**
     * 将指定矢量资源标记为退役。
     *
     * @param id 记录编号
     * @return 受影响的记录数
     */
    @Update("UPDATE ocean_gis.gis_vector_resource SET status='RETIRED' WHERE id=#{id}")
    int retireResource(Long id);

    /**
     * 将指定来源文件不再被引用的工作资源标记为退役。
     *
     * @param fileId 来源文件编号
     * @return 受影响的记录数
     */
    @Update(
            """
UPDATE ocean_gis.gis_vector_resource r SET status='RETIRED'
WHERE source_file_id=#{fileId} AND resource_kind='WORKING' AND status='READY'
  AND NOT EXISTS(SELECT 1 FROM ocean_gis.gis_vector_layer l WHERE l.resource_id=r.id AND l.deleted=0)
  AND NOT EXISTS(SELECT 1 FROM ocean_gis.gis_publication p WHERE p.vector_resource_id=r.id AND p.deleted=0)
""")
    int retireUnusedWorkingResources(Long fileId);

    /**
     * 将数据集关联的矢量资源标记为退役。
     *
     * @param id 记录编号
     * @return 受影响的记录数
     */
    @Update(
            "UPDATE ocean_gis.gis_vector_resource r SET status='RETIRED' WHERE data_set_id=#{id}"
                + " AND NOT EXISTS(SELECT 1 FROM ocean_gis.gis_publication p WHERE"
                + " p.vector_resource_id=r.id AND p.deleted=0)")
    int retireDataSetResources(Long id);

    /**
     * 统计引用指定矢量资源的记录。
     *
     * @param id 记录编号
     * @return 引用该资源的记录数
     */
    @Select(
            "SELECT (SELECT count(*) FROM ocean_gis.gis_vector_layer WHERE resource_id=#{id} AND"
                + " deleted=0)+(SELECT count(*) FROM ocean_gis.gis_publication WHERE"
                + " vector_resource_id=#{id} AND deleted=0)")
    long resourceReferences(Long id);

    /**
     * 批量查询待清理的退役矢量资源。
     *
     * @return 符合查询条件的记录列表
     */
    @Select(
            "SELECT *,definition::text AS definition_json FROM ocean_gis.gis_vector_resource WHERE"
                + " status='RETIRED' AND storage_key IS NOT NULL LIMIT 100")
    List<GisVectorResource> retiredResources();

    /**
     * 记录指定矢量资源已完成清理。
     *
     * @param id 记录编号
     * @return 受影响的记录数
     */
    @Update(
            "UPDATE ocean_gis.gis_vector_resource SET storage_key=NULL,size_bytes=0 WHERE id=#{id}"
                + " AND status='RETIRED'")
    int markResourceCleaned(Long id);

    /**
     * 查询指定资源中的原始图层。
     *
     * @param resourceId 矢量资源编号
     * @return 符合查询条件的记录列表
     */
    @Select(
            "SELECT *,schema_definition::text AS schema_json FROM ocean_gis.gis_vector_source_layer"
                + " WHERE resource_id=#{resourceId} ORDER BY id")
    List<GisVectorSourceLayer> sourceLayers(Long resourceId);

    /**
     * 按编号获取原始图层定义。
     *
     * @param id 记录编号
     * @return 符合条件的记录，未找到时返回 null
     */
    @Select(
            "SELECT *,schema_definition::text AS schema_json FROM ocean_gis.gis_vector_source_layer"
                + " WHERE id=#{id}")
    GisVectorSourceLayer sourceLayer(Long id);

    /**
     * 登记矢量资源中的原始图层。
     *
     * @param layer 矢量图层记录
     * @return 受影响的记录数
     */
    @Insert(
            """
INSERT INTO ocean_gis.gis_vector_source_layer(id,resource_id,layer_key,layer_name,table_name,\
feature_count,source_crs,schema_definition)
VALUES(#{id},#{resourceId},#{layerKey},#{layerName},#{tableName},#{featureCount},#{sourceCrs},\
CAST(#{schemaJson} AS jsonb))
""")
    int insertSourceLayer(GisVectorSourceLayer layer);

    /**
     * 统计引用指定来源文件的资源记录。
     *
     * @param fileId 来源文件编号
     * @return 来源文件的引用数量
     */
    long countSourceReferences(@Param("fileId") Long fileId);

    /**
     * 统计指定数据集下未删除的矢量图层。
     *
     * @param dataSetId 数据集编号
     * @return 数据集下未删除的矢量图层数
     */
    long countDataSetReferences(@Param("dataSetId") Long dataSetId);
}
