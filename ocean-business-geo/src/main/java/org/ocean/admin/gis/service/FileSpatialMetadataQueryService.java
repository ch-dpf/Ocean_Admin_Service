package org.ocean.admin.gis.service;

import lombok.RequiredArgsConstructor;
import org.ocean.admin.gis.entity.GisRasterSpatialMetadata;
import org.ocean.admin.gis.entity.GisVectorSourceLayer;
import org.ocean.admin.gis.mapper.GisFileSpatialMetadataMapper;
import org.ocean.admin.gis.vo.GisFileMetaVO;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 汇总栅格集合和矢量源图层的文件空间信息。 */
@Service
@RequiredArgsConstructor
public class FileSpatialMetadataQueryService {
    private final GisFileSpatialMetadataMapper spatialMapper;
    private final ObjectMapper objectMapper;

    public void populate(List<GisFileMetaVO> records, boolean includeGeometry) {
        if (records.isEmpty()) {
            return;
        }
        List<Long> ids = records.stream().map(GisFileMetaVO::getId).toList();
        Map<Long, List<GisFileMetaVO.SpatialReference>> references = new HashMap<>();
        for (GisRasterSpatialMetadata item : spatialMapper.selectByFileIds(ids, includeGeometry)) {
            references.computeIfAbsent(item.getFileMetaId(), ignored -> new ArrayList<>())
                    .add(rasterReference(item));
        }
        for (GisVectorSourceLayer item : spatialMapper.selectVectorByFileIds(ids, includeGeometry)) {
            references.computeIfAbsent(item.getEntryFileId(), ignored -> new ArrayList<>())
                    .add(vectorReference(item));
        }
        for (GisFileMetaVO record : records) {
            record.setSpatialReferences(references.getOrDefault(record.getId(), List.of()));
        }
    }

    private GisFileMetaVO.SpatialReference rasterReference(GisRasterSpatialMetadata item) {
        return new GisFileMetaVO.SpatialReference(
                item.getLayerKey(), item.getLayerName(), "RASTER",
                item.getSourceCrsCode(), item.getSourceCrsWkt(), item.getSourceUnit(),
                json(item.getSourceExtent()), item.getGeographicExtent(), item.getExtentKind(),
                item.getWest(), item.getSouth(), item.getEast(), item.getNorth(),
                item.getRasterWidth(), item.getRasterHeight(), item.getBandCount(),
                item.getResolutionX(), item.getResolutionY(), item.getResolutionUnit(),
                item.getTileMatrixSetId(), item.getTileWidth(), item.getTileHeight(), item.getRecommendedMaxZoom(),
                json(item.getCalculationDetails()), json(item.getExtraMetadata()));
    }

    private GisFileMetaVO.SpatialReference vectorReference(GisVectorSourceLayer item) {
        String sourceCrs = item.getSourceCrs();
        boolean authorityCode = sourceCrs != null && (sourceCrs.startsWith("EPSG:") || sourceCrs.startsWith("OGC:"));
        return new GisFileMetaVO.SpatialReference(
                item.getLayerKey(), item.getLayerName(), "VECTOR",
                authorityCode ? sourceCrs : null, authorityCode ? null : sourceCrs, null,
                json(item.getSourceExtent()), item.getGeographicExtent(),
                item.getGeographicExtent() == null ? null : "VECTOR_ENVELOPE",
                item.getWest(), item.getSouth(), item.getEast(), item.getNorth(),
                null, null, null, null, null, null,
                null, null, null, null, null, json(item.getSchemaJson()));
    }

    private JsonNode json(String value) {
        return value == null ? null : objectMapper.readTree(value);
    }
}
