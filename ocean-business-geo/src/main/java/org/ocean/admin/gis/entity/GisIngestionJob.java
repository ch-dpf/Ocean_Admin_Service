package org.ocean.admin.gis.entity;

import lombok.Data;

import java.time.LocalDateTime;

/** 文件组输入、执行租约与已提交阶段。 */
@Data
public class GisIngestionJob {
    private Long id;
    private String batchId;
    private Long categoryId;
    private String groupKey;
    private String groupName;
    private String memberManifest;
    private String registeredFiles;
    private Long fileGroupId;
    private Long inputRevision;
    private String status;
    private String stage;
    private String errorMessage;
    private long claimVersion;
    private LocalDateTime leaseExpiresAt;

    /** 上传成员使用清单序号，工作区成员保留发现时的受控路径及属性。 */
    public record Member(
            Integer fileIndex, String name, long size, String workspaceCode,
            String relativePath, Long modifiedAt, String fileKey) {}
}
