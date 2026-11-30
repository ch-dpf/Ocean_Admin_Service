package org.ocean.admin.gis.ogc;

import org.ocean.admin.gis.mapper.GisVectorFeatureMapper;
import org.ocean.admin.gis.mapper.GisVectorResourceMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import lombok.extern.slf4j.Slf4j;
import org.ocean.admin.gis.entity.GisPublication;
import org.ocean.admin.gis.entity.GisTileSet;
import org.ocean.admin.gis.entity.GisVectorResource;
import org.ocean.admin.gis.mapper.GisPublicationMapper;
import org.ocean.admin.gis.mapper.GisTileSetMapper;
import org.ocean.admin.gis.processing.GisProcessingStorageService;
import org.ocean.admin.gis.processing.GisProcessingType;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 统一发布目录：只读取 gis_publication 中已发布且声明对应协议的记录。
 *
 * <p>静态瓦片元数据仍来自产物描述文件，动态矢量元数据来自冻结 GPKG 和样式绑定 JSON。</p>
 */
@Slf4j
@Service
public class PublicationCatalog {

    private static final String PUBLISHED = "PUBLISHED";
    private static final String READY = "READY";
    private static final double[] WORLD_BOUNDS = {
        -180D, -85.05112877980659D, 180D, 85.05112877980659D
    };

    private final GisPublicationMapper publicationMapper;
    private final GisTileSetMapper tileSetMapper;
    private final GisVectorFeatureMapper gisVectorFeatureMapper;
    private final GisVectorResourceMapper gisVectorResourceMapper;
    private final GisProcessingStorageService storageService;
    private final ObjectMapper objectMapper;

    public PublicationCatalog(
            GisPublicationMapper publicationMapper,
            GisTileSetMapper tileSetMapper,
            GisVectorFeatureMapper gisVectorFeatureMapper,
            GisVectorResourceMapper gisVectorResourceMapper,
            GisProcessingStorageService storageService,
            ObjectMapper objectMapper) {
        this.publicationMapper = publicationMapper;
        this.tileSetMapper = tileSetMapper;
        this.gisVectorFeatureMapper = gisVectorFeatureMapper;
        this.gisVectorResourceMapper = gisVectorResourceMapper;
        this.storageService = storageService;
        this.objectMapper = objectMapper;
    }

    /** 列出指定协议的全部静态瓦片图层；WMS 运行时另有矢量图层来源。 */
    public List<PublicationLayer.RasterLayer> listRaster(OgcProtocol protocol) {
        List<PublicationLayer.RasterLayer> layers = new ArrayList<>();
        for (GisPublication publication : listPublished(protocol)) {
            // 矢量静态 PNG 任务的 WMS 读取任务 GPKG，不读已切好的 PNG 瓦片。
            if (protocol == OgcProtocol.WMS
                    && "VECTOR".equalsIgnoreCase(publication.getProcessingType())) {
                continue;
            }
            PublicationLayer.RasterLayer layer = loadRaster(publication);
            if (layer != null) {
                layers.add(layer);
            }
        }
        return layers;
    }

    /** 按服务编码与协议加载静态瓦片图层。 */
    public PublicationLayer.RasterLayer loadRaster(String serviceCode, OgcProtocol protocol) {
        GisPublication publication = selectPublished(serviceCode, protocol);
        if (publication == null || publication.getTileSetId() == null) {
            return null;
        }
        if (protocol == OgcProtocol.WMS
                && "VECTOR".equalsIgnoreCase(publication.getProcessingType())) {
            return null;
        }
        return loadRaster(publication);
    }

    /** 列出指定协议的全部动态矢量图层。 */
    public List<PublicationLayer.VectorLayer> listVector(OgcProtocol protocol) {
        List<PublicationLayer.VectorLayer> layers = new ArrayList<>();
        for (GisPublication publication : listPublished(protocol)) {
            PublicationLayer.VectorLayer layer = loadVector(publication, null);
            if (layer != null) {
                layers.add(layer);
            }
        }
        return layers;
    }

