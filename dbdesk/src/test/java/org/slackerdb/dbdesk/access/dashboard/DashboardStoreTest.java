package org.slackerdb.dbdesk.access.dashboard;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbdesk.access.definitions.FileDefinitionBackend;
import org.slackerdb.dbdesk.i18n.LocalizedException;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** D1：仪表板新模型（不透明组件 + endpoint）与存储。 */
class DashboardStoreTest {

    @TempDir
    Path dir;

    private static Map<String, Object> widget(String id) {
        return Map.of("id", id, "type", "bar", "layout", Map.of("x", 0, "y", 0, "w", 4, "h", 3),
                "source", Map.of("service", "sales", "version", "1.0"),
                "mapping", Map.of("x", "region", "y", List.of("amount")));
    }

    @Test
    void roundTripKeepsWidgetsOpaque() {
        DashboardStore store = new DashboardStore(new FileDefinitionBackend(dir));
        Dashboard saved = store.save(Dashboard.create("Sales", "http://127.0.0.1:18080")
                .withWidget(widget("w1")).withWidget(widget("w2")));
        assertFalse(saved.id().isBlank());

        Dashboard loaded = store.find(saved.id()).orElseThrow();
        assertEquals("http://127.0.0.1:18080", loaded.endpoint());
        assertEquals(2, loaded.widgets().size());
        assertEquals(Map.of("service", "sales", "version", "1.0"), loaded.widget("w1").orElseThrow().get("source"));
        assertEquals(List.of("amount"), ((Map<?, ?>) loaded.widget("w2").orElseThrow().get("mapping")).get("y"));
    }

    @Test
    void layoutEventUpdatesOnlyKnownWidgets() {
        Dashboard dashboard = Dashboard.create("Layout", "").withWidget(widget("w1")).withWidget(widget("w2"));
        Dashboard moved = dashboard.withLayout("[{\"id\":\"w2\",\"x\":4,\"y\":1,\"w\":8,\"h\":5},"
                + "{\"id\":\"gone\",\"x\":0,\"y\":0,\"w\":1,\"h\":1}]");
        assertEquals(Map.of("x", 0, "y", 0, "w", 4, "h", 3), moved.widget("w1").orElseThrow().get("layout"));
        assertEquals(Map.of("x", 4, "y", 1, "w", 8, "h", 5), moved.widget("w2").orElseThrow().get("layout"));
        assertEquals(2, moved.widgets().size());
        assertEquals("bar", moved.widget("w2").orElseThrow().get("type"), "其余字段保持不变");
    }

    @Test
    void rejectsDuplicateWidgetIdsAndNames() {
        assertThrows(LocalizedException.class,
                () -> Dashboard.create("Dup", "").withWidgets(List.of(widget("w1"), widget("w1"))));
        DashboardStore store = new DashboardStore(new FileDefinitionBackend(dir));
        store.save(Dashboard.create("Same", ""));
        assertThrows(LocalizedException.class, () -> store.save(Dashboard.create("same", "")));
    }

    @Test
    void replaceAndRemoveWidget() {
        Dashboard dashboard = Dashboard.create("Edit", "").withWidget(widget("w1"));
        Dashboard renamed = dashboard.withWidget(Map.of("id", "w1", "type", "kpi"));
        assertEquals(1, renamed.widgets().size());
        assertEquals("kpi", renamed.widget("w1").orElseThrow().get("type"));
        assertTrue(renamed.withoutWidget("w1").widgets().isEmpty());
    }

    @Test
    void legacyDefinitionsAreIgnoredAndPurgeable() {
        FileDefinitionBackend backend = new FileDefinitionBackend(dir);
        // 数据集时代的定义：cards + chartId，没有 format
        backend.save("dashboards", Map.of("name", "Old", "cards", List.of(Map.of("chartId", "c1"))));
        DashboardStore store = new DashboardStore(backend);
        store.save(Dashboard.create("New", ""));

        assertEquals(List.of("New"), store.all().stream().map(Dashboard::name).toList());
        assertEquals(1, store.legacyIds().size());
        assertTrue(store.find(store.legacyIds().get(0)).isEmpty());
        assertEquals(1, store.purgeLegacy());
        assertTrue(store.legacyIds().isEmpty());
        assertEquals(1, backend.list("dashboards").size());
    }

    @Test
    void definitionJsonCarriesWidgets() {
        Dashboard dashboard = Dashboard.create("Json", "").withWidget(widget("w1"));
        String json = dashboard.definitionJson();
        assertTrue(json.contains("\"widgets\":[{") && json.contains("\"id\":\"w1\""), json);
        assertFalse(json.contains("endpoint"), "端点只在服务端用，不下发浏览器");
    }
}
