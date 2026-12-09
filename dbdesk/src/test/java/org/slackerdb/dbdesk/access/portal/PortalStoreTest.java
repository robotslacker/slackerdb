package org.slackerdb.dbdesk.access.portal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbdesk.access.definitions.FileDefinitionBackend;
import org.slackerdb.dbdesk.i18n.LocalizedException;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** D1：门户菜单树、发布/撤销发布、路径唯一性。 */
class PortalStoreTest {

    @TempDir
    Path dir;

    private static List<Portal.MenuItem> threeLevels() {
        return List.of(
                Portal.MenuItem.leaf("Overview", "d1"),
                Portal.MenuItem.group("Sales", List.of(
                        Portal.MenuItem.leaf("By region", "d2"),
                        Portal.MenuItem.group("Detail", List.of(Portal.MenuItem.leaf("Orders", "d3"))))));
    }

    @Test
    void menuTreeRoundTrips() {
        PortalStore store = new PortalStore(new FileDefinitionBackend(dir));
        Portal saved = store.save(Portal.create("Ops", "Operations", threeLevels()));
        Portal loaded = store.find(saved.id()).orElseThrow();
        assertEquals("Operations", loaded.title());
        assertEquals(saved.menu(), loaded.menu(), "菜单 id 保存后保持稳定");
        assertEquals(List.of("d1", "d2", "d3"), loaded.leaves().stream().map(Portal.MenuItem::dashboardId).toList());
        assertEquals("d1", loaded.firstLeaf().orElseThrow().dashboardId());
        String ordersId = loaded.menu().get(1).children().get(1).children().get(0).id();
        assertEquals("Orders", loaded.findMenu(ordersId).orElseThrow().label());
        assertFalse(loaded.published());
    }

    @Test
    void publishUnpublishRepublish() {
        PortalStore store = new PortalStore(new FileDefinitionBackend(dir));
        Portal portal = store.save(Portal.create("Ops", null, threeLevels()));

        Portal published = store.publish(portal.id(), "  Ops-2026 ");
        assertEquals("ops-2026", published.publishPath(), "路径规范化为小写、去空白");
        assertEquals(portal.id(), store.findPublished("ops-2026").orElseThrow().id());

        store.unpublish(portal.id());
        assertTrue(store.findPublished("ops-2026").isEmpty(), "撤销后原地址立即失效");
        assertNull(store.find(portal.id()).orElseThrow().publishPath());

        store.publish(portal.id(), "ops-new");
        assertTrue(store.findPublished("ops-new").isPresent());
        assertTrue(store.findPublished("ops-2026").isEmpty());
    }

    @Test
    void publishPathIsUniqueAndValidated() {
        PortalStore store = new PortalStore(new FileDefinitionBackend(dir));
        Portal a = store.save(Portal.create("A", null, List.of()));
        Portal b = store.save(Portal.create("B", null, List.of()));
        store.publish(a.id(), "shared");
        assertThrows(LocalizedException.class, () -> store.publish(b.id(), "shared"));
        assertThrows(LocalizedException.class, () -> store.publish(b.id(), "-bad"));
        assertThrows(LocalizedException.class, () -> store.publish(b.id(), "has/slash"));
        assertThrows(LocalizedException.class, () -> store.publish(b.id(), ""));
        assertTrue(store.findPublished("../x").isEmpty());
    }

    @Test
    void menuItemIsLeafOrGroup() {
        assertThrows(LocalizedException.class, () -> new Portal.MenuItem("m1", "Both", "d1",
                List.of(Portal.MenuItem.leaf("child", "d2"))));
        assertThrows(LocalizedException.class, () -> Portal.create("Dup", null, List.of(
                new Portal.MenuItem("m1", "a", "d1", List.of()), new Portal.MenuItem("m1", "b", "d2", List.of()))));
    }

    @Test
    void legacyTokenPortalsAreIgnored() {
        FileDefinitionBackend backend = new FileDefinitionBackend(dir);
        backend.save("portals", Map.of("name", "Old", "dashboardId", "x", "token", "abc"));
        PortalStore store = new PortalStore(backend);
        assertTrue(store.all().isEmpty());
        assertEquals(1, store.legacyIds().size());
        assertEquals(1, store.purgeLegacy());
    }
}
