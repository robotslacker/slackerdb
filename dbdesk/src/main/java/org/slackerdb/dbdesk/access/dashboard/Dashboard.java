package org.slackerdb.dbdesk.access.dashboard;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 仪表板定义（D1 新模型）：名称 + 数据端点 + 组件列表。
 *
 * <p><b>组件在 Java 侧是不透明的 JSON</b>：组件的类型、数据源（数据服务）、字段映射、刷新、联动都由
 * 浏览器端运行时（{@code desk-dashboard.ts}）解释。Java 只关心两件事：组件 {@code id} 唯一、
 * {@code layout} 可被布局事件回写。这样加组件类型、加组件选项都不需要改 Java 模型。</p>
 *
 * <p>所有组件只走 <b>API 通道</b>：组件的 {@code source} 指向 dbserver 的数据服务
 * （{@code /api/{version}/{name}}），经 dbDesk 的同源代理 {@code /desk/data/{dashboardId}/…} 转发到
 * {@link #endpoint()}。没有"数据集"、也没有服务端直连 JDBC 取数。</p>
 *
 * <p>{@code endpoint} 为空表示使用 dbDesk 的默认端点（{@code dbdesk.data.endpoint}）。</p>
 *
 * <p>存储格式带 {@code "format": 2}；没有这个标记的是旧版（数据集/图表时代）定义，读取时识别为
 * 旧版并忽略，见 {@link #isCurrentFormat(Map)}。</p>
 */
public record Dashboard(String id, String name, String endpoint,
                        List<Map<String, Object>> widgets, String updatedAt) {

    public static final int FORMAT = 2;

    private static final ObjectMapper JSON = new ObjectMapper();

    public Dashboard {
        if (name == null || name.isBlank()) {
            throw new org.slackerdb.dbdesk.i18n.LocalizedException("error.dashboard.nameRequired");
        }
        id = id == null ? "" : id.strip();
        name = name.strip();
        endpoint = endpoint == null ? "" : endpoint.strip();
        List<Map<String, Object>> copy = new ArrayList<>();
        Set<String> ids = new LinkedHashSet<>();
        for (Map<String, Object> widget : widgets == null ? List.<Map<String, Object>>of() : widgets) {
            Object widgetId = widget.get("id");
            if (widgetId == null || String.valueOf(widgetId).isBlank()) {
                throw new org.slackerdb.dbdesk.i18n.LocalizedException("error.dashboard.widgetIdRequired");
            }
            if (!ids.add(String.valueOf(widgetId))) {
                throw new org.slackerdb.dbdesk.i18n.LocalizedException("error.dashboard.widgetIdDuplicate", widgetId);
            }
            copy.add(java.util.Collections.unmodifiableMap(new LinkedHashMap<>(widget)));
        }
        widgets = List.copyOf(copy);
        updatedAt = updatedAt == null ? "" : updatedAt;
    }

    public static Dashboard create(String name, String endpoint) {
        return new Dashboard("", name, endpoint, List.of(), Instant.now().toString());
    }

    public Dashboard withName(String newName) {
        return new Dashboard(id, newName, endpoint, widgets, updatedAt);
    }

    public Dashboard withEndpoint(String newEndpoint) {
        return new Dashboard(id, name, newEndpoint, widgets, updatedAt);
    }

    public Dashboard withWidgets(List<Map<String, Object>> newWidgets) {
        return new Dashboard(id, name, endpoint, newWidgets, updatedAt);
    }

    public Optional<Map<String, Object>> widget(String widgetId) {
        return widgets.stream().filter(widget -> widgetId.equals(String.valueOf(widget.get("id")))).findFirst();
    }

    /** 追加或替换（按 id）一个组件。 */
    public Dashboard withWidget(Map<String, Object> widget) {
        String widgetId = String.valueOf(widget.get("id"));
        List<Map<String, Object>> updated = new ArrayList<>();
        boolean replaced = false;
        for (Map<String, Object> existing : widgets) {
            if (widgetId.equals(String.valueOf(existing.get("id")))) {
                updated.add(widget);
                replaced = true;
            } else {
                updated.add(existing);
            }
        }
        if (!replaced) {
            updated.add(widget);
        }
        return withWidgets(updated);
    }

    public Dashboard withoutWidget(String widgetId) {
        return withWidgets(widgets.stream()
                .filter(widget -> !widgetId.equals(String.valueOf(widget.get("id")))).toList());
    }

    /**
     * 回写浏览器端的布局事件（{@code [{"id":…,"x":…,"y":…,"w":…,"h":…}]}）。
     * 未知 id 忽略：布局事件与组件删除可能交错到达。
     */
    public Dashboard withLayout(String layoutJson) {
        List<Map<String, Object>> layout = JSON.readValue(layoutJson, new TypeReference<>() { });
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        for (Map<String, Object> item : layout) {
            Map<String, Object> position = new LinkedHashMap<>();
            for (String key : List.of("x", "y", "w", "h")) {
                Object value = item.get(key);
                position.put(key, value instanceof Number number ? number.intValue() : 0);
            }
            byId.put(String.valueOf(item.get("id")), position);
        }
        List<Map<String, Object>> updated = new ArrayList<>();
        for (Map<String, Object> widget : widgets) {
            Map<String, Object> position = byId.get(String.valueOf(widget.get("id")));
            if (position == null) {
                updated.add(widget);
            } else {
                Map<String, Object> copy = new LinkedHashMap<>(widget);
                copy.put("layout", position);
                updated.add(copy);
            }
        }
        return withWidgets(updated);
    }

    /** 下发给浏览器端运行时的定义 JSON。 */
    public String definitionJson() {
        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("id", id);
        definition.put("name", name);
        definition.put("widgets", widgets);
        return JSON.writeValueAsString(definition);
    }

    // ------------------------------------------------------------ 存储映射

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        if (!id.isBlank()) {
            map.put("id", id);
        }
        map.put("format", FORMAT);
        map.put("name", name);
        map.put("endpoint", endpoint);
        map.put("widgets", widgets);
        map.put("updatedAt", updatedAt);
        return map;
    }

    @SuppressWarnings("unchecked")
    public static Dashboard fromMap(Map<String, Object> map) {
        List<Map<String, Object>> widgets = new ArrayList<>();
        if (map.get("widgets") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> widget) {
                    widgets.add((Map<String, Object>) widget);
                }
            }
        }
        return new Dashboard(text(map.get("id")), text(map.get("name")), text(map.get("endpoint")),
                widgets, text(map.get("updatedAt")));
    }

    /** 是否为当前格式（D1 起）。旧版数据集/图表时代的定义没有 {@code format} 字段。 */
    public static boolean isCurrentFormat(Map<String, Object> map) {
        return map.get("format") instanceof Number number && number.intValue() == FORMAT;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
