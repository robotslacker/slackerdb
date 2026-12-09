package org.slackerdb.dbdesk.access.dashboard;

import org.slackerdb.dbdesk.i18n.LocalizedException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 设计器对单个组件定义的编辑操作（纯函数：入参不变，返回新 Map）。
 *
 * <p>界面只负责把控件的值交给这里；"改类型时保留哪些映射""默认值不写进定义"等规则集中在此，便于单测。</p>
 */
public final class WidgetEdits {

    private static final ObjectMapper JSON = new ObjectMapper();

    private WidgetEdits() {
    }

    // ------------------------------------------------------------ 创建

    public static Map<String, Object> create(String type, String id, int x, int y) {
        WidgetSchema.Type schema = WidgetSchema.require(type);
        Map<String, Object> widget = new LinkedHashMap<>();
        widget.put("id", id);
        widget.put("type", type);
        widget.put("title", "");
        widget.put("layout", layout(x, y, schema.defaultW(), schema.defaultH()));
        widget.put("refreshSeconds", 0);
        return widget;
    }

    /** 复制一个组件：新 id，放在原组件正下方，其余定义原样。 */
    public static Map<String, Object> duplicate(Map<String, Object> widget, String newId) {
        Map<String, Object> copy = deepCopy(widget);
        copy.put("id", newId);
        Map<String, Object> l = map(widget.get("layout"));
        copy.put("layout", layout(intOf(l.get("x")), intOf(l.get("y")) + intOf(l.get("h")),
                Math.max(1, intOf(l.get("w"))), Math.max(1, intOf(l.get("h")))));
        return copy;
    }

    /** 仪表板内未用过的组件 id：w1、w2…… */
    public static String nextId(Collection<Map<String, Object>> widgets) {
        Set<String> used = new java.util.HashSet<>();
        widgets.forEach(w -> used.add(String.valueOf(w.get("id"))));
        int n = widgets.size() + 1;
        while (used.contains("w" + n)) {
            n++;
        }
        return "w" + n;
    }

    // ------------------------------------------------------------ 基本

    public static Map<String, Object> setTitle(Map<String, Object> widget, String title) {
        Map<String, Object> copy = deepCopy(widget);
        copy.put("title", title == null ? "" : title.strip());
        return copy;
    }

    /**
     * 改类型：保留 id/标题/布局/数据源/刷新/联动；新类型也有的映射角色与选项保留，其余丢弃；
     * 非图表类型丢弃 optionOverride，非 custom 丢弃 option。
     */
    public static Map<String, Object> changeType(Map<String, Object> widget, String newType) {
        WidgetSchema.Type schema = WidgetSchema.require(newType);
        Map<String, Object> copy = deepCopy(widget);
        copy.put("type", newType);
        Map<String, Object> mapping = map(copy.get("mapping"));
        mapping.keySet().removeIf(key -> schema.role(key).isEmpty());
        // y 在散点图里是单字段、在柱/线图里是多字段：按新类型调整形态
        schema.role("y").ifPresent(role -> {
            Object y = mapping.get("y");
            if (y != null) {
                mapping.put("y", role.multi() ? listOf(y) : firstOf(y));
            }
        });
        putOrRemove(copy, "mapping", mapping);
        Map<String, Object> options = map(copy.get("options"));
        options.keySet().removeIf(key -> schema.option(key).isEmpty());
        putOrRemove(copy, "options", options);
        if (!schema.chart()) {
            copy.remove("optionOverride");
        }
        if (!"custom".equals(newType)) {
            copy.remove("option");
        }
        return copy;
    }

    // ------------------------------------------------------------ 数据源

    /** 选服务：换了服务就清空参数；service 为空表示去掉数据源。 */
    public static Map<String, Object> setSource(Map<String, Object> widget, String service, String version, String method) {
        Map<String, Object> copy = deepCopy(widget);
        if (service == null || service.isBlank()) {
            copy.remove("source");
            return copy;
        }
        Map<String, Object> previous = map(widget.get("source"));
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("service", service);
        source.put("version", version == null || version.isBlank() ? "1.0" : version);
        if ("POST".equalsIgnoreCase(method)) {
            source.put("method", "POST");
        }
        boolean same = service.equals(previous.get("service")) && source.get("version").equals(previous.get("version"));
        if (same && previous.get("params") instanceof Map<?, ?> params && !params.isEmpty()) {
            source.put("params", deepCopy(map(params)));
        }
        copy.put("source", source);
        return copy;
    }

