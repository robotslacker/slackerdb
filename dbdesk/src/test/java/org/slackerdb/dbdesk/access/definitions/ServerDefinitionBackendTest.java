package org.slackerdb.dbdesk.access.definitions;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slackerdb.dbdesk.access.dashboard.Dashboard;
import org.slackerdb.dbdesk.access.dashboard.DashboardStore;
import org.slackerdb.dbdesk.access.portal.Portal;
import org.slackerdb.dbdesk.access.portal.PortalStore;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M5/D1：服务端定义后端（真服务端）与仪表板/门户存储的切换。
 *
 * <pre>
 *   mvn -Pdbdesk -pl dbdesk test "-Ddbdesk.management.url=http://127.0.0.1:8409" "-Dtest=ServerDefinitionBackendTest"
 * </pre>
 *
 * <p>需要服务端已升级到带 {@code /definitions/*} 的版本（`features.definitions=true`）。</p>
 */
@EnabledIfSystemProperty(named = "dbdesk.management.url", matches = ".+")
class ServerDefinitionBackendTest {

    private static final String URL = System.getProperty("dbdesk.management.url");
    private ServerDefinitionBackend backend;

    @BeforeEach
    void setUp() {
        backend = new ServerDefinitionBackend(URL);
        DefinitionBackends.override(backend);
    }

    @AfterEach
    void tearDown() {
        DefinitionBackends.override(null);
    }

    private Map<String, Object> definition(String name) {
        return Map.of("name", name, "format", 2, "widgets", List.of());
    }

    @Test
    @DisplayName("CRUD 往返：create → list → find → update → delete")
    void crudRoundTrip() {
        String name = "M5 后端 " + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> created = backend.save("dashboards", definition(name));
        String id = String.valueOf(created.get("id"));
        assertFalse(id.isBlank(), "服务端应生成 id");
        assertEquals(name, created.get("name"));

        assertTrue(backend.list("dashboards").stream()
                        .anyMatch(item -> id.equals(String.valueOf(item.get("id")))),
                "列表里应包含刚创建的定义");
        assertTrue(backend.find("dashboards", id).isPresent());

        Map<String, Object> toUpdate = new java.util.LinkedHashMap<>(created);
        toUpdate.put("name", name + "-改");
        Map<String, Object> updated = backend.save("dashboards", toUpdate);
        assertEquals(name + "-改", updated.get("name"));

        assertTrue(backend.delete("dashboards", id));
        assertFalse(backend.find("dashboards", id).isPresent());
        assertFalse(backend.delete("dashboards", id), "重复删除应返回 false（幂等）");
    }

    @Test
    @DisplayName("并发冲突：用过期 updatedAt 更新 → ConflictException")
    void staleUpdatedAtConflicts() {
        String name = "M5 冲突 " + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> created = backend.save("dashboards", definition(name));

        Map<String, Object> stale = new java.util.LinkedHashMap<>(created);
        stale.put("updatedAt", "1999-01-01T00:00:00Z");

        assertThrows(ServerDefinitionBackend.ConflictException.class,
                () -> backend.save("dashboards", stale));
        backend.delete("dashboards", String.valueOf(created.get("id")));
    }

    @Test
    @DisplayName("同 kind 重名 → ConflictException")
    void duplicateNameConflicts() {
        String name = "M5 重名 " + UUID.randomUUID().toString().substring(0, 8);
        Map<String, Object> first = backend.save("dashboards", definition(name));
        assertThrows(ServerDefinitionBackend.ConflictException.class,
                () -> backend.save("dashboards", definition(name)));
        backend.delete("dashboards", String.valueOf(first.get("id")));
    }

    @Test
    @DisplayName("仪表板/门户 Store 走服务端（页面无感知），发布路径可查")
    void storesDelegateToServer() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        DashboardStore dashboardStore = DashboardStore.defaultStore();
        Dashboard dashboard = dashboardStore.save(Dashboard.create("D1 dashboard " + suffix, "")
                .withWidget(Map.of("id", "w1", "type", "bar",
                        "source", Map.of("service", "sales", "version", "1.0"))));
        assertTrue(backend.find("dashboards", dashboard.id()).isPresent(), "仪表板应写到服务端");
        assertEquals(1, dashboardStore.find(dashboard.id()).orElseThrow().widgets().size());

        PortalStore portalStore = PortalStore.defaultStore();
        Portal portal = portalStore.save(Portal.create("D1 portal " + suffix, null,
                List.of(Portal.MenuItem.leaf("home", dashboard.id()))));
        assertTrue(backend.find("portals", portal.id()).isPresent(), "门户应写到服务端");
        portalStore.publish(portal.id(), "d1-" + suffix.toLowerCase());
        assertTrue(portalStore.findPublished("d1-" + suffix.toLowerCase()).isPresent());
        portalStore.unpublish(portal.id());
        assertFalse(portalStore.findPublished("d1-" + suffix.toLowerCase()).isPresent());

        portalStore.delete(portal.id());
        dashboardStore.delete(dashboard.id());
    }

    @Test
    @DisplayName("迁移：本地文件 → 服务端，幂等（第二次全部 skipped）")
    void migratesLocalFilesToServer(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir)
            throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        // 先在临时目录里造一份"本地定义"（用的就是 M4 的文件格式）
        FileDefinitionBackend local = new FileDefinitionBackend(tempDir);
        local.save("dashboards", Map.of("name", "migrated dashboard " + suffix, "format", 2, "widgets", List.of()));
        local.save("portals", Map.of("name", "migrated portal " + suffix, "format", 2, "menu", List.of()));

        DefinitionMigration.Summary first = DefinitionMigration.fileToServer(local, backend);
        assertEquals(2, first.copied(), "两份定义都应迁移：" + first.failed());
        assertTrue(first.failed().isEmpty(), "不应有失败：" + first.failed());

        DefinitionMigration.Summary second = DefinitionMigration.fileToServer(local, backend);
        assertEquals(0, second.copied(), "第二次不应再拷贝");
        assertEquals(2, second.skipped(), "第二次应全部跳过（幂等）");

        // 收尾：把迁移过去的两条删掉
        for (String kind : List.of("dashboards", "portals")) {
            for (Map<String, Object> item : local.list(kind)) {
                backend.delete(kind, String.valueOf(item.get("id")));
            }
        }
    }
}
