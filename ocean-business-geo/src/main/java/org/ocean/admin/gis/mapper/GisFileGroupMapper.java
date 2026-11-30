package org.ocean.admin.gis.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.ocean.admin.gis.entity.GisFileGroup;
import org.ocean.admin.gis.entity.GisFileMeta;

import java.util.List;

/** 文件组及其成员的一致性查询和更新。 */
@Mapper
public interface GisFileGroupMapper extends BaseMapper<GisFileGroup> {
    /**
     * 查询文件组及所属数据集分类以供预览。
     *
     * @param id 记录编号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisFileGroup selectForPreview(@Param("id") Long id);

    /**
     * 按编号锁定未删除的文件组。
     *
     * @param id 记录编号
     * @return 符合条件的记录，未找到时返回 null
     */
    GisFileGroup lock(@Param("id") Long id);

    /**
     * 锁定数据集下所有未删除的文件组。
     *
     * @param dataSetId 数据集编号
     * @return 符合查询条件的记录列表
     */
    List<GisFileGroup> lockByDataSet(@Param("dataSetId") Long dataSetId);

    /**
     * 查询本次接入批次尚未删除的文件。
     *
     * @param progressId 接入或处理进度编号
     * @return 符合查询条件的记录列表
     */
    List<GisFileMeta> ingestionFiles(@Param("progressId") String progressId);

    /**
     * 按成员路径查询文件组的有效成员。
     *
     * @param groupId 矢量分组或文件组编号
     * @return 符合查询条件的记录列表
     */
    List<GisFileMeta> members(@Param("groupId") Long groupId);

    /**
     * 根据数据集和指纹查找已登记的同内容文件组。
     *
     * @param dataSetId 数据集编号
     * @param fingerprint 文件组的内容指纹
     * @return 符合条件的记录，未找到时返回 null
     */
    GisFileGroup canonical(
            @Param("dataSetId") Long dataSetId, @Param("fingerprint") String fingerprint);

    /**
     * 将文件登记为指定文件组的成员。
     *
     * @param id 记录编号
     * @param groupId 矢量分组或文件组编号
     * @param path 文件在组内的相对路径
     * @param outcome 记录的接入结果
     * @return 受影响的记录数
     */
    int attach(
            @Param("id") Long id,
            @Param("groupId") Long groupId,
            @Param("path") String path,
            @Param("outcome") String outcome);

    /**
     * 记录指定文件组在本次接入批次的处理结果。
     *
     * @param groupId 矢量分组或文件组编号
     * @param progressId 接入或处理进度编号
     * @param outcome 记录的接入结果
     * @return 受影响的记录数
     */
    int outcome(
            @Param("groupId") Long groupId,
            @Param("progressId") String progressId,
            @Param("outcome") String outcome);

    /**
     * 挂起文件的空间元数据接入并保存原因。
     *
     * @param id 记录编号
     * @param code 接入状态的原因代码
     * @param message 接入状态的原因说明
     * @return 受影响的记录数
     */
    int park(@Param("id") Long id, @Param("code") String code, @Param("message") String message);

    /**
     * 将入口文件加入空间元数据处理队列。
     *
     * @param id 记录编号
     * @return 受影响的记录数
     */
    int queueEntry(@Param("id") Long id);

    /**
     * 为未记录摘要的有效文件写入 SHA-256。
     *
     * @param id 记录编号
     * @param sha256 文件的 SHA-256 摘要
     * @return 受影响的记录数
     */
    int setSha256(@Param("id") Long id, @Param("sha256") String sha256);

    /**
     * 更新文件组的状态及接入信息。
     *
     * @param group 包含新状态的文件组记录
     * @return 受影响的记录数
     */
    int updateState(@Param("group") GisFileGroup group);

    /**
     * 清空入口文件的空间元数据。
     *
     * @param id 记录编号
     * @return 受影响的记录数
     */
    int clearEntryMetadata(@Param("id") Long id);

    /**
     * 物理删除文件组记录。
     *
     * @param id 记录编号
     * @return 受影响的记录数
     */
    int physicallyDelete(@Param("id") Long id);
}
