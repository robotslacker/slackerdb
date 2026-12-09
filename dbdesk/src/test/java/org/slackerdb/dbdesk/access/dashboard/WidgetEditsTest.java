package org.slackerdb.dbdesk.access.dashboard;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbdesk.i18n.LocalizedException;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WidgetEditsTest {

    private static Map<String, Object> bar() {
        Map<String, Object> w = WidgetEdits.create("bar", "w1", 0, 0);
        w = WidgetEdits.setSource(w, "desk_sales", "1.0", "GET");
        w = WidgetEdits.setRole(w, "x", "region");
        w = WidgetEdits.setRole(w, "y", List.of("amount", "cost"));
        w = WidgetEdits.setOption(w, "stack", true);
        return w;
    }

    @Test
    void createUsesSchemaSize() {
        Map<String, Object> w = WidgetEdits.create("kpi", "w3", 2, 4);
        assertEquals(Map.of("x", 2, "y", 4, "w", 3, "h", 2), w.get("layout"));
        assertEquals("kpi", w.get("type"));
    }

    @Test
    void editsDoNotMutateInput() {
        Map<String, Object> w = bar();
        String before = WidgetEdits.toJson(w, false);
        WidgetEdits.setTitle(w, "x");
        WidgetEdits.setRole(w, "x", null);
        WidgetEdits.changeType(w, "pie");
        assertEquals(before, WidgetEdits.toJson(w, false));
    }

    @Test
    void defaultsAndBlanksAreNotStored() {
        Map<String, Object> w = WidgetEdits.setOption(bar(), "stack", false);
        assertNull(w.get("options"));
        w = WidgetEdits.setOption(w, "aggregate", "sum");
        assertNull(w.get("options"));
        w = WidgetEdits.setOption(w, "sort", "");
        assertNull(w.get("options"));
        w = WidgetEdits.setOption(w, "aggregate", "avg");
        assertEquals(Map.of("aggregate", "avg"), w.get("options"));
        assertThrows(LocalizedException.class, () -> WidgetEdits.setOption(bar(), "donut", true));
    }

    @Test
    void changeTypeKeepsCompatibleMappingAndReshapesY() {
        Map<String, Object> scatter = WidgetEdits.changeType(bar(), "scatter");
        @SuppressWarnings("unchecked")
        Map<String, Object> mapping = (Map<String, Object>) scatter.get("mapping");
        assertEquals("region", mapping.get("x"));
        assertEquals("amount", mapping.get("y"));
        assertNull(scatter.get("options"), "stack is not a scatter option");
        Map<String, Object> pie = WidgetEdits.changeType(bar(), "pie");
        assertNull(pie.get("mapping"));
        assertEquals("desk_sales", ((Map<?, ?>) pie.get("source")).get("service"));
        Map<String, Object> line = WidgetEdits.changeType(scatter, "line");
        assertEquals(List.of("amount"), ((Map<?, ?>) line.get("mapping")).get("y"));
    }

    @Test
    void sourceParamsResetWhenServiceChanges() {
        Map<String, Object> w = WidgetEdits.setParam(bar(), "n", " 5 ");
        assertEquals(Map.of("n", "5"), ((Map<?, ?>) w.get("source")).get("params"));
        Map<String, Object> same = WidgetEdits.setSource(w, "desk_sales", "1.0", "GET");
        assertEquals(Map.of("n", "5"), ((Map<?, ?>) same.get("source")).get("params"));
        Map<String, Object> other = WidgetEdits.setSource(w, "desk_top", "1.0", "POST");
        assertEquals(Map.of("service", "desk_top", "version", "1.0", "method", "POST"), other.get("source"));
        assertNull(((Map<?, ?>) WidgetEdits.setParam(w, "n", "").get("source")).get("params"));
        assertFalse(WidgetEdits.setSource(w, "", null, null).containsKey("source"));
    }

    @Test
    void missingRolesFollowTreeShape() {
        Map<String, Object> tree = WidgetEdits.create("tree", "t", 0, 0);
        assertEquals(List.of("id", "parent"), WidgetEdits.missingRoles(tree));
        tree = WidgetEdits.setRole(tree, "id", "id");
        tree = WidgetEdits.setRole(tree, "path", "p");
        assertEquals("path", WidgetEdits.treeShape(tree));
        assertEquals(List.of(), WidgetEdits.missingRoles(tree));
        tree = WidgetEdits.setTreeShape(tree, "parent");
        assertEquals(Map.of("id", "id"), tree.get("mapping"));
        assertEquals(List.of("x", "y"), WidgetEdits.missingRoles(WidgetEdits.create("bar", "b", 0, 0)));
    }

    @Test
    void formatKeepsOnlyMeaningfulKeys() {
        assertEquals(Map.of(), WidgetEdits.format(null, true, false, " ", ""));
        assertEquals(Map.of("digits", 1, "thousands", false, "percent", true, "prefix", "¥"),
                WidgetEdits.format(1, false, true, "¥", null));
        Map<String, Object> kpi = WidgetEdits.setOption(WidgetEdits.create("kpi", "k", 0, 0), "format", Map.of());
        assertNull(kpi.get("options"));
    }

    @Test
    void jsonFieldsValidate() {
        Map<String, Object> w = WidgetEdits.setJson(bar(), "optionOverride", "{\"grid\":{\"top\":10}}");
        assertEquals(Map.of("grid", Map.of("top", 10)), w.get("optionOverride"));
        assertThrows(LocalizedException.class, () -> WidgetEdits.setJson(bar(), "optionOverride", "[1]"));
        assertThrows(LocalizedException.class, () -> WidgetEdits.setJson(bar(), "optionOverride", "{oops"));
        assertFalse(WidgetEdits.setJson(w, "optionOverride", " ").containsKey("optionOverride"));
        assertFalse(WidgetEdits.changeType(w, "table").containsKey("optionOverride"));
    }

    @Test
    void duplicateAndIds() {
        Map<String, Object> w = bar();
        Map<String, Object> copy = WidgetEdits.duplicate(w, "w2");
        assertEquals("w2", copy.get("id"));
        assertEquals(Map.of("x", 0, "y", 4, "w", 6, "h", 4), copy.get("layout"));
        assertEquals(w.get("mapping"), copy.get("mapping"));
        assertEquals("w3", WidgetEdits.nextId(List.of(w, copy)));
        assertEquals("w4", WidgetEdits.nextId(List.of(Map.of("id", "w3"), Map.of("id", "w2"), Map.of("id", "w1"))));
    }

    @Test
    void linkageAndRefresh() {
        Map<String, Object> w = WidgetEdits.setLinkage(bar(), false, true);
        assertEquals(Map.of("emit", false), w.get("linkage"));
        assertFalse(WidgetEdits.setLinkage(w, true, true).containsKey("linkage"));
        assertEquals(0, WidgetEdits.setRefresh(w, -5).get("refreshSeconds"));
        assertTrue(WidgetEdits.setRefresh(w, 30).get("refreshSeconds").equals(30));
    }

    @Test
    void linkageFieldAliases() {
        Map<String, Object> w = WidgetEdits.setLinkage(bar(), false, true);
        w = WidgetEdits.setLinkageFields(w, " region = area , month=m,");
        assertEquals(Map.of("emit", false, "fields", Map.of("region", "area", "month", "m")), w.get("linkage"));
        assertEquals("region=area, month=m", WidgetEdits.linkageFieldsText(w));
        assertThrows(LocalizedException.class, () -> WidgetEdits.setLinkageFields(bar(), "region"));
        assertThrows(LocalizedException.class, () -> WidgetEdits.setLinkageFields(bar(), "=x"));
        Map<String, Object> cleared = WidgetEdits.setLinkageFields(WidgetEdits.setLinkage(w, true, true), "");
        assertFalse(cleared.containsKey("linkage"));
        // 开关回到默认时保留字段对应
        assertEquals(Map.of("fields", Map.of("region", "area", "month", "m")),
                WidgetEdits.setLinkage(w, true, true).get("linkage"));
    }
}
