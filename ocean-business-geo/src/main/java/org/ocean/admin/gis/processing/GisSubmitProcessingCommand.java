package org.ocean.admin.gis.processing;

import org.ocean.admin.gis.dto.GisProcessingParameters;

import java.util.List;

/** 各类受控处理入口汇聚后的应用层命令。 */
public record GisSubmitProcessingCommand(
        GisInputSourceType sourceType,
        GisProcessingType processingType,
        String taskName,
        GisProcessingParameters parameters,
        List<Long> fileMetaIds,
        Long dataSetId) {
}
