package org.ocean.admin.gis.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.ocean.admin.gis.entity.GisProcessingInput;

import java.util.List;

@Mapper
public interface GisProcessingInputMapper extends BaseMapper<GisProcessingInput> {
    /**
     * 读取指定处理任务登记的输入。
     *
     * @param taskId 处理任务编号
     * @return 符合查询条件的记录列表
     */
    @Select("SELECT * FROM ocean_gis.gis_processing_input "
            + "WHERE task_id = #{taskId} ORDER BY sequence_no")
    List<GisProcessingInput> selectByTaskId(@Param("taskId") Long taskId);

    /**
     * 同步处理任务输入记录的处理状态与错误信息。
     *
     * @param taskId 处理任务编号
     * @param status 目标处理状态
     * @param error 任务失败原因
     * @return 受影响的记录数
     */
    @Update("UPDATE ocean_gis.gis_processing_input SET input_status = #{status}, "
            + "error_message = #{error}, update_time = CURRENT_TIMESTAMP "
            + "WHERE task_id = #{taskId}")
    int updateTaskStatus(@Param("taskId") Long taskId, @Param("status") String status,
            @Param("error") String error);

    /**
     * 查询仍在引用指定文件的活动任务。
     *
     * @param fileMetaId 文件元数据编号
     * @return 符合查询条件的记录列表
     */
    @Select("""
            SELECT t.id AS task_id, t.task_no, t.task_name, t.task_status
            FROM ocean_gis.gis_processing_input i
            JOIN ocean_gis.gis_processing_task t ON t.id = i.task_id
            WHERE (i.file_meta_id = #{fileMetaId}
                OR (i.file_meta_id IS NOT NULL AND i.source_file_group_id = (
                    SELECT f.file_group_id FROM ocean_gis.gis_file_meta f
                    WHERE f.id = #{fileMetaId} AND f.deleted = 0
                )))
              AND t.deleted = 0
              AND t.task_status IN ('QUEUED', 'RUNNING')
            ORDER BY t.create_time, t.id
            """)
    List<ActiveTaskReference> selectActiveByFileMetaId(@Param("fileMetaId") Long fileMetaId);

    /**
     * 查找仍在引用指定数据集的首个活动任务。
     *
     * @param dataSetId 数据集编号
     * @return 符合条件的记录，未找到时返回 null
     */
    @Select("""
            SELECT t.id AS task_id, t.task_no, t.task_name, t.task_status
            FROM ocean_gis.gis_processing_task t
            WHERE t.deleted = 0
              AND t.task_status IN ('QUEUED', 'RUNNING')
              AND EXISTS (
                  SELECT 1 FROM ocean_gis.gis_processing_input i
                  WHERE i.task_id = t.id AND i.source_data_set_id = #{dataSetId}
              )
            ORDER BY t.id
            LIMIT 1
            """)
    ActiveTaskReference selectFirstActiveByDataSetId(@Param("dataSetId") Long dataSetId);

    /**
     * 解除已结束任务对指定文件的直接引用。
     *
     * @param fileMetaId 文件元数据编号
     * @return 受影响的记录数
     */
    @Update("""
            UPDATE ocean_gis.gis_processing_input i
            SET file_meta_id = NULL, update_time = CURRENT_TIMESTAMP
            FROM ocean_gis.gis_processing_task t
            WHERE t.id = i.task_id
              AND i.file_meta_id = #{fileMetaId}
              AND t.task_status IN ('COMPLETED', 'PARTIAL_FAILED', 'FAILED')
            """)
    int detachTerminalByFileMetaId(@Param("fileMetaId") Long fileMetaId);

    /**
     * 解除已结束任务对指定数据集的输入引用。
     *
     * @param dataSetId 数据集编号
     * @return 受影响的记录数
     */
    @Update("""
            UPDATE ocean_gis.gis_processing_input i
            SET file_meta_id = NULL, update_time = CURRENT_TIMESTAMP
            FROM ocean_gis.gis_processing_task t
            WHERE t.id = i.task_id
              AND i.source_data_set_id = #{dataSetId}
              AND i.file_meta_id IS NOT NULL
              AND t.task_status IN ('COMPLETED', 'PARTIAL_FAILED', 'FAILED')
            """)
    int detachTerminalByDataSetId(@Param("dataSetId") Long dataSetId);

    /**
     * 解除指定处理任务输入中保存的文件引用。
     *
     * @param taskId 处理任务编号
     * @return 受影响的记录数
     */
    @Update("""
            UPDATE ocean_gis.gis_processing_input
            SET file_meta_id = NULL, update_time = CURRENT_TIMESTAMP
            WHERE task_id = #{taskId}
            """)
    int detachTaskFileReferences(@Param("taskId") Long taskId);

    record ActiveTaskReference(Long taskId, String taskNo, String taskName, String taskStatus) { }
}
