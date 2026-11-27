package org.ocean.admin.gis.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.vo.GisFileMetaVO;
import org.ocean.admin.gis.vo.GisDataSetVO;
import org.ocean.admin.gis.dto.GisFileQuery;

import java.util.List;

/**
 * @author DeepOcean
 * @since 2026-09-11
 */
@Mapper
public interface GisFileMetaMapper extends BaseMapper<GisFileMeta> {

    List<GisDataSetVO.FileSummary> selectDataSetFileSummaries(@Param("ids") List<Long> ids);

    /** 全量保留待解析及未归组文件，使整体切片可以拒绝不完整输入；重复追溯组不参与。 */
    @org.apache.ibatis.annotations.Select("""
            SELECT f.* FROM ocean_gis.gis_file_meta f
            LEFT JOIN ocean_gis.gis_file_group g ON g.id = f.file_group_id AND g.deleted = 0
            WHERE f.data_set_id = #{dataSetId} AND f.deleted = 0
              AND (g.id IS NULL OR (g.assembly_status <> 'DUPLICATE' AND g.duplicate_of_group_id IS NULL))
            ORDER BY f.id
            """)
    List<GisFileMeta> selectDataSetProcessingFiles(@Param("dataSetId") Long dataSetId);

    Page<GisFileMetaVO> selectFilePage(Page<GisFileMetaVO> page,
            @Param("q") GisFileQuery query);

    /** 使用单条 SQL 批量写入文件元数据。 */
    int insertBatch(@Param("records") List<GisFileMeta> records);

    GisFileMeta selectActiveByIdForUpdate(@Param("id") Long id);

    /** 锁定数据集中的全部文件，包含调整前遗留的逻辑删除记录。 */
    List<GisFileMeta> selectAllByDataSetIdForUpdate(@Param("dataSetId") Long dataSetId);

    int physicallyDeleteActiveById(@Param("id") Long id);

}