    /** 按服务编码加载矢量图层，供独立的数据集 WMS 服务读取。 */
    public PublicationLayer.VectorLayer loadVector(String serviceCode, String styleId) {
        GisPublication publication = selectPublished(serviceCode, OgcProtocol.WMS);
        if (publication == null) {
            return null;
        }
        if (publication.getVectorResourceId() != null) {
            return loadVector(publication, styleId);
        }
        if ("VECTOR".equalsIgnoreCase(publication.getProcessingType())
                && publication.getTileSetId() != null) {
            return loadTaskVectorLayer(publication);
        }
        return null;
    }

    /** 动态矢量服务在两种受支持矩阵集下各生成一个瓦片视图。 */
    public List<PublicationLayer.VectorLayerView> listVectorViews(OgcProtocol protocol) {
        List<PublicationLayer.VectorLayerView> views = new ArrayList<>();
        for (PublicationLayer.VectorLayer layer : listVector(protocol)) {
            int minZoom = layer.contract().path("map").path("minZoom").asInt(0);
            int maxZoom = layer.contract().path("map").path("nativeMaxZoom").asInt(18);
            if (minZoom < 0 || maxZoom > TileMatrixSetDefinition.MAX_ZOOM || maxZoom < minZoom) {
                continue;
            }
            for (TileMatrixSetDefinition matrixSet : TileMatrixSetDefinition.values()) {
                views.add(
                        new PublicationLayer.VectorLayerView(
                                layer.serviceCode(),
                                layer.serviceName(),
                                layer.wgs84Bounds(),
                                minZoom,
                                maxZoom,
                                "png",
                                "image/png",
                                matrixSet,
                                layer.styles(),
                                layer.styleId(),
                                layer.releaseVersion()));
            }
        }
        return List.copyOf(views);
    }

    /** 按能力文档中的服务编码或 服务编码@矩阵集 标识定位视图。 */
    public PublicationLayer.VectorLayerView findView(String layerId) {
        if (layerId == null || layerId.isBlank()) {
            return null;
        }
        String[] parts = layerId.trim().split("@", -1);
        if (parts.length > 2 || parts[0].isBlank()) {
            return null;
        }
        TileMatrixSetDefinition matrixSet =
                parts.length == 1
                        ? TileMatrixSetDefinition.WEB_MERCATOR_QUAD
                        : TileMatrixSetDefinition.resolve(parts[1].trim());
        if (matrixSet == null) {
            return null;
        }
        String serviceCode = parts[0].trim();
        for (PublicationLayer.VectorLayerView view : listVectorViews(OgcProtocol.WMS)) {
            if (serviceCode.equals(view.serviceCode()) && matrixSet == view.matrixSet()) {
                return view;
            }
        }
        return null;
    }

    /** 按服务编码与矩阵集标识定位 WMTS/TMS 视图。 */
    public PublicationLayer.VectorLayerView findView(String serviceCode, String matrixSetId) {
        TileMatrixSetDefinition matrixSet = TileMatrixSetDefinition.resolve(matrixSetId);
        if (matrixSet == null) {
            return null;
        }
        return findView(serviceCode + "@" + matrixSet.id());
    }

