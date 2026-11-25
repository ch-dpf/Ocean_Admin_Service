package org.ocean.admin.gis.ogc;

import org.ocean.admin.gis.service.PublicationRecordService;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * TMS 1.0.0 协议语义：单服务 TileMap 标识解析、行列校验与瓦片文件定位。
 *
 * <p>与 WMTS 的关键差异在行号方向：TMS 的 {@code {y}} 自南向北递增，而切片产物按
 * {@code scheme} 记录为 XYZ（自北向南）或 TMS（自南向北）。这里先把 {@code {y}} 翻成
 * 自北向南的行号，再交给 {@link TileMatrixSetDefinition#storageRow} 换算存储行号，
 * 与 WMTS 的 GetTile 走同一条换算路径。</p>
 *
 * <p>TMS 1.0.0 没有定义异常报文，出错时由控制层直接返回 HTTP 状态码。</p>
 */
@Service
public class TmsService {

    /** 服务根地址；与其它 OGC 入口一致，由公开地址配置推导。 */
    private static final String BASE_PATH = "/gis/tms/1.0.0";
    private static final String SPEC_SEPARATOR = "@";

    private final PublicationCatalog catalog;
    private final PublicationRecordService recordService;

    public TmsService(PublicationCatalog catalog,
            PublicationRecordService recordService) {
        this.catalog = catalog;
        this.recordService = recordService;
    }

    /** 生成单个服务的 TileMapService 根文档；只列出该服务的一个 TileMap。 */
    public String tileMapServiceXml(String serviceCode) {
        PublicationLayer.RasterLayer layer = requireLayer(serviceCode, null);
        return TmsXmlWriter.tileMapService(serviceUrl(serviceCode),
                List.of(layer), List.of());
    }

    /** 生成单个 TileMap 文档；图层不存在时抛出 404。 */
    public String tileMapXml(String serviceCode, String spec) {
        return TmsXmlWriter.tileMap(serviceUrl(serviceCode),
                requireLayer(serviceCode, spec));
    }

    /** PNG16 高程只按服务编码定位瓦片集。 */
    public String heightmapTileMapXml(String serviceCode) {
        return TmsXmlWriter.tileMap(serviceUrl(serviceCode), requireHeightmapLayer(serviceCode));
    }

    /** 复用行列校验和存储定位，简化地址不改变瓦片文件组织。 */
    public TileResource resolveHeightmapTile(String serviceCode,
            String zoom, String column, String row) {
        return resolveTile(requireHeightmapLayer(serviceCode), zoom, column, row);
    }

    /** 单服务根地址，用于文档中的 TileMap 与 TileSet 链接。 */
    public String serviceUrl(String serviceCode) {
        return recordService.buildPublicUrl(BASE_PATH + "/" + serviceCode);
    }

    /**
     * 定位一个 TMS 瓦片请求对应的文件。
     *
     * @param spec TileMap 标识，形如 {@code IMG_xxx@WebMercatorQuad@png}
     * @param zoom 层级
     * @param column 列号，自西向东
     * @param row    行号，自南向北（TMS 约定）
     */
    public TileResource resolveTile(String serviceCode, String spec,
            String zoom, String column, String row) {
        return resolveTile(requireLayer(serviceCode, spec), zoom, column, row);
    }

    private TileResource resolveTile(PublicationLayer.RasterLayer layer,
            String zoom, String column, String row) {
        int z = parseInt(zoom, "zoom");
        int x = parseInt(column, "x");
        int y = parseInt(row, "y");

        TileMatrixSetDefinition matrixSet = layer.matrixSet();
        if (z < layer.minZoom() || z > layer.maxZoom()) {
            throw new TmsException(404,
                    "层级 " + z + " 超出图层范围 " + layer.minZoom() + "-" + layer.maxZoom());
        }
        if (x < 0 || x >= matrixSet.matrixWidth(z) || y < 0 || y >= matrixSet.matrixHeight(z)) {
            throw new TmsException(404, "瓦片行列号超出矩阵范围: " + x + "/" + y);
        }

        int topDownRow = matrixSet.matrixHeight(z) - 1 - y;
        int storageRow = matrixSet.storageRow(layer.tileProfile(), z, topDownRow);
        String relativePath = z + "/" + x + "/" + storageRow + "." + layer.extension();
        try {
            Path file = catalog.resolveTileFile(
                    layer.serviceCode(), OgcProtocol.TMS, relativePath);
            return new TileResource(file, layer.mediaType());
        } catch (IllegalArgumentException | IllegalStateException ex) {
            // 行列号在矩阵内但图层范围未覆盖，该瓦片不存在
            throw new TmsException(404, "瓦片不存在: " + relativePath);
        }
    }

    /**
     * 解析 TileMap 标识并加载路径编码对应的图层。
     *
     * @param spec 形如 {@code 服务编码@矩阵集@格式}，为空时只按路径编码加载
     */
    private PublicationLayer.RasterLayer requireLayer(String serviceCode, String spec) {
        if (serviceCode == null || serviceCode.isBlank()) {
            throw new TmsException(400, "缺少服务编码");
        }
        String code = serviceCode.trim();
        if (spec != null && !spec.isBlank()) {
            String[] parts = spec.trim().split(SPEC_SEPARATOR, -1);
            if (parts.length != 3 || parts[0].isBlank() || parts[1].isBlank()
                    || parts[2].isBlank()) {
                throw new TmsException(400, "TileMap 标识应为 服务编码@矩阵集@格式: " + spec);
            }
            if (!code.equalsIgnoreCase(parts[0].trim())) {
                throw new TmsException(404, "TileMap 标识与路径服务编码不一致: " + parts[0]);
            }
        }
        PublicationLayer.RasterLayer layer = catalog.loadRaster(code, OgcProtocol.TMS);
        if (layer == null) {
            throw new TmsException(404, "图层不存在或已停用: " + code);
        }
        if (spec != null && !spec.isBlank()) {
            if (layer.tileSet() != null && "HEIGHTMAP_PNG16".equals(layer.tileSet().getOutputFormat())) {
                throw new TmsException(404, "PNG16 高程请使用服务目录下的 tilemapresource.xml 和 z/x/y.png");
            }
            String[] parts = spec.trim().split(SPEC_SEPARATOR, -1);
            if (!layer.matrixSet().id().equalsIgnoreCase(parts[1].trim())) {
                throw new TmsException(404,
                        "图层 " + layer.serviceCode() + " 使用矩阵集 " + layer.matrixSet().id());
            }
            if (!layer.extension().equalsIgnoreCase(parts[2].trim())) {
                throw new TmsException(404,
                        "图层 " + layer.serviceCode() + " 仅提供 " + layer.extension() + " 格式");
            }
        }
        return layer;
    }

    private PublicationLayer.RasterLayer requireHeightmapLayer(String serviceCode) {
        PublicationLayer.RasterLayer layer = requireLayer(serviceCode, null);
        if (layer.tileSet() == null || !"HEIGHTMAP_PNG16".equals(layer.tileSet().getOutputFormat())
                || !"png".equals(layer.extension())) {
            throw new TmsException(404, "服务未发布 PNG16 高程瓦片: " + serviceCode);
        }
        return layer;
    }

    private int parseInt(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new TmsException(400, "缺少 " + name + " 参数");
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        try {
            return Integer.parseInt(normalized);
        } catch (NumberFormatException ex) {
            throw new TmsException(400, name + " 必须为非负整数: " + value);
        }
    }

    /** 已定位的静态瓦片文件。 */
    public record TileResource(Path file, String mediaType) {
    }

    /**
     * TMS 请求失败。
     *
     * <p>TMS 1.0.0 未定义异常文档格式，因此只携带 HTTP 状态码与说明文本。</p>
     */
    public static class TmsException extends RuntimeException {

        private final int status;

        public TmsException(int status, String message) {
            super(message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
