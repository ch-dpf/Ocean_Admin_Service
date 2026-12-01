package org.ocean.admin.gis.entity;

import lombok.Data;

import java.time.LocalDateTime;

/** 两种来源共享的批次受理记录。 */
@Data
public class GisIngestionBatch {
    private String id;
    private Long dataSetId;
    private Long categoryId;
    private String type;
    private String title;
    private Long operatorId;
    private String workspaceRequest;
    private String scanToken;
    private String inputError;
    private long skippedCount;
    private LocalDateTime sealedAt;
}
