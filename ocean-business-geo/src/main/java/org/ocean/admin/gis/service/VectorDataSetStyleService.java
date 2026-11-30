package org.ocean.admin.gis.service;

import org.ocean.admin.gis.mapper.GisVectorStyleMapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import lombok.RequiredArgsConstructor;
import org.ocean.admin.gis.entity.GisVectorDataSetStyle;
import org.ocean.admin.gis.entity.GisVectorGroup;
import org.ocean.admin.gis.util.VectorTemplateRules;
import org.ocean.admin.gis.vo.GisVectorVO;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 矢量数据集样式服务
 * 数据集级模板快照、分类目录和版本基线
 */
@Service
@RequiredArgsConstructor
public class VectorDataSetStyleService {
    private final GisDictionaryService dictionaries;
    private final GisVectorStyleMapper gisVectorStyleMapper;
    private final ObjectMapper json;
    private final VectorTemplateRules rules;
    private final Map<String, VectorTemplateRules.Compiled> compiled = new ConcurrentHashMap<>();

    @Transactional(propagation = Propagation.MANDATORY)
    public void initialize(Long dataSetId) {
        byte[] bytes;
        try (var input = new ClassPathResource("vector/style.json").getInputStream()) {
            bytes = input.readAllBytes();
        } catch (IOException ex) {
            throw new IllegalStateException("默认矢量模板不可读，数据集未创建", ex);
        }
        var definition = json.readTree(bytes);
        rules.compile(definition);
        var snapshot = new GisVectorDataSetStyle();
        snapshot.setId(IdWorker.getId());
        snapshot.setDataSetId(dataSetId);
        snapshot.setTemplateId(definition.path("templateId").asText());
        snapshot.setTemplateVersion(definition.path("templateVersion").asInt());
        snapshot.setSchemaVersion(3);
        snapshot.setCartographyJson(json.writeValueAsString(definition.path("cartography")));
        ((tools.jackson.databind.node.ObjectNode) definition).remove("cartography");
        snapshot.setDefinitionJson(json.writeValueAsString(definition));
        snapshot.setTemplateChecksum(digest(bytes));
        if (gisVectorStyleMapper.insertDataSetStyle(snapshot) != 1) {
            throw new IllegalStateException("样式快照创建失败");
        }
        createGroups(snapshot, definition);
    }

    private void createGroups(
            GisVectorDataSetStyle snapshot, tools.jackson.databind.JsonNode definition) {
        Map<String, Long> ids = new HashMap<>();
        for (var g : definition.path("groups")) {
            ids.put(g.path("id").asText(), IdWorker.getId());
        }
        List<GisVectorGroup> groups = new ArrayList<>();
        for (var node : definition.path("groups")) {
            var group = new GisVectorGroup();
            group.setId(ids.get(node.path("id").asText()));
            group.setDataSetId(snapshot.getDataSetId());
            group.setDatasetStyleId(snapshot.getId());
            group.setParentId(ids.get(node.path("parentId").asText(null)));
            group.setGroupKey(node.path("id").asText());
            group.setGroupName(node.path("name").asText());
            group.setNodeType(node.path("nodeType").asText());
            group.setGeometryType(node.path("geometryType").asText(null));
            group.setAssignable(node.path("assignable").asBoolean());
            group.setDefaultStyleKey(node.path("defaultStyleId").asText(null));
            group.setEnabled(
                    definition.path("initialization").path("defaultGroupEnabled").asBoolean());
            group.setSortOrder(node.path("sortOrder").asInt());
            groups.add(group);
        }
        if (gisVectorStyleMapper.insertGroups(groups) != groups.size()) {
            throw new IllegalStateException("默认分类目录创建失败");
        }
    }

