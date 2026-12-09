package org.slackerdb.dbdesk.ui;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** WidgetEditor 读组件定义（Map/List 混合的 JSON 结构）时的小工具。 */
final class WidgetEditorSupport {

    private WidgetEditorSupport() {
    }

    static Map<String, Object> map(Map<?, ?> value) {
        Map<String, Object> copy = new LinkedHashMap<>();
        value.forEach((k, v) -> copy.put(String.valueOf(k), v));
        return copy;
    }

    /** 字段名或字段名列表 → 列表。 */
    static List<String> strings(Object value) {
        List<String> list = new ArrayList<>();
        if (value instanceof Collection<?> c) {
            c.forEach(v -> list.add(String.valueOf(v)));
        } else if (value != null) {
            list.add(String.valueOf(value));
        }
        return list;
    }
}
