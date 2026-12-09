package org.slackerdb.dbdesk.ui.spike;

import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * S0 原型用的固定仪表板定义。依赖 dbserver 上注册的两个演示服务：
 * {@code sales}（region, month, amount）与 {@code big}（10 万行，参数 n）。
 */
final class S0Fixtures {

    static final ObjectMapper JSON = new ObjectMapper();

    private S0Fixtures() {
    }

    static Map<String, Object> widget(String id, String type, String title, int x, int y, int w, int h,
                                      String service, Map<String, Object> mapping, int refreshSeconds) {
        Map<String, Object> widget = new LinkedHashMap<>();
        widget.put("id", id);
        widget.put("type", type);
        widget.put("title", title);
        widget.put("layout", new LinkedHashMap<>(Map.of("x", x, "y", y, "w", w, "h", h)));
        widget.put("source", Map.of("service", service, "version", "1.0"));
        widget.put("mapping", mapping);
        widget.put("refreshSeconds", refreshSeconds);
        return widget;
    }

    /** 设计器原型：4 个组件，其中 w4 每 2 秒刷新，w3 取 10 万行。 */
    static List<Map<String, Object>> designerWidgets() {
        List<Map<String, Object>> widgets = new ArrayList<>();
        widgets.add(widget("w1", "bar", "Sales by region", 0, 0, 6, 4, "sales",
                Map.of("x", "region", "y", List.of("amount")), 0));
        widgets.add(widget("w2", "line", "Sales by month", 6, 0, 6, 4, "sales",
                Map.of("x", "month", "y", List.of("amount")), 0));
        Map<String, Object> rowCount = widget("w3", "kpi", "Rows in big (100k)", 0, 4, 4, 2, "big", Map.of("value", "id"), 0);
        // maxRows 0：S0/S4 要测 10 万行整体经代理到达浏览器，不受默认 5 万行上限影响
        rowCount.put("options", Map.of("aggregate", "count", "maxRows", 0));
        widgets.add(rowCount);
        widgets.add(widget("w4", "kpi", "Total amount (refresh 2s)", 4, 4, 4, 2, "sales",
                Map.of("value", "amount"), 2));
        return widgets;
    }

    /** S4 打印原型：在设计器组件之后追加 8 个组件，总高度超过一页 A4 横向。 */
    static List<Map<String, Object>> manyWidgets() {
        List<Map<String, Object>> widgets = designerWidgets();
        for (int i = 0; i < 8; i++) {
            boolean bar = i % 2 == 0;
            widgets.add(widget("m" + i, bar ? "bar" : "line", (bar ? "Region " : "Month ") + i,
                    (i % 2) * 6, 6 + (i / 2) * 4, 6, 4, "sales",
                    Map.of("x", bar ? "region" : "month", "y", List.of("amount")), 0));
        }
        return widgets;
    }

    /** 门户原型：两个仪表板。 */
    static List<Map<String, Object>> portalWidgets(String menuId) {
        if ("m2".equals(menuId)) {
            return List.of(widget("p1", "line", "Monthly trend", 0, 0, 12, 4, "sales",
                    Map.of("x", "month", "y", List.of("amount")), 30));
        }
        return List.of(
                widget("p1", "bar", "By region", 0, 0, 6, 4, "sales",
                        Map.of("x", "region", "y", List.of("amount")), 30),
                widget("p2", "kpi", "Total amount", 6, 0, 6, 2, "sales", Map.of("value", "amount"), 10));
    }

    static String definition(List<Map<String, Object>> widgets) {
        return JSON.writeValueAsString(Map.of("widgets", widgets));
    }
}