    /** 参数：空值表示用服务的默认值（不写进定义）。 */
    public static Map<String, Object> setParam(Map<String, Object> widget, String name, String value) {
        Map<String, Object> copy = deepCopy(widget);
        Map<String, Object> source = map(copy.get("source"));
        if (source.isEmpty()) {
            return copy;
        }
        Map<String, Object> params = map(source.get("params"));
        if (value == null || value.isBlank()) {
            params.remove(name);
        } else {
            params.put(name, value.strip());
        }
        putOrRemove(source, "params", params);
        copy.put("source", source);
        return copy;
    }

    // ------------------------------------------------------------ 映射与选项

    /** 字段映射：value 为字段名或字段名列表；空值/空列表表示不设置。 */
    public static Map<String, Object> setRole(Map<String, Object> widget, String role, Object value) {
        WidgetSchema.Role schema = schemaOf(widget).role(role)
                .orElseThrow(() -> new LocalizedException("error.dashboard.unknownRole", role));
        Map<String, Object> copy = deepCopy(widget);
        Map<String, Object> mapping = map(copy.get("mapping"));
        Object normalized = schema.multi() ? listOf(value) : firstOf(value);
        if (normalized == null || normalized instanceof List<?> list && list.isEmpty()) {
            mapping.remove(role);
        } else {
            mapping.put(role, normalized);
        }
        putOrRemove(copy, "mapping", mapping);
        return copy;
    }

    /** 可选项：null、空串、等于默认值都表示不设置（定义里只留改过的项）。 */
    public static Map<String, Object> setOption(Map<String, Object> widget, String key, Object value) {
        WidgetSchema.Option schema = schemaOf(widget).option(key)
                .orElseThrow(() -> new LocalizedException("error.dashboard.unknownOption", key));
        Map<String, Object> copy = deepCopy(widget);
        Map<String, Object> options = map(copy.get("options"));
        boolean blank = value == null || value instanceof String s && s.isBlank()
                || value instanceof Map<?, ?> m && m.isEmpty();
        if (blank || Objects.equals(value, schema.defaultValue())) {
            options.remove(key);
        } else {
            options.put(key, value instanceof Map<?, ?> m ? deepCopy(map(m)) : value);
        }
        putOrRemove(copy, "options", options);
        return copy;
    }

    /** 数值格式：只保留有意义的键（digits、thousands=false、percent=true、prefix、unit）。 */
    public static Map<String, Object> format(Integer digits, boolean thousands, boolean percent, String prefix, String unit) {
        Map<String, Object> format = new LinkedHashMap<>();
        if (digits != null) {
            format.put("digits", digits);
        }
        if (!thousands) {
            format.put("thousands", false);
        }
        if (percent) {
            format.put("percent", true);
        }
        if (prefix != null && !prefix.isBlank()) {
            format.put("prefix", prefix);
        }
        if (unit != null && !unit.isBlank()) {
            format.put("unit", unit);
        }
        return format;
    }

    /** 树的数据形态：{@code path} 或 {@code parent}（父子表，缺省）。 */
    public static String treeShape(Map<String, Object> widget) {
        return map(widget.get("mapping")).get("path") != null ? "path" : "parent";
    }

    /** 切换树的数据形态：清掉另一种形态独有的映射。 */
    public static Map<String, Object> setTreeShape(Map<String, Object> widget, String shape) {
        Map<String, Object> copy = deepCopy(widget);
        Map<String, Object> mapping = map(copy.get("mapping"));
        List<String> keep = "path".equals(shape) ? WidgetSchema.TREE_PATH_ROLES : WidgetSchema.TREE_PARENT_ROLES;
        mapping.keySet().removeIf(key -> !keep.contains(key));
        putOrRemove(copy, "mapping", mapping);
        return copy;
    }

    /** 还没设置的必填映射（界面提示用）。树按当前数据形态判断。 */
    public static List<String> missingRoles(Map<String, Object> widget) {
        WidgetSchema.Type schema = schemaOf(widget);
        Map<String, Object> mapping = map(widget.get("mapping"));
        List<String> required = new ArrayList<>();
        if ("tree".equals(schema.type())) {
            required.addAll("path".equals(treeShape(widget)) ? List.of("path") : List.of("id", "parent"));
        } else {
            schema.roles().stream().filter(WidgetSchema.Role::required).forEach(r -> required.add(r.key()));
        }
        List<String> missing = new ArrayList<>();
        for (String key : required) {
            Object value = mapping.get(key);
            if (value == null || value instanceof List<?> list && list.isEmpty()) {
                missing.add(key);
            }
        }
        return missing;
    }

    // ------------------------------------------------------------ 刷新、联动、高级

    public static Map<String, Object> setRefresh(Map<String, Object> widget, int seconds) {
        Map<String, Object> copy = deepCopy(widget);
        copy.put("refreshSeconds", Math.max(0, seconds));
        return copy;
    }

