package org.ocean.admin.gis.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.ocean.admin.gis.entity.GisFileMeta;
import org.ocean.admin.gis.entity.GisFileSpatialMetadata;
import org.ocean.admin.gis.vo.GisDataSetVO;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface GisFileSpatialMetadataMapper {
    /**
     * 查询多个数据集的空间覆盖范围。
     *
     * @param ids 待查询记录的编号列表
     * @return 符合查询条件的记录列表
     */
    List<GisDataSetVO.FootprintRow> selectDataSetFootprints(@Param("ids") List<Long> ids);

    /**
     * 选取可领取的空间元数据接入任务。
     *
     * @param limit 最多返回的记录数
     * @return 可领取的文件编号列表
     */
    List<Long> selectCandidates(@Param("limit") int limit);

    /**
     * 释放接入批次中等待放行的入口文件。
     *
     * @param progressId 接入或处理进度编号
     * @return 已放行的文件编号列表
     */
    List<Long> releaseIngestion(@Param("progressId") String progressId);

    /**
     * 延长等待放行文件的租约。
     *
     * @param progressId 接入或处理进度编号
     * @param leaseExpiresAt 租约的新到期时间
     * @return 受影响的记录数
     */
    int renewIngestionWaiting(
            @Param("progressId") String progressId,
            @Param("leaseExpiresAt") LocalDateTime leaseExpiresAt);

    /**
     * 将租约已到期且尚未放行的文件标记为接入失败。
     *
     * @return 已处理过期状态的文件编号列表
     */
    List<Long> expireIngestionWaiting();

    /**
     * 领取指定文件并设置空间元数据接入租约。
     *
     * @param id 记录编号
     * @param leaseExpiresAt 租约的新到期时间
     * @return 符合条件的记录，未找到时返回 null
     */
    GisFileMeta claim(@Param("id") Long id, @Param("leaseExpiresAt") LocalDateTime leaseExpiresAt);

    /**
     * 按文件编号和版本锁定仍有效的接入记录。
     *
     * @param id 记录编号
     * @param version 用于匹配记录的版本号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisFileMeta lockClaim(@Param("id") Long id, @Param("version") Long version);

    /**
     * 为指定版本的接入记录延长租约。
     *
     * @param id 记录编号
     * @param version 用于匹配记录的版本号
     * @param leaseExpiresAt 租约的新到期时间
     * @return 受影响的记录数
     */
    int renewLease(
            @Param("id") Long id,
            @Param("version") Long version,
            @Param("leaseExpiresAt") LocalDateTime leaseExpiresAt);

    /**
     * 删除指定文件的空间元数据。
     *
     * @param id 记录编号
     * @return 受影响的记录数
     */
    int deleteByFileId(@Param("id") Long id);

    /**
     * 清空数据集 GeoTIFF 文件的派生空间元数据，并安排重新提取。
     *
     * @param dataSetId 数据集编号
     * @return 受影响的记录数
     */
    int invalidateDataSetRasters(@Param("dataSetId") Long dataSetId);

    /**
     * 写入文件的空间元数据记录。
     *
     * @param item 待写入的空间元数据
     * @return 受影响的记录数
     */
    int insert(@Param("item") GisFileSpatialMetadata item);

    /**
     * 批量查询指定文件的空间元数据。
     *
     * @param ids 待查询记录的编号列表
     * @param includeGeometry 是否一并读取几何数据
     * @return 符合查询条件的记录列表
     */
    List<GisFileSpatialMetadata> selectByFileIds(
            @Param("ids") List<Long> ids, @Param("includeGeometry") boolean includeGeometry);
}