    /** 读取切片产物描述文件，推导目标坐标系、矩阵集、格式和层级范围。 */
    public PublicationLayer.TileArtifact readTileArtifact(GisTileSet tileSet) {
        if (tileSet == null) {
            throw new IllegalArgumentException("任务没有对应类型的瓦片集");
        }
        Path descriptorPath = chooseDescriptor(tileSet);
        if (descriptorPath == null || !Files.isRegularFile(descriptorPath)) {
            throw new IllegalStateException("切片产物描述文件缺失");
        }
        try {
            JsonNode descriptor = objectMapper.readTree(descriptorPath.toFile());
            String crs =
                    descriptor
                            .path("crs")
                            .asText(
                                    descriptor
                                            .path("targetCrs")
                                            .asText(
                                                    descriptor
                                                            .path("projection")
                                                            .asText(tileSet.getTargetCrs())));
            String declaredMatrixSet =
                    descriptor
                            .path("tileMatrixSet")
                            .asText(descriptor.path("matrixSet").asText(""));
            TileMatrixSetDefinition matrixSet = TileMatrixSetDefinition.resolve(declaredMatrixSet);
            if (matrixSet == null) {
                matrixSet = TileMatrixSetDefinition.resolveByCrs(crs);
            }
            if (matrixSet == null) {
                throw new IllegalStateException("切片产物坐标系没有对应的瓦片矩阵集: " + crs);
            }
            String format =
                    descriptor
                            .path("format")
                            .asText(tileSet.getOutputFormat())
                            .toLowerCase(Locale.ROOT);
            if (tileSet.getTileType() == GisProcessingType.TERRAIN
                    && "HEIGHTMAP_PNG16".equals(tileSet.getOutputFormat())) {
                JsonNode encoding = descriptor.path("heightEncoding");
                if (!"heightmap-png16".equals(format)
                        || matrixSet != TileMatrixSetDefinition.WORLD_CRS84_QUAD
                        || !"tms".equals(descriptor.path("scheme").asText())
                        || descriptor.path("tileSize").asInt() != 256
                        || !"int16-twos-complement".equals(encoding.path("type").asText())
                        || encoding.path("pngBitDepth").asInt() != 16
                        || encoding.path("pngColorType").asInt(-1) != 0
                        || encoding.path("scale").asDouble() != 1
                        || encoding.path("offset").asDouble(Double.NaN) != 0
                        || encoding.path("noData").asInt() != 32769) {
                    throw new IllegalStateException("PNG16 高程元数据不符合桌面引擎契约");
                }
            }
            String extension;
            String mediaType;
            if (format.contains("quantized-mesh") || format.contains("terrain")) {
                extension = "terrain";
                mediaType = "application/vnd.quantized-mesh";
            } else if (format.startsWith("jpeg") || format.startsWith("jpg")) {
                extension = "jpg";
                mediaType = "image/jpeg";
            } else {
                extension = "png";
                mediaType = "image/png";
            }
            int minZoom =
                    descriptor
                            .path("minZoom")
                            .asInt(
                                    descriptor
                                            .path("minzoom")
                                            .asInt(
                                                    tileSet.getMinZoom() == null
                                                            ? 0
                                                            : tileSet.getMinZoom()));
            int maxZoom =
                    descriptor
                            .path("maxZoom")
                            .asInt(
                                    descriptor
                                            .path("maxzoom")
                                            .asInt(
                                                    tileSet.getMaxZoom() == null
                                                            ? 0
                                                            : tileSet.getMaxZoom()));
            // 地形 layer.json 不写层级字段，由 available 的非空层级推导。
            if (descriptor.path("available").isArray()) {
                int first = -1;
                int last = -1;
                for (int zoom = 0; zoom < descriptor.path("available").size(); zoom++) {
                    JsonNode ranges = descriptor.path("available").get(zoom);
                    if (!ranges.isArray() || ranges.isEmpty()) {
                        continue;
                    }
                    if (first < 0) {
                        first = zoom;
                    }
                    last = zoom;
                }
                if (first >= 0) {
                    minZoom = first;
                    maxZoom = last;
                }
            }
            return new PublicationLayer.TileArtifact(
                    matrixSet, crs, extension, mediaType, minZoom, maxZoom, boundsOf(descriptor));
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            throw new IllegalStateException("切片产物描述文件无法解析", ex);
        }
    }

