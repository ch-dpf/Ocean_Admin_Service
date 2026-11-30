package org.ocean.admin.gis.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.ocean.admin.gis.entity.GisDataSet;

import java.util.List;

/**
 * @author DeepOcean
 * @since 2026-09-11
 */
@Mapper
public interface GisDataSetMapper extends BaseMapper<GisDataSet> {
    /**
     * 统计各分类下的有效数据集数量。
     *
     * @return 符合查询条件的记录列表
     */
    @Select("""
            SELECT category_id, COUNT(*) AS data_set_count
            FROM ocean_gis.gis_data_set
            WHERE deleted = 0
            GROUP BY category_id
            """)
    List<CategoryCount> selectCategoryCounts();

    /** 分类分组统计的数据库查询投影。 */
    record CategoryCount(Long categoryId, long dataSetCount) { }

    /**
     * 查询并锁定未删除的数据集。
     *
     * @param id 记录编号
     * @return 符合条件的记录，未找到时返回 null
     */
    @Select("SELECT * FROM ocean_gis.gis_data_set WHERE id = #{id} AND deleted = 0 FOR UPDATE")
    GisDataSet selectActiveByIdForUpdate(@Param("id") Long id);

    /**
     * 物理删除指定的数据集记录。
     *
     * @param id 记录编号
     * @return 受影响的记录数
     */
    @Delete("DELETE FROM ocean_gis.gis_data_set WHERE id = #{id} AND deleted = 0")
    int physicallyDeleteById(@Param("id") Long id);

    /**
     * 按增量调整数据集的文件数量与总字节数。
     *
     * @param id 记录编号
     * @param countDelta 文件数量增量
     * @param sizeDelta 文件字节数增量
     * @return 受影响的记录数
     */
    @Update("""
            UPDATE ocean_gis.gis_data_set
            SET file_count = file_count + #{countDelta},
                total_size_bytes = total_size_bytes + #{sizeDelta},
                update_time = CURRENT_TIMESTAMP
            WHERE id = #{id} AND deleted = 0
              AND file_count + #{countDelta} >= 0
              AND total_size_bytes + #{sizeDelta} >= 0
            """)
    int adjustFileStatistics(@Param("id") Long id, @Param("countDelta") int countDelta,
            @Param("sizeDelta") long sizeDelta);
}
