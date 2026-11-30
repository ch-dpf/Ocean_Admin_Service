package org.ocean.admin.gis.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.ocean.admin.gis.dto.TaskStatus;
import org.ocean.admin.gis.entity.GisTileSetArchive;
import org.ocean.admin.gis.processing.GisProcessingType;
import org.ocean.admin.gis.vo.GisTileSetArchiveVO;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface GisTileSetArchiveMapper extends BaseMapper<GisTileSetArchive> {

    /**
     * 查询指定处理任务的归档记录。
     *
     * @param taskId 处理任务编号
     * @return 符合查询条件的记录列表
     */
    @Select("SELECT * FROM ocean_gis.gis_tile_set_archive WHERE processing_task_id = #{taskId}")
    List<GisTileSetArchive> selectAllByTaskId(@Param("taskId") Long taskId);

    /**
     * 物理删除指定任务的归档记录。
     *
     * @param taskId 处理任务编号
     * @return 受影响的记录数
     */
    @Delete("DELETE FROM ocean_gis.gis_tile_set_archive WHERE processing_task_id = #{taskId}")
    int deleteByTaskPermanently(@Param("taskId") Long taskId);

    /**
     * 为指定进度编号分配下一轮归档进度版本。
     *
     * @param progressId 接入或处理进度编号
     * @return 新分配的进度版本
     */
    @org.apache.ibatis.annotations.Select(value = "UPDATE ocean_gis.gis_tile_set_archive "
            + "SET progress_epoch = progress_epoch + 1 "
            + "WHERE archive_no = #{progressId} AND deleted = 0 RETURNING progress_epoch", affectData = true)
    @org.apache.ibatis.annotations.Options(useCache = false,
            flushCache = org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    Long nextProgressEpoch(@Param("progressId") String progressId);

    /**
     * 按任务、状态和时间条件分页查询瓦片集归档。
     *
     * @param page 分页参数
     * @param archiveNo 归档编号
     * @param taskNo 任务编号过滤条件
     * @param taskName 任务名称过滤条件
     * @param processingType 处理类型过滤条件
     * @param archiveStatus 归档状态过滤条件
     * @param createTimeStart 归档创建时间下界
     * @param createTimeEnd 归档创建时间上界
     * @return 包含记录和分页信息的结果
     */
    Page<GisTileSetArchiveVO> selectArchivePage(
            Page<GisTileSetArchiveVO> page,
            @Param("archiveNo") String archiveNo,
            @Param("taskNo") String taskNo,
            @Param("taskName") String taskName,
            @Param("processingType") GisProcessingType processingType,
            @Param("archiveStatus") TaskStatus archiveStatus,
            @Param("createTimeStart") LocalDateTime createTimeStart,
            @Param("createTimeEnd") LocalDateTime createTimeEnd);

    /**
     * 按归档编号读取瓦片集归档详情。
     *
     * @param archiveNo 归档编号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisTileSetArchiveVO selectArchiveByNo(@Param("archiveNo") String archiveNo);
}
