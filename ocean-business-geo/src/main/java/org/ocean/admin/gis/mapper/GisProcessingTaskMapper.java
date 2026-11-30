package org.ocean.admin.gis.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.ocean.admin.gis.entity.GisProcessingTask;

@Mapper
public interface GisProcessingTaskMapper extends BaseMapper<GisProcessingTask> {

    /**
     * 锁定指定的有效处理任务。
     *
     * @param taskId 处理任务编号
     * @return 有效任务的编号，找不到时返回 null
     */
    @Select("SELECT id FROM ocean_gis.gis_processing_task WHERE id = #{taskId} AND deleted = 0 FOR UPDATE")
    Long lockActiveTask(@Param("taskId") Long taskId);

    /**
     * 物理删除处理任务记录。
     *
     * @param taskId 处理任务编号
     * @return 受影响的记录数
     */
    @Delete("DELETE FROM ocean_gis.gis_processing_task WHERE id = #{taskId}")
    int deletePermanently(@Param("taskId") Long taskId);

    /**
     * 为指定进度编号分配下一轮进度版本。
     *
     * @param progressId 接入或处理进度编号
     * @return 新分配的进度版本
     */
    @org.apache.ibatis.annotations.Select(value = "UPDATE ocean_gis.gis_processing_task "
            + "SET progress_epoch = progress_epoch + 1 "
            + "WHERE task_no = #{progressId} AND deleted = 0 RETURNING progress_epoch", affectData = true)
    @org.apache.ibatis.annotations.Options(useCache = false,
            flushCache = org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    Long nextProgressEpoch(@Param("progressId") String progressId);


    /**
     * 插入处理任务记录。
     *
     * @param task 待插入的任务记录
     * @return 受影响的记录数
     */
    @Insert("INSERT INTO ocean_gis.gis_processing_task "
            + "(id, task_no, task_name, processing_type, source_type, parameters, "
            + "parameter_schema_version, request_fingerprint, priority, total_count, "
            + "completed_count, failed_count, task_status, error_message, "
            + "start_time, finish_time, create_time, update_time, deleted) VALUES "
            + "(#{task.id}, #{task.taskNo}, #{task.taskName}, #{task.processingType}, "
            + "#{task.sourceType}, CAST(#{task.parametersJson} AS jsonb), "
            + "#{task.parameterSchemaVersion}, #{task.requestFingerprint}, #{task.priority}, "
            + "#{task.totalCount}, #{task.completedCount}, #{task.failedCount}, "
            + "#{task.taskStatus}, #{task.errorMessage}, "
            + "#{task.startTime}, #{task.finishTime}, #{task.createTime}, "
            + "#{task.updateTime}, #{task.deleted})")
    int insertTask(@Param("task") GisProcessingTask task);

    /**
     * 读取指定处理任务。
     *
     * @param taskId 处理任务编号
     * @return 符合条件的记录，未找到时返回 null
     */
    @Select("SELECT id, task_no, task_name, processing_type, source_type, "
            + "parameters::text AS parameters_json, parameter_schema_version, "
            + "request_fingerprint, priority, total_count, completed_count, failed_count, "
            + "task_status, error_message, start_time, finish_time, "
            + "progress_epoch, create_time, update_time, deleted FROM ocean_gis.gis_processing_task "
            + "WHERE id = #{taskId} AND deleted = 0")
    GisProcessingTask selectTaskById(@Param("taskId") Long taskId);
}
