package org.ocean.admin.gis.entity;

import lombok.Data;

/** 当前组装修订中单个栅格集合的空间元数据。 */
@Data
public class GisRasterSpatialMetadata {
    private Long id;
    private Long fileMetaId;
    private Long fileGroupId;
    private Long inputRevision;
    private String layerKey;
    private String layerName;
    private String sourceCrsCode;
    private String sourceCrsWkt;
    /** 源 CRS 坐标轴单位，独立于统一米制分辨率。 */
    private String sourceUnit;
    private String sourceExtent;
    private String geographicExtent;
    private String extentKind;
    private Integer rasterWidth;
    private Integer rasterHeight;
    private Integer bandCount;
    /** 源像元在 Web Mercator 赤道处的名义米制间距；无法识别源 CRS 时使用有效域投影采样间距。 */
    private Double resolutionX;
    private Double resolutionY;
    /** 栅格分辨率统一为 m。 */
    private String resolutionUnit;
    private String tileMatrixSetId;
    private Integer tileWidth;
    private Integer tileHeight;
    private Integer recommendedMaxZoom;
    private String calculationDetails;
    private String extraMetadata;
    private Double west;
    private Double south;
    private Double east;
    private Double north;
}
