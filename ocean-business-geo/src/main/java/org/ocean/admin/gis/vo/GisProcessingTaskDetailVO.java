package org.ocean.admin.gis.vo;

import org.ocean.admin.gis.dto.TaskStatus;
import org.ocean.admin.gis.processing.GisProcessingType;

import java.time.LocalDateTime;
import java.util.List;

/** 面向任务详情弹窗的业务字段。 */
public record GisProcessingTaskDetailVO(TaskVO task, List<InputVO> inputs, TileSetVO tileSet) {

    public record TaskVO(Long id, String taskName, GisProcessingType processingType, TaskStatus taskStatus,
                         LocalDateTime startTime, LocalDateTime finishTime, String failureHint) { }

    public record InputVO(Long id, String inputStatus, String originalName, String extension,
                          Long sizeBytes, String failureHint) { }

    public record TileSetVO(Long id, String tileSetStatus, String outputFormat) { }
}
