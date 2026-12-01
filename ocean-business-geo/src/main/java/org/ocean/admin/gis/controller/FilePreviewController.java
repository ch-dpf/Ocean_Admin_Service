package org.ocean.admin.gis.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.Parameters;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;

import lombok.RequiredArgsConstructor;

import org.ocean.admin.gis.service.FilePreviewService;
import org.ocean.admin.kernel.audit.CurrentOperator;
import org.ocean.admin.kernel.common.ResponseResult;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 登录后按文件组读取预览，图像与要素请求绑定来源修订。 */
@Tag(name = "文件组预览", description = "登录后查看原始文件的预览信息、矢量要素和栅格图像")
@RestController
@RequestMapping("/api/gis/previews/groups/{groupId}")
@RequiredArgsConstructor
public class FilePreviewController {
    private final FilePreviewService previews;

    @GetMapping
    @Operation(
            summary = "查询文件组预览信息",
            description = "返回文件名称、格式、预览集合及其标识，以及后续预览请求所需的来源修订标识。")
    public ResponseEntity<?> describe(
            @Parameter(description = "文件组 ID") @PathVariable Long groupId,
            HttpServletRequest request)
            throws IOException {
        return ResponseEntity.ok()
                .header("Cache-Control", "private, no-store")
                .body(ResponseResult.success(previews.describe(groupId, owner(request))));
    }

    @GetMapping("/features")
    @Operation(
            summary = "分页预览原始矢量要素",
            description = "从指定集合的原始快照读取要素。来源修订已变化时，请重新查询预览信息。")
    public ResponseEntity<?> features(
            @Parameter(description = "文件组 ID") @PathVariable Long groupId,
            @Parameter(description = "预览信息返回的来源修订标识") @RequestParam String revision,
            @Parameter(description = "预览信息返回的矢量集合标识") @RequestParam String layerKey,
            @Parameter(description = "分页游标，首次传 0，后续传上一页返回的 nextAfter")
            @RequestParam(defaultValue = "0") long after,
            @Parameter(description = "每页要素数量，范围为 1 至 50") @RequestParam(defaultValue = "50") int limit,
            HttpServletRequest request)
            throws IOException {
        return ResponseEntity.ok()
                .header("Cache-Control", "private, no-store")
                .body(
                        ResponseResult.success(
                                previews.features(
                                        groupId,
                                        owner(request),
                                        revision,
                                        layerKey,
                                        after,
                                        limit)));
    }

