package org.ocean.admin.gis.ogc;

import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

/**
 * TMS 1.0.0 公开服务入口（OSGeo Tile Map Service Specification）。
 *
 * <p>每个服务编码独占一套文档与瓦片地址：</p>
 * <pre>
 * /gis/tms/1.0.0/{服务编码}                                             单服务 TileMapService
 * /gis/tms/1.0.0/{服务编码}/tilemapresource.xml                         PNG16 高程 TileMap
 * /gis/tms/1.0.0/{服务编码}/{z}/{x}/{y}.png                             PNG16 高程瓦片
 * /gis/tms/1.0.0/{服务编码}/{服务编码}@{矩阵集}@{格式}                   单图层 TileMap
 * /gis/tms/1.0.0/{服务编码}/{服务编码}@{矩阵集}@{格式}/tilemapresource.xml 桌面客户端 TileMap
 * /gis/tms/1.0.0/{服务编码}/{服务编码}@{矩阵集}@{格式}/{z}/{x}/{y}.{格式} 瓦片
 * </pre>
 *
 * <p>与其它 OGC 入口一致，不经过 {@code /api} 鉴权拦截。TMS 1.0.0 未定义异常报文，
 * 失败时直接返回 HTTP 状态码与纯文本说明。</p>
 */
@Slf4j
@RestController
@RequestMapping("/gis/tms")
@CrossOrigin(origins = "*", maxAge = 3600)
public class TmsController {

    private static final MediaType XML = MediaType.parseMediaType("application/xml;charset=UTF-8");
    private static final MediaType TEXT = MediaType.parseMediaType("text/plain;charset=UTF-8");
    private static final String VERSION_PATH = "/1.0.0";

    private final TmsService tmsService;

    public TmsController(TmsService tmsService) {
        this.tmsService = tmsService;
    }

    /** 单服务根文档：只列出该发布记录的一个 TileMap。 */
    @GetMapping(VERSION_PATH + "/{serviceCode}")
    public ResponseEntity<?> tileMapService(@PathVariable String serviceCode) {
        try {
            return document(tmsService.tileMapServiceXml(serviceCode));
        } catch (RuntimeException ex) {
            return failure(ex);
        }
    }

    /** 高程服务编码唯一确定瓦片集，文档与瓦片共享同一目录。 */
    @GetMapping(VERSION_PATH + "/{serviceCode}/tilemapresource.xml")
    public ResponseEntity<?> heightmapTileMap(@PathVariable String serviceCode) {
        try {
            return document(tmsService.heightmapTileMapXml(serviceCode));
        } catch (RuntimeException ex) {
            return failure(ex);
        }
    }

    /** PNG16 高程瓦片不再携带重复的矩阵集和格式标识。 */
    @GetMapping(VERSION_PATH + "/{serviceCode}/{zoom}/{column}/{row}.png")
    public ResponseEntity<?> heightmapTile(@PathVariable String serviceCode,
            @PathVariable String zoom, @PathVariable String column, @PathVariable String row) {
        try {
            return tileReply(tmsService.resolveHeightmapTile(serviceCode, zoom, column, row));
        } catch (RuntimeException ex) {
            return failure(ex);
        }
    }

    /** 文件式入口使 osgEarth 按文档所在目录正确定位瓦片。 */
    @GetMapping({VERSION_PATH + "/{serviceCode}/{spec}",
            VERSION_PATH + "/{serviceCode}/{spec}/tilemapresource.xml"})
    public ResponseEntity<?> tileMap(@PathVariable String serviceCode,
            @PathVariable String spec) {
        try {
            return document(tmsService.tileMapXml(serviceCode, spec));
        } catch (RuntimeException ex) {
            return failure(ex);
        }
    }

    /**
     * 取瓦片。
     *
     * @param yWithExtension 形如 {@code 6789.png} 的行号与格式扩展名
     */
    @GetMapping(VERSION_PATH + "/{serviceCode}/{spec}/{zoom}/{column}/{yWithExtension}")
    public ResponseEntity<?> tile(@PathVariable String serviceCode,
            @PathVariable String spec,
            @PathVariable String zoom,
            @PathVariable String column,
            @PathVariable String yWithExtension) {
        try {
            return tileReply(tmsService.resolveTile(
                    serviceCode, spec, zoom, column, stripExtension(yWithExtension)));
        } catch (RuntimeException ex) {
            return failure(ex);
        }
    }

    /** 地址里的行号带格式扩展名；扩展名本身已由 TileMap 标识确定，这里只取行号。 */
    private String stripExtension(String value) {
        if (value == null) {
            return null;
        }
        int separator = value.lastIndexOf('.');
        return separator <= 0 ? value : value.substring(0, separator);
    }

    private ResponseEntity<String> document(String xml) {
        return ResponseEntity.ok().contentType(XML)
                .header("Cache-Control", "no-store").body(xml);
    }

    private ResponseEntity<?> tileReply(TmsService.TileResource tile) {
        Path file = tile.file();
        try {
            long size = Files.size(file);
            long lastModified = Files.getLastModifiedTime(file).toMillis();
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(tile.mediaType()))
                    .contentLength(size)
                    .lastModified(lastModified)
                    .eTag("\"" + size + "-" + lastModified + "\"")
                    .cacheControl(CacheControl.maxAge(Duration.ofHours(24)).cachePublic())
                    .body(new FileSystemResource(file));
        } catch (IOException ex) {
            log.error("[OGC][TMS] 读取瓦片失败: {}", file, ex);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .contentType(TEXT).body("读取瓦片失败");
        }
    }

    private ResponseEntity<String> failure(RuntimeException ex) {
        if (ex instanceof TmsService.TmsException tms) {
            return ResponseEntity.status(tms.status())
                    .contentType(TEXT)
                    .header("Cache-Control", "no-store")
                    .body(tms.getMessage());
        }
        log.error("[OGC][TMS] 请求处理失败", ex);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(TEXT).body("服务内部错误");
    }
}
