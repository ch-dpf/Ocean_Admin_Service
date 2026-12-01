package org.ocean.admin.gis.entity;

import lombok.Data;

/** 导入时的原始要素集合，包括空集合和不能参与制图的记录。 */
@Data
public class GisVectorSourceLayer {
    private Long id;
    private Long fileGroupId;
    private Long inputRevision;
    private Long resourceId;
    private String layerKey;
    private String layerName;
    private String tableName;
    private Long featureCount;
    private String sourceCrs;
    private String sourceExtent;
    private String geographicExtent;
    private String schemaJson;
    private Long entryFileId;
    private Double west;
    private Double south;
    private Double east;
    private Double north;
}