    /** 联动开关（D4 解释）。两项都是默认值 true 时不写。 */
    public static Map<String, Object> setLinkage(Map<String, Object> widget, boolean emit, boolean listen) {
        Map<String, Object> copy = deepCopy(widget);
        Map<String, Object> linkage = map(copy.get("linkage"));
        if (emit) {
            linkage.remove("emit");
        } else {
            linkage.put("emit", false);
        }
        if (listen) {
            linkage.remove("listen");
        } else {
            linkage.put("listen", false);
        }
        putOrRemove(copy, "linkage", linkage);
        return copy;
    }

    /**
     * 联动字段对应（{@code linkage.fields}）：文本 {@code "region=area, month=m"}，空表示去掉；
     * 格式不对抛 {@link LocalizedException}（error.dashboard.invalidLinkageFields），定义不变。
     */
    public static Map<String, Object> setLinkageFields(Map<String, Object> widget, String text) {
        Map<String, Object> fields = new LinkedHashMap<>();
        if (text != null && !text.isBlank()) {
            for (String pair : text.split(",")) {
                if (pair.isBlank()) {
                    continue;
                }
                String[] parts = pair.split("=", -1);
                if (parts.length != 2 || parts[0].isBlank() || parts[1].isBlank()) {
                    throw new LocalizedException("error.dashboard.invalidLinkageFields", pair.strip());
                }
                fields.put(parts[0].strip(), parts[1].strip());
            }
        }
        Map<String, Object> copy = deepCopy(widget);
        Map<String, Object> linkage = map(copy.get("linkage"));
        putOrRemove(linkage, "fields", fields);
        putOrRemove(copy, "linkage", linkage);
        return copy;
    }

    /** {@code linkage.fields} → 编辑框文本。 */
    public static String linkageFieldsText(Map<String, Object> widget) {
        Map<String, Object> fields = map(map(widget.get("linkage")).get("fields"));
        return fields.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                .collect(java.util.stream.Collectors.joining(", "));
    }

    /**
     * 写 JSON 对象字段（{@code option} / {@code optionOverride}）：空表示去掉；不是 JSON 对象时抛
     * {@link LocalizedException}（error.dashboard.invalidJson），定义不变。
     */
    public static Map<String, Object> setJson(Map<String, Object> widget, String field, String json) {
        Map<String, Object> copy = deepCopy(widget);
        if (json == null || json.isBlank()) {
            copy.remove(field);
            return copy;
        }
        Map<String, Object> value;
        try {
            value = JSON.readValue(json, new TypeReference<Map<String, Object>>() { });
        } catch (tools.jackson.core.JacksonException e) {
            throw new LocalizedException(e, "error.dashboard.invalidJson", field, e.getOriginalMessage());
        }
        copy.put(field, value);
        return copy;
    }

    public static String toJson(Object value, boolean pretty) {
        return pretty ? JSON.writerWithDefaultPrettyPrinter().writeValueAsString(value) : JSON.writeValueAsString(value);
    }

    // ------------------------------------------------------------ 工具

    private static WidgetSchema.Type schemaOf(Map<String, Object> widget) {
        return WidgetSchema.require(String.valueOf(widget.get("type")));
    }

    private static Map<String, Object> layout(int x, int y, int w, int h) {
        Map<String, Object> layout = new LinkedHashMap<>();
        layout.put("x", x);
        layout.put("y", y);
        layout.put("w", w);
        layout.put("h", h);
        return layout;
    }

    private static void putOrRemove(Map<String, Object> target, String key, Map<String, Object> value) {
        if (value.isEmpty()) {
            target.remove(key);
        } else {
            target.put(key, value);
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m) : new LinkedHashMap<>();
    }

    private static List<String> listOf(Object value) {
        List<String> list = new ArrayList<>();
        if (value instanceof Collection<?> c) {
            c.forEach(v -> {
                if (v != null && !String.valueOf(v).isBlank()) {
                    list.add(String.valueOf(v));
                }
            });
        } else if (value != null && !String.valueOf(value).isBlank()) {
            list.add(String.valueOf(value));
        }
        return list;
    }

    private static String firstOf(Object value) {
        List<String> list = listOf(value);
        return list.isEmpty() ? null : list.get(0);
    }

    private static int intOf(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }

    @SuppressWarnings("unchecked")
    static <T> T deepCopy(T value) {
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> copy.put(String.valueOf(k), deepCopy(v)));
            return (T) copy;
        }
        if (value instanceof List<?> l) {
            List<Object> copy = new ArrayList<>();
            l.forEach(v -> copy.add(deepCopy(v)));
            return (T) copy;
        }
        return value;
    }
}
