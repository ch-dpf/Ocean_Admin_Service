package org.ocean.admin.gis.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.ocean.admin.gis.entity.GisIngestionBatch;
import org.ocean.admin.gis.entity.GisIngestionJob;

import java.util.List;

@Mapper
public interface GisIngestionJobMapper {
    /** 保存批次受理参数和来源。 */
    @Insert("""
            INSERT INTO ocean_gis.gis_ingestion_batch
                (id,data_set_id,category_id,type,title,operator_id,workspace_request)
            VALUES (#{id},#{dataSetId},#{categoryId},#{type},#{title},#{operatorId},#{workspaceRequest})
            ON CONFLICT (id) DO NOTHING
            """)
    int insertBatch(GisIngestionBatch batch);

    /** 读取受理记录。 */
    @Select("SELECT * FROM ocean_gis.gis_ingestion_batch WHERE id=#{id}")
    GisIngestionBatch batch(@Param("id") String id);

    /** 锁定批次，保证并发封存不会重复写入任务。 */
    @Select("SELECT * FROM ocean_gis.gis_ingestion_batch WHERE id=#{id} FOR UPDATE")
    GisIngestionBatch lockBatch(@Param("id") String id);

    /** 查询等待执行或恢复的工作区盘点。 */
    @Select("""
            SELECT * FROM ocean_gis.gis_ingestion_batch
            WHERE workspace_request IS NOT NULL AND sealed_at IS NULL
              AND (scan_lease_until IS NULL OR scan_lease_until <= CURRENT_TIMESTAMP)
            ORDER BY create_time LIMIT 100
            """)
    List<GisIngestionBatch> unsealedWorkspaces();

    /** 限制实例重启后仍可恢复的未封存盘点数量。 */
    @Select("""
            SELECT count(*) FROM ocean_gis.gis_ingestion_batch
            WHERE workspace_request IS NOT NULL AND sealed_at IS NULL
            """)
    int pendingWorkspaceCount();

    /** 允许实例重启后重新领取未封存盘点。 */
    @Update("""
            UPDATE ocean_gis.gis_ingestion_batch
            SET scan_token=#{token},scan_lease_until=CURRENT_TIMESTAMP + INTERVAL '15 minutes'
            WHERE id=#{id} AND sealed_at IS NULL
              AND (scan_lease_until IS NULL OR scan_lease_until <= CURRENT_TIMESTAMP OR scan_token=#{token})
            """)
    int claimScan(@Param("id") String id, @Param("token") String token);

    /** 保存已确定的文件组输入。 */
    @Insert("""
            INSERT INTO ocean_gis.gis_ingestion_job
                (id,batch_id,category_id,group_key,group_name,member_manifest,
                 registered_files,file_group_id,input_revision,status,stage,error_message)
            VALUES (#{id},#{batchId},#{categoryId},#{groupKey},#{groupName},#{memberManifest},
                    #{registeredFiles},#{fileGroupId},#{inputRevision},#{status},#{stage},#{errorMessage})
            ON CONFLICT (batch_id,group_key) DO NOTHING
            """)
    int insertJob(GisIngestionJob job);

    /** 封存时记录无法形成文件组的输入问题。 */
    @Update("""
            UPDATE ocean_gis.gis_ingestion_batch
            SET sealed_at=CURRENT_TIMESTAMP,input_error=#{error},skipped_count=#{skipped}
            WHERE id=#{id} AND sealed_at IS NULL
            """)
    int seal(@Param("id") String id, @Param("error") String error, @Param("skipped") long skipped);

    /** 读取批次及文件组结果，供进度投影重建。 */
    @Select("SELECT * FROM ocean_gis.gis_ingestion_job WHERE batch_id=#{id} ORDER BY id")
    List<GisIngestionJob> jobs(@Param("id") String id);

    /** 查找可派发候选，同一类型按任务编号排队。 */
    @Select("""
            SELECT * FROM ocean_gis.gis_ingestion_job
            WHERE ((status='QUEUED' AND available_at <= CURRENT_TIMESTAMP)
                OR (status='RUNNING' AND lease_expires_at <= CURRENT_TIMESTAMP))
              AND (category_id=2)=#{vector}
            ORDER BY id LIMIT 16
            """)
    List<GisIngestionJob> candidates(@Param("vector") boolean vector);

    /** 领取或恢复任务，递增版本以拒绝过期执行者提交。 */
    @Select(value = """
            UPDATE ocean_gis.gis_ingestion_job
            SET status='RUNNING',claim_version=claim_version+1,
                lease_expires_at=CURRENT_TIMESTAMP + INTERVAL '90 seconds'
            WHERE id=#{id}
              AND ((status='QUEUED' AND available_at <= CURRENT_TIMESTAMP)
                OR (status='RUNNING' AND lease_expires_at <= CURRENT_TIMESTAMP))
            RETURNING *
            """, affectData = true)
    GisIngestionJob claim(@Param("id") Long id);

    /** 续租在本实例有效运行的任务。 */
    @Update("""
            UPDATE ocean_gis.gis_ingestion_job
            SET lease_expires_at=CURRENT_TIMESTAMP + INTERVAL '90 seconds'
            WHERE id=#{id} AND claim_version=#{version} AND status='RUNNING'
              AND lease_expires_at > CURRENT_TIMESTAMP
            """)
    int renew(@Param("id") Long id, @Param("version") long version);

    /** 在提交资产之前锁定有效任务，避免过期执行覆盖新结果。 */
    @Select("""
            SELECT id FROM ocean_gis.gis_ingestion_job
            WHERE id=#{id} AND claim_version=#{version} AND status='RUNNING'
              AND lease_expires_at > CURRENT_TIMESTAMP FOR UPDATE
            """)
    Long lockClaim(@Param("id") Long id, @Param("version") long version);

    /** 保存阶段和可供下一次执行复用的登记检查点。 */
    @Update("""
            UPDATE ocean_gis.gis_ingestion_job
            SET stage=#{stage},registered_files=#{registeredFiles},
                file_group_id=#{fileGroupId},input_revision=#{inputRevision}
            WHERE id=#{id} AND claim_version=#{claimVersion} AND status='RUNNING'
              AND lease_expires_at > CURRENT_TIMESTAMP
            """)
    int checkpoint(GisIngestionJob job);

    /** 只允许当前执行者提交终态。 */
    @Update("""
            UPDATE ocean_gis.gis_ingestion_job
            SET status=#{status},error_message=#{errorMessage},lease_expires_at=NULL
            WHERE id=#{id} AND claim_version=#{claimVersion} AND status='RUNNING'
              AND lease_expires_at > CURRENT_TIMESTAMP
            """)
    int finish(GisIngestionJob job);

    /** 释放仍在等待资源的任务，稍后重新领取。 */
    @Update("""
            UPDATE ocean_gis.gis_ingestion_job
            SET status='QUEUED',lease_expires_at=NULL,available_at=CURRENT_TIMESTAMP + INTERVAL '5 seconds'
            WHERE id=#{id} AND claim_version=#{claimVersion} AND status='RUNNING'
              AND lease_expires_at > CURRENT_TIMESTAMP
            """)
    int postpone(GisIngestionJob job);

    /** 查找现有文件组是否已有重新处理任务。 */
    @Select("""
            SELECT count(*) FROM ocean_gis.gis_ingestion_job
            WHERE file_group_id=#{groupId} AND input_revision=#{revision}
              AND status IN ('QUEUED','RUNNING')
            """)
    int countActiveGroup(@Param("groupId") Long groupId, @Param("revision") long revision);
}