    /** 按服务编码和协议定位静态瓦片文件。 */
    public Path resolveTileFile(String serviceCode, OgcProtocol protocol, String relativePath) {
        GisTileSet tileSet = publishedTileSet(serviceCode, protocol);
        if (tileSet == null) {
            throw new IllegalArgumentException("OGC 服务不存在或已停用: " + serviceCode);
        }
        Path root = storageService.resolveTiles(tileSet.getOutputKey());
        Path file = root.resolve(relativePath).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            throw new IllegalArgumentException("瓦片不存在: " + relativePath);
        }
        return file;
    }

    /** 供 WMS 源解析与静态资源定位使用。 */
    public GisTileSet publishedTileSet(String serviceCode, OgcProtocol protocol) {
        GisPublication publication = selectPublished(serviceCode, protocol);
        if (publication == null || publication.getTileSetId() == null) {
            return null;
        }
        return tileSetMapper.selectById(publication.getTileSetId());
    }

    private List<GisPublication> listPublished(OgcProtocol protocol) {
        LambdaQueryWrapper<GisPublication> query =
                new LambdaQueryWrapper<GisPublication>()
                        .eq(GisPublication::getStatus, PUBLISHED)
                        .orderByDesc(GisPublication::getPublishTime);
        if (protocol != null) {
            query.eq(GisPublication::getServiceProtocol, protocol.name());
        }
        return publicationMapper.selectList(query);
    }

    private GisPublication selectPublished(String serviceCode, OgcProtocol protocol) {
        if (serviceCode == null || serviceCode.isBlank()) {
            return null;
        }
        GisPublication publication =
                publicationMapper.selectOne(
                        new LambdaQueryWrapper<GisPublication>()
                                .eq(GisPublication::getServiceCode, serviceCode.trim())
                                .eq(GisPublication::getStatus, PUBLISHED));
        if (publication == null) {
            return null;
        }
        return protocol == null || hasProtocol(publication, protocol) ? publication : null;
    }

    private boolean hasProtocol(GisPublication publication, OgcProtocol protocol) {
        return OgcProtocol.fromStored(publication.getServiceProtocol()) == protocol;
    }

    private PublicationLayer.RasterLayer loadRaster(GisPublication publication) {
        GisTileSet tileSet = tileSetMapper.selectById(publication.getTileSetId());
        if (tileSet == null || !READY.equals(tileSet.getTileSetStatus())) {
            return null;
        }
        try {
            PublicationLayer.TileArtifact artifact = readTileArtifact(tileSet);
            double[] bounds = parseBounds(publication.getBoundsWgs84Json(), artifact.wgs84Bounds());
            String gpkg = null;
            JsonNode taskDefinition = null;
            JsonNode taskScheme = null;
            if ("VECTOR".equalsIgnoreCase(publication.getProcessingType())) {
                Path temp = storageService.resolveSources(tileSet.getOutputKey());
                Path sourceGpkg = temp.resolve("source.gpkg");
                Path sourceJson = temp.resolve("source.json");
                if (Files.isRegularFile(sourceGpkg) && Files.isRegularFile(sourceJson)) {
                    gpkg = sourceGpkg.toString();
                    taskDefinition = objectMapper.readTree(sourceJson.toFile());
                    Path descriptorPath = chooseDescriptor(tileSet);
                    JsonNode descriptor = objectMapper.readTree(descriptorPath.toFile());
                    JsonNode scheme = descriptor.path("scheme");
                    if (scheme.isObject()) {
                        taskScheme = scheme;
                    } else {
                        Path style =
                                storageService
                                        .resolveTiles(tileSet.getOutputKey())
                                        .resolve("style.json");
                        if (Files.isRegularFile(style)) {
                            taskScheme = objectMapper.readTree(style.toFile());
                        }
                    }
                }
            }
            return new PublicationLayer.RasterLayer(
                    publication.getServiceCode(),
                    publication.getServiceName(),
                    artifact.matrixSet(),
                    tileSet.getTileProfile(),
                    artifact.extension(),
                    artifact.mediaType(),
                    publication.getMinZoom() == null
                            ? artifact.minZoom()
                            : publication.getMinZoom(),
                    publication.getMaxZoom() == null
                            ? artifact.maxZoom()
                            : publication.getMaxZoom(),
                    bounds,
                    tileSet,
                    gpkg,
                    taskDefinition,
                    taskScheme);
        } catch (RuntimeException ex) {
            log.debug("[OGC] 跳过不可用静态图层 {}: {}", publication.getServiceCode(), ex.getMessage());
            return null;
        }
    }

    private Path chooseDescriptor(GisTileSet tileSet) {
        Path root = storageService.resolveTiles(tileSet.getOutputKey());
        if (tileSet.getTileType() == GisProcessingType.VECTOR) {
            return root.resolve("manifest.json");
        }
        Path tileJson = root.resolve("tilejson.json");
        if (Files.isRegularFile(tileJson)) {
            return tileJson;
        }
        Path manifest = root.resolve("manifest.json");
        if (Files.isRegularFile(manifest)) {
            return manifest;
        }
        return root.resolve("layer.json");
    }

    private double[] boundsOf(JsonNode descriptor) {
        JsonNode boundsNode = descriptor.path("bounds");
        if (!boundsNode.isArray() || boundsNode.size() != 4) {
            return WORLD_BOUNDS.clone();
        }
        return new double[] {
            boundsNode.get(0).asDouble(),
            boundsNode.get(1).asDouble(),
            boundsNode.get(2).asDouble(),
            boundsNode.get(3).asDouble()
        };
    }

    private double[] parseBounds(String value, double[] fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            JsonNode node = objectMapper.readTree(value);
            if (!node.isArray() || node.size() != 4) {
                return fallback;
            }
            return new double[] {
                node.get(0).asDouble(),
                node.get(1).asDouble(),
                node.get(2).asDouble(),
                node.get(3).asDouble()
            };
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private PublicationLayer.VectorLayer loadVector(GisPublication publication, String styleId) {
        if (publication.getVectorResourceId() == null
                && "VECTOR".equalsIgnoreCase(publication.getProcessingType())
                && publication.getTileSetId() != null) {
            return loadTaskVectorLayer(publication);
        }
        try {
            GisVectorResource resource =
                    gisVectorResourceMapper.resource(publication.getVectorResourceId());
            if (resource == null
                    || !READY.equals(resource.getStatus())
                    || !"GPKG".equals(resource.getStorageType())) {
                return null;
            }
            JsonNode binding = objectMapper.readTree(publication.getVectorDefinition());
            JsonNode contract = objectMapper.readTree(resource.getDefinitionJson());
            if (!contract.path("layers").isArray() || contract.path("layers").isEmpty()) {
                return null;
            }
            String chosenId =
                    styleId == null || styleId.isBlank()
                            ? binding.path("defaultStyleId").asText()
                            : styleId.trim();
            JsonNode scheme = null;
            for (JsonNode candidate : binding.path("styles")) {
                if (chosenId.equals(candidate.path("id").asText())) {
                    scheme = candidate;
                    break;
                }
            }
            if (scheme == null) {
                return null;
            }
            JsonNode cartography = scheme.path("definition").path("cartography");
            if (!cartography.path("groups").isObject()
                    || !cartography.path("layers").isObject()
                    || !cartography.path("defaults").path("styles").isArray()) {
                return null;
            }
            List<PublicationLayer.StyleOption> styles = new ArrayList<>();
            for (JsonNode candidate : binding.path("styles")) {
                styles.add(
                        new PublicationLayer.StyleOption(
                                candidate.path("id").asText(), candidate.path("name").asText("")));
            }
            return new PublicationLayer.VectorLayer(
                    publication.getServiceCode(),
                    publication.getServiceName(),
                    binding.path("releaseVersion").asText(),
                    resource,
                    parseBounds(
                            publication.getBoundsWgs84Json(),
                            vectorBounds(publication.getDataSetId())),
                    binding,
                    contract,
                    scheme,
                    cartography,
                    List.copyOf(styles),
                    chosenId);
        } catch (RuntimeException ex) {
            log.debug(
                    "[OGC][VECTOR] 跳过不可用图层 {}: {}", publication.getServiceCode(), ex.getMessage());
            return null;
        }
    }

    /** 矢量静态 PNG 任务的 WMS 图层：读取整个任务的 source.gpkg、source.json 和发布样式。 */
    private PublicationLayer.VectorLayer loadTaskVectorLayer(GisPublication publication) {
        GisTileSet tileSet = tileSetMapper.selectById(publication.getTileSetId());
        if (tileSet == null || !READY.equals(tileSet.getTileSetStatus())) {
            return null;
        }
        Path root = storageService.resolveSources(tileSet.getOutputKey());
        Path sourceGpkg = root.resolve("source.gpkg");
        Path sourceJson = root.resolve("source.json");
        if (!Files.isRegularFile(sourceGpkg) || !Files.isRegularFile(sourceJson)) {
            return null;
        }
        try {
            JsonNode contract = objectMapper.readTree(sourceJson.toFile());
            if (!contract.path("layers").isArray() || contract.path("layers").isEmpty()) {
                return null;
            }
            Path style = storageService.resolveTiles(tileSet.getOutputKey()).resolve("style.json");
            if (!Files.isRegularFile(style)) {
                return null;
            }
            JsonNode scheme = objectMapper.readTree(style.toFile());
            JsonNode cartography = scheme.path("definition").path("cartography");
            if (!cartography.path("groups").isObject()
                    || !cartography.path("layers").isObject()
                    || !cartography.path("defaults").path("styles").isArray()) {
                return null;
            }
            GisVectorResource resource = new GisVectorResource();
            resource.setId(publication.getSourceTaskId());
            resource.setStorageKey(sourceGpkg.toString());
            resource.setStorageType("GPKG");
            resource.setStatus(READY);
            resource.setDefinitionJson(contract.toString());
            PublicationLayer.StyleOption option =
                    new PublicationLayer.StyleOption(
                            scheme.path("id").asText(publication.getStyleId()),
                            scheme.path("name").asText("默认配图方案"));
            List<PublicationLayer.StyleOption> styles = List.of(option);
            JsonNode binding =
                    objectMapper
                            .createObjectNode()
                            .put("defaultStyleId", option.id())
                            .put("releaseVersion", "task-" + publication.getSourceTaskId());
            return new PublicationLayer.VectorLayer(
                    publication.getServiceCode(),
                    publication.getServiceName(),
                    binding.path("releaseVersion").asText(),
                    resource,
                    parseBounds(publication.getBoundsWgs84Json(), WORLD_BOUNDS.clone()),
                    binding,
                    contract,
                    scheme,
                    cartography,
                    styles,
                    option.id());
        } catch (RuntimeException ex) {
            log.debug(
                    "[OGC][WMS] 任务 GPKG 不可用 {}: {}", publication.getServiceCode(), ex.getMessage());
            return null;
        }
    }

    private double[] vectorBounds(Long dataSetId) {
        if (dataSetId == null) {
            return WORLD_BOUNDS.clone();
        }
        try {
            String extent = gisVectorFeatureMapper.dataSetExtent(dataSetId);
            JsonNode ring =
                    extent == null || extent.isBlank()
                            ? null
                            : objectMapper.readTree(extent).path("coordinates").get(0);
            if (ring == null || !ring.isArray() || ring.isEmpty()) {
                return WORLD_BOUNDS.clone();
            }
            double minX = Double.POSITIVE_INFINITY;
            double minY = Double.POSITIVE_INFINITY;
            double maxX = Double.NEGATIVE_INFINITY;
            double maxY = Double.NEGATIVE_INFINITY;
            for (JsonNode point : ring) {
                minX = Math.min(minX, point.get(0).asDouble());
                minY = Math.min(minY, point.get(1).asDouble());
                maxX = Math.max(maxX, point.get(0).asDouble());
                maxY = Math.max(maxY, point.get(1).asDouble());
            }
            if (!Double.isFinite(minX)
                    || !Double.isFinite(minY)
                    || !Double.isFinite(maxX)
                    || !Double.isFinite(maxY)
                    || minX >= maxX
                    || minY >= maxY) {
                return WORLD_BOUNDS.clone();
            }
            return new double[] {minX, minY, maxX, maxY};
        } catch (RuntimeException ex) {
            return WORLD_BOUNDS.clone();
        }
    }
}