    public GisVectorDataSetStyle require(Long dataSetId, boolean lock) {
        if (dataSetId == null || dataSetId < 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "数据集ID无效");
        }
        var s =
                lock
                        ? gisVectorStyleMapper.lockDataSetStyle(dataSetId)
                        : gisVectorStyleMapper.dataSetStyle(dataSetId);
        if (s == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "矢量数据集缺少样式快照或不可用；存量初始化须单独执行");
        }
        return s;
    }

    /** 首次接入固定一套完整模板，不把不同业务规则合并到同一数据集。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public GisVectorDataSetStyle preparePlacement(Long dataSetId, String placement) {
        var snapshot = require(dataSetId, true);
        String templateId = templateIdForPlacement(placement);
        if (templateId.equals(snapshot.getTemplateId())) {
            return snapshot;
        }
        ensureTemplateCanChange(snapshot);
        String resource =
                "cn-vector-default".equals(templateId)
                        ? "vector/style.json"
                        : "vector/" + templateId + ".json";
        byte[] bytes;
        try (var input = new ClassPathResource(resource).getInputStream()) {
            bytes = input.readAllBytes();
        } catch (IOException ex) {
            throw new IllegalStateException("所选业务分类规则不可读", ex);
        }
        var definition = (tools.jackson.databind.node.ObjectNode) json.readTree(bytes);
        rules.compile(definition);
        snapshot.setTemplateId(templateId);
        snapshot.setTemplateVersion(definition.path("templateVersion").asInt());
        snapshot.setCartographyJson(json.writeValueAsString(definition.remove("cartography")));
        snapshot.setDefinitionJson(json.writeValueAsString(definition));
        snapshot.setTemplateChecksum(digest(bytes));
        gisVectorStyleMapper.deleteDataSetGroups(dataSetId);
        if (gisVectorStyleMapper.replaceDataSetRules(snapshot) != 1) {
            throw new IllegalStateException("业务分类规则初始化失败");
        }
        createGroups(snapshot, definition);
        return snapshot;
    }

    /** 接收文件前检查模板一致性；登记事务中会持锁再次检查。 */
    public void validatePlacement(Long dataSetId, String placement) {
        var snapshot = require(dataSetId, false);
        if (!templateIdForPlacement(placement).equals(snapshot.getTemplateId())) {
            ensureTemplateCanChange(snapshot);
        }
    }

    private String templateIdForPlacement(String placement) {
        dictionaries.requireItem("vectorPlacement", placement);
        return switch (placement) {
            case "AUTO", "UNKNOWN" -> "cn-vector-default";
            case "X_LIGHT" -> "x-institute-light";
            default -> throw new IllegalArgumentException("不支持的图层业务分类");
        };
    }

    private void ensureTemplateCanChange(GisVectorDataSetStyle snapshot) {
        if (gisVectorStyleMapper.hasPlacementReferences(snapshot.getDataSetId())) {
            String name =
                    json.readTree(snapshot.getDefinitionJson())
                            .path("name")
                            .asText(snapshot.getTemplateId());
            throw new IllegalArgumentException("该数据集已使用“" + name + "”，请沿用当前业务分类；其他规则请接入独立数据集");
        }
    }

    public VectorTemplateRules.Compiled compile(GisVectorDataSetStyle snapshot) {
        if (snapshot.getSchemaVersion() != 3) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该数据集使用旧分类协议，请保留旧数据并重新导入新数据集");
        }
        // 模板以内容校验和共享编译结果，不缓存任何数据集的运行时分组ID、开关或图层状态。
        if (compiled.size() > 128) {
            compiled.clear();
        }
        return compiled.computeIfAbsent(
                snapshot.getTemplateChecksum(),
                k -> {
                    var definition =
                            (tools.jackson.databind.node.ObjectNode)
                                    json.readTree(snapshot.getDefinitionJson());
                    definition.set("cartography", json.readTree(snapshot.getCartographyJson()));
                    return rules.compile(definition);
                });
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public GisVectorVO.DataSetStyle detail(Long dataSetId) {
        var s = require(dataSetId, false);
        return new GisVectorVO.DataSetStyle(
                s.getId().toString(),
                dataSetId.toString(),
                s.getTemplateId(),
                s.getTemplateVersion(),
                s.getStyleVersion(),
                s.getDataRevision(),
                s.getDisplayRevision(),
                json.readTree(s.getDefinitionJson()));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public GisVectorVO.GroupTree groupTree(Long dataSetId) {
        var snapshot = require(dataSetId, false);
        return new GisVectorVO.GroupTree(
                children(gisVectorStyleMapper.groups(dataSetId), null), groupsEtag(snapshot));
    }

    private List<GisVectorVO.Group> children(List<GisVectorGroup> groups, Long parent) {
        return groups.stream()
                .filter(g -> Objects.equals(parent, g.getParentId()))
                .map(
                        g -> {
                            List<GisVectorVO.Group> children = children(groups, g.getId());
                            return new GisVectorVO.Group(
                                    g.getId().toString(),
                                    g.getParentId() == null ? null : g.getParentId().toString(),
                                    g.getGroupKey(),
                                    g.getGroupName(),
                                    g.getNodeType(),
                                    g.getGeometryType(),
                                    g.getAssignable(),
                                    g.getDefaultStyleKey(),
                                    g.getEnabled(),
                                    g.getVersion(),
                                    g.getLayerCount()
                                            + children.stream()
                                                    .mapToLong(GisVectorVO.Group::layerCount)
                                                    .sum(),
                                    g.getFeatureCount()
                                            + children.stream()
                                                    .mapToLong(GisVectorVO.Group::featureCount)
                                                    .sum(),
                                    children);
                        })
                .toList();
    }

    @Transactional(rollbackFor = Exception.class)
    public void setEnabled(Long dataSetId, Long groupId, boolean enabled, String ifMatch) {
        var snapshot = require(dataSetId, true);
        requireMatch(ifMatch, groupsEtag(snapshot));
        if (groupId == null || gisVectorStyleMapper.group(dataSetId, groupId) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "当前数据集中不存在该分组");
        }
        if (gisVectorStyleMapper.setGroupEnabled(groupId, enabled) != 1) {
            throw new IllegalStateException("分组更新失败");
        }
        gisVectorStyleMapper.bumpDataSetRevision(dataSetId, false, true);
    }

    public static String groupsEtag(GisVectorDataSetStyle s) {
        return "\"groups-"
                + s.getDataSetId()
                + "-d"
                + s.getDataRevision()
                + "-p"
                + s.getDisplayRevision()
                + "\"";
    }

    /** 用户显式应用基础预览；统一更新瓦片与显示范围，已保存方案及发布快照保持独立。 */
    @Transactional(propagation = Propagation.MANDATORY, rollbackFor = Exception.class)
    public int applyBasicStyles(Long dataSetId, String ifMatch) {
        var snapshot = require(dataSetId, true);
        requireMatch(ifMatch, groupsEtag(snapshot));
        compile(snapshot);
        var definition =
                (tools.jackson.databind.node.ObjectNode)
                        json.readTree(snapshot.getDefinitionJson());
        var cartography = json.readTree(snapshot.getCartographyJson());
        Set<String> groupKeys = new HashSet<>();
        Set<String> styleKeys = new HashSet<>();
        for (var node : definition.path("groups")) {
            if (!"UNKNOWN_CLASSIFICATION".equals(node.path("nodeType").asText())) {
                continue;
            }
            groupKeys.add(node.path("id").asText());
            styleKeys.add(node.path("defaultStyleId").asText());
            ((tools.jackson.databind.node.ObjectNode) node).put("defaultLayerEnabled", true);
        }
        for (var node : definition.path("tilePolicy").path("groups")) {
            if (groupKeys.contains(node.path("groupKey").asText())) {
                ((tools.jackson.databind.node.ObjectNode) node).put("minZoom", 0);
            }
        }
        for (var node : cartography.path("styles")) {
            if (!styleKeys.contains(node.path("id").asText())) {
                continue;
            }
            ((tools.jackson.databind.node.ObjectNode) node).put("enabled", true).put("minZoom", 0);
        }
        definition.set("cartography", cartography);
        rules.compile(definition);
        String checksum = digest(json.writeValueAsBytes(definition));
        definition.remove("cartography");
        int updated = gisVectorStyleMapper.enableUnconfiguredLayers(dataSetId);
        if (updated == 0
                && definition.equals(json.readTree(snapshot.getDefinitionJson()))
                && cartography.equals(json.readTree(snapshot.getCartographyJson()))) {
            return 0;
        }
        snapshot.setDefinitionJson(json.writeValueAsString(definition));
        snapshot.setCartographyJson(json.writeValueAsString(cartography));
        snapshot.setTemplateChecksum(checksum);
        if (gisVectorStyleMapper.replaceDataSetRules(snapshot) != 1) {
            throw new IllegalStateException("基础预览配置保存失败");
        }
        return updated;
    }

    public static void requireMatch(String actual, String expected) {
        if (actual == null || actual.isBlank()) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_REQUIRED, "须携带最新If-Match");
        }
        if (!expected.equals(actual.trim())) {
            throw new ResponseStatusException(HttpStatus.PRECONDITION_FAILED, "配置已变化，请重新读取");
        }
    }

    private String digest(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