    @GetMapping("/image")
    @Operation(summary = "获取栅格预览图像", description = "返回指定栅格集合的预览图像，响应格式为 PNG、JPEG 或 GIF。")
    @Parameters({
        @Parameter(name = "revision", in = ParameterIn.QUERY, required = true,
                schema = @Schema(type = "string"), description = "预览信息返回的来源修订标识"),
        @Parameter(name = "layerKey", in = ParameterIn.QUERY, required = true,
                schema = @Schema(type = "string"), description = "预览信息返回的栅格集合标识"),
        @Parameter(name = "band", in = ParameterIn.QUERY,
                schema = @Schema(type = "integer"), description = "可渲染的波段编号，省略时使用默认显示方式"),
        @Parameter(name = "width", in = ParameterIn.QUERY,
                schema = @Schema(type = "integer", minimum = "1", maximum = "2048", defaultValue = "1600"),
                description = "渲染宽度，单位为像素"),
        @Parameter(name = "height", in = ParameterIn.QUERY,
                schema = @Schema(type = "integer", minimum = "1", maximum = "2048", defaultValue = "1200"),
                description = "渲染高度，单位为像素")
    })
    public ResponseEntity<byte[]> image(
            @Parameter(description = "文件组 ID") @PathVariable Long groupId,
            @Parameter(hidden = true) @RequestParam Map<String, String> parameters,
            HttpServletRequest request)
            throws IOException {
        var image =
                previews.image(
                        groupId,
                        owner(request),
                        required(parameters, "revision"),
                        options(parameters, required(parameters, "layerKey")),
                        null,
                        null,
                        integer(parameters, "width", 1600),
                        integer(parameters, "height", 1200));
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(image.mediaType()))
                .header("Cache-Control", "private, no-store")
                .body(image.bytes());
    }

    @GetMapping("/wms")
    @Operation(
            summary = "通过 WMS 预览栅格地图",
            description = "支持 WMS 1.3.0。GetCapabilities 返回 XML 服务能力文档，GetMap 返回单个栅格集合的 PNG 地图。")
    @Parameters({
        @Parameter(name = "SERVICE", in = ParameterIn.QUERY, required = true,
                schema = @Schema(type = "string"), description = "服务类型，填写 WMS"),
        @Parameter(name = "VERSION", in = ParameterIn.QUERY,
                schema = @Schema(type = "string", defaultValue = "1.3.0"), description = "协议版本，仅支持 1.3.0"),
        @Parameter(name = "REQUEST", in = ParameterIn.QUERY, required = true,
                schema = @Schema(type = "string"), description = "操作名称，填写 GetCapabilities 或 GetMap"),
        @Parameter(name = "REVISION", in = ParameterIn.QUERY,
                schema = @Schema(type = "string"), description = "来源修订标识，从预览信息获取，GetMap 必填"),
        @Parameter(name = "LAYERS", in = ParameterIn.QUERY,
                schema = @Schema(type = "string"), description = "单个可用于地图预览的栅格集合标识，GetMap 必填"),
        @Parameter(name = "CRS", in = ParameterIn.QUERY,
                schema = @Schema(type = "string"), description = "坐标参考系，支持 EPSG:4326、EPSG:3857 和 CRS:84，GetMap 必填"),
        @Parameter(name = "BBOX", in = ParameterIn.QUERY, schema = @Schema(type = "string"),
                description = "地图边界，格式为第一轴最小值、第二轴最小值、第一轴最大值、第二轴最大值，以逗号分隔。"
                        + "EPSG:4326 的第一轴为纬度，第二轴为经度。GetMap 必填。"),
        @Parameter(name = "WIDTH", in = ParameterIn.QUERY,
                schema = @Schema(type = "integer", minimum = "1", maximum = "2048"),
                description = "地图宽度，单位为像素，GetMap 必填"),
        @Parameter(name = "HEIGHT", in = ParameterIn.QUERY,
                schema = @Schema(type = "integer", minimum = "1", maximum = "2048"),
                description = "地图高度，单位为像素，GetMap 必填"),
        @Parameter(name = "FORMAT", in = ParameterIn.QUERY,
                schema = @Schema(type = "string", defaultValue = "image/png"), description = "地图图像格式，仅支持 image/png"),
        @Parameter(name = "STYLES", in = ParameterIn.QUERY,
                schema = @Schema(type = "string"), description = "地图样式，留空以使用默认样式"),
        @Parameter(name = "BAND", in = ParameterIn.QUERY,
                schema = @Schema(type = "integer"), description = "可渲染的波段编号，省略时使用默认显示方式"),
        @Parameter(name = "TRANSPARENT", in = ParameterIn.QUERY,
                schema = @Schema(type = "string", defaultValue = "FALSE"), description = "是否使用透明背景，填写 TRUE 或 FALSE"),
        @Parameter(name = "BGCOLOR", in = ParameterIn.QUERY,
                schema = @Schema(type = "string", defaultValue = "0xFFFFFF"), description = "不透明背景的颜色，格式为 0xRRGGBB")
    })
    public ResponseEntity<?> wms(
            @Parameter(description = "文件组 ID") @PathVariable Long groupId,
            @Parameter(hidden = true) @RequestParam Map<String, String> input,
            HttpServletRequest request)
            throws IOException {
        Map<String, String> parameters = new LinkedHashMap<>();
        input.forEach((key, value) -> parameters.put(key.toUpperCase(Locale.ROOT), value));
        Long owner = owner(request);
        try {
            if (!"WMS".equalsIgnoreCase(required(parameters, "SERVICE"))) {
                throw new IllegalArgumentException("SERVICE须为WMS");
            }
            if (!"1.3.0".equals(parameters.getOrDefault("VERSION", "1.3.0"))) {
                throw new IllegalArgumentException("预览仅支持WMS 1.3.0");
            }
            String operation = required(parameters, "REQUEST").toUpperCase(Locale.ROOT);
            if (operation.equals("GETCAPABILITIES")) {
                return ResponseEntity.ok()
                        .contentType(MediaType.APPLICATION_XML)
                        .header("Cache-Control", "private, no-store")
                        .body(
                                capabilities(
                                        previews.describe(groupId, owner),
                                        request.getRequestURL().toString()));
            }
            if (!Set.of("GETMAP").contains(operation)) {
                throw new IllegalArgumentException("不支持该WMS操作");
            }
            String layer = required(parameters, "LAYERS");
            if (layer.contains(",")) {
                throw new IllegalArgumentException("每个请求只支持一个来源集合");
            }
            String crs = required(parameters, "CRS").toUpperCase(Locale.ROOT);
            if (!Set.of("EPSG:4326", "EPSG:3857", "CRS:84").contains(crs)) {
                throw new IllegalArgumentException("坐标系不受支持");
            }
            double[] bbox = bounds(required(parameters, "BBOX"));
            if (crs.equals("EPSG:4326")) {
                bbox = new double[] {bbox[1], bbox[0], bbox[3], bbox[2]};
            }
            int width = integer(parameters, "WIDTH", 0), height = integer(parameters, "HEIGHT", 0);
            if (width < 1 || height < 1 || width > 2048 || height > 2048) {
                throw new IllegalArgumentException("地图尺寸须为1至2048");
            }
            if (!"image/png".equals(parameters.getOrDefault("FORMAT", "image/png"))) {
                throw new IllegalArgumentException("仅支持image/png");
            }
            String style = parameters.getOrDefault("STYLES", "");
            if (!style.isBlank()) {
                throw new IllegalArgumentException("文件预览仅支持原始默认样式");
            }
            var options = options(Map.of("band", parameters.getOrDefault("BAND", "")), layer);
            var image =
                    previews.image(
                            groupId,
                            owner,
                            required(parameters, "REVISION"),
                            options,
                            bbox,
                            crs,
                            width,
                            height);
            byte[] body = image.bytes();
            if (!"TRUE".equalsIgnoreCase(parameters.getOrDefault("TRANSPARENT", "FALSE"))) {
                String background = parameters.getOrDefault("BGCOLOR", "0xFFFFFF");
                if (!background.matches("0[xX][0-9a-fA-F]{6}")) {
                    throw new IllegalArgumentException("背景色无效");
                }
                var source = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(body));
                var opaque =
                        new java.awt.image.BufferedImage(
                                width, height, java.awt.image.BufferedImage.TYPE_INT_RGB);
                var graphics = opaque.createGraphics();
                try {
                    graphics.setColor(java.awt.Color.decode(background));
                    graphics.fillRect(0, 0, width, height);
                    graphics.drawImage(source, 0, 0, null);
                } finally {
                    graphics.dispose();
                }
                var output = new java.io.ByteArrayOutputStream();
                javax.imageio.ImageIO.write(opaque, "PNG", output);
                body = output.toByteArray();
            }
            return ResponseEntity.ok()
                    .contentType(MediaType.IMAGE_PNG)
                    .header("Cache-Control", "private, no-store")
                    .body(body);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest()
                    .contentType(MediaType.APPLICATION_XML)
                    .header("Cache-Control", "private, no-store")
                    .body(
                            "<?xml version=\"1.0\" encoding=\"UTF-8\"?><ServiceExceptionReport"
                                    + " version=\"1.3.0\""
                                    + " xmlns=\"http://www.opengis.net/ogc\"><ServiceException"
                                    + " code=\"InvalidParameterValue\">"
                                    + xml(ex.getMessage())
                                    + "</ServiceException></ServiceExceptionReport>");
        }
    }

    private String capabilities(JsonNode preview, String url) {
        String online =
                "<OnlineResource xmlns:xlink=\"http://www.w3.org/1999/xlink\" xlink:type=\"simple\""
                        + " xlink:href=\""
                        + xml(url)
                        + "?REVISION="
                        + xml(preview.path("revision").asText())
                        + "&amp;\"/>";
        StringBuilder result =
                new StringBuilder(
                                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><WMS_Capabilities"
                                    + " version=\"1.3.0\""
                                    + " xmlns=\"http://www.opengis.net/wms\">"
                                    + "<Service><Name>WMS</Name><Title>原始数据预览</Title>")
                        .append(online)
                        .append("</Service><Capability><Request>");
        for (String operation : List.of("GetCapabilities", "GetMap")) {
            String format =
                    operation.equals("GetMap")
                            ? "image/png"
                            : operation.equals("GetCapabilities") ? "text/xml" : "application/json";
            result.append("<")
                    .append(operation)
                    .append("><Format>")
                    .append(format)
                    .append("</Format><DCPType><HTTP><Get>")
                    .append(online)
                    .append("</Get></HTTP></DCPType></")
                    .append(operation)
                    .append(">");
        }
        result.append(
                "</Request><Exception><Format>XML</Format></Exception><Layer><Title>原始数据</Title>"
                        + "<CRS>EPSG:3857</CRS><CRS>EPSG:4326</CRS><CRS>CRS:84</CRS>");
        if ("RASTER".equals(preview.path("descriptor").path("kind").asText())) {
            for (JsonNode layer : preview.path("descriptor").path("layers")) {
                if (!layer.path("mapAvailable").asBoolean()) {
                    continue;
                }
                JsonNode b = layer.path("bounds");
                result.append("<Layer queryable=\"0\"><Name>")
                        .append(xml(layer.path("key").asText()))
                        .append("</Name><Title>")
                        .append(xml(preview.path("name").asText()))
                        .append("</Title><EX_GeographicBoundingBox><westBoundLongitude>")
                        .append(b.get(0).asDouble())
                        .append("</westBoundLongitude><eastBoundLongitude>")
                        .append(b.get(2).asDouble())
                        .append("</eastBoundLongitude><southBoundLatitude>")
                        .append(b.get(1).asDouble())
                        .append("</southBoundLatitude><northBoundLatitude>")
                        .append(b.get(3).asDouble())
                        .append("</northBoundLatitude></EX_GeographicBoundingBox>")
                        .append("</Layer>");
            }
        }
        return result.append("</Layer></Capability></WMS_Capabilities>").toString();
    }

    private static FilePreviewService.Request options(
            Map<String, String> parameters, String layer) {
        String band = parameters.get("band");
        try {
            return new FilePreviewService.Request(
                    layer, band == null || band.isBlank() ? null : Integer.valueOf(band));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("内容编号无效");
        }
    }

    private static double[] bounds(String value) {
        try {
            double[] result =
                    Arrays.stream(value.split(",", -1)).mapToDouble(Double::parseDouble).toArray();
            if (result.length != 4
                    || Arrays.stream(result).anyMatch(v -> !Double.isFinite(v))
                    || result[0] >= result[2]
                    || result[1] >= result[3]) {
                throw new IllegalArgumentException("BBOX范围无效");
            }
            return result;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("BBOX格式无效");
        }
    }

    private static int integer(Map<String, String> values, String key, int fallback) {
        try {
            return Integer.parseInt(values.getOrDefault(key, Integer.toString(fallback)));
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(key + "须为整数");
        }
    }

    private static String required(Map<String, String> values, String key) {
        String value = values.get(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少参数" + key);
        }
        return value;
    }

    private static Long owner(HttpServletRequest request) {
        Object operator = request.getAttribute(CurrentOperator.REQUEST_ATTRIBUTE);
        if (operator instanceof CurrentOperator current) {
            return current.userId();
        }
        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "请先登录");
    }

    private static String xml(String value) {
        return value == null
                ? ""
                : value.replace("&", "&amp;")
                        .replace("<", "&lt;")
                        .replace(">", "&gt;")
                        .replace("\"", "&quot;")
                        .replace("'", "&apos;");
    }
}
