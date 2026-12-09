package org.slackerdb.dbdesk.access.portal;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbdesk.access.portal.MenuEdits.Position;
import org.slackerdb.dbdesk.access.portal.MenuEdits.ProblemKind;
import org.slackerdb.dbdesk.access.portal.Portal.MenuItem;
import org.slackerdb.dbdesk.i18n.LocalizedException;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MenuEditsTest {

    private static MenuItem page(String id, String dashboard) {
        return new MenuItem(id, id.toUpperCase(), dashboard, List.of(), false);
    }

    private static MenuItem group(String id, MenuItem... children) {
        return new MenuItem(id, id.toUpperCase(), null, List.of(children), true);
    }

    /** 紧凑写法：a(b,c) d —— 只看结构与顺序。 */
    private static String shape(List<MenuItem> items) {
        return items.stream().map(item -> item.group() ? item.id() + "(" + shape(item.children()) + ")" : item.id())
                .collect(Collectors.joining(","));
    }

    // sales(east, west) ops(stock(s1)) about
    private static final List<MenuItem> MENU = List.of(
            group("sales", page("east", "d1"), page("west", "d2")),
            group("ops", group("stock", page("s1", "d3"))),
            page("about", "d4"));

    @Test
    void addFollowsTheSelection() {
        assertEquals("m1", MenuEdits.nextId(MENU));
        assertEquals("sales(east,west,m1),ops(stock(s1)),about",
                shape(MenuEdits.add(MENU, page("m1", null), "sales")), "group selected: append inside");
        assertEquals("sales(east,m1,west),ops(stock(s1)),about",
                shape(MenuEdits.add(MENU, page("m1", null), "east")), "page selected: insert after");
        assertEquals("sales(east,west),ops(stock(s1)),about,m1", shape(MenuEdits.add(MENU, page("m1", null), null)));
        assertThrows(LocalizedException.class, () -> MenuEdits.insert(MENU, page("m1", null), "about", Position.INSIDE));
        assertThrows(LocalizedException.class, () -> MenuEdits.add(MENU, page("east", null), null), "duplicate id");
        assertEquals("sales(east,west),ops(stock(s1)),about", shape(MENU), "original untouched");
    }

    @Test
    void emptyGroupsStayGroupsThroughStorage() {
        List<MenuItem> menu = MenuEdits.add(MENU, new MenuItem("m1", "New group", null, List.of(), true), null);
        Portal portal = new Portal("p", "P", null, null, menu, "");
        @SuppressWarnings("unchecked")
        Portal back = Portal.fromMap(new tools.jackson.databind.ObjectMapper().readValue(
                new tools.jackson.databind.ObjectMapper().writeValueAsString(portal.toMap()), Map.class));
        MenuItem empty = back.findMenu("m1").orElseThrow();
        assertTrue(empty.group() && empty.children().isEmpty());
        assertFalse(back.findMenu("about").orElseThrow().group());
        // D1 写法：有 children 即分组
        assertTrue(new MenuItem("x", "X", null, List.of(page("y", "d")), false).group());
    }

    @Test
    void moveKeepsSubtreesAndRefusesCycles() {
        assertEquals("ops(stock(s1),sales(east,west)),about",
                shape(MenuEdits.move(MENU, "sales", "ops", Position.INSIDE)));
        assertEquals("sales(east,west),ops(stock(about,s1))",
                shape(MenuEdits.move(MENU, "about", "s1", Position.BEFORE)));
        assertEquals("sales(west,east),ops(stock(s1)),about", shape(MenuEdits.move(MENU, "east", "west", Position.AFTER)));
        assertThrows(LocalizedException.class, () -> MenuEdits.move(MENU, "ops", "s1", Position.AFTER), "into own subtree");
        assertThrows(LocalizedException.class, () -> MenuEdits.move(MENU, "about", "east", Position.INSIDE), "into a page");
        assertSame(MENU, MenuEdits.move(MENU, "east", "east", Position.AFTER));
    }

    @Test
    void upDownIndentOutdent() {
        assertEquals("sales(west,east),ops(stock(s1)),about", shape(MenuEdits.moveUp(MENU, "west")));
        assertSame(MENU, MenuEdits.moveUp(MENU, "east"), "already first");
        assertSame(MENU, MenuEdits.moveDown(MENU, "about"), "already last");
        assertEquals("sales(east,west),about,ops(stock(s1))", shape(MenuEdits.moveDown(MENU, "ops")));
        assertEquals("sales(east,west),ops(stock(s1),about)", shape(MenuEdits.indent(MENU, "about")));
        assertSame(MENU, MenuEdits.indent(MENU, "west"), "previous sibling is a page");
        assertEquals("sales(east,west),ops(stock(),s1),about", shape(MenuEdits.outdent(MENU, "s1")), "stock stays an (empty) group");
        assertSame(MENU, MenuEdits.outdent(MENU, "about"), "already top level");
        assertEquals(3, MenuEdits.depth(MENU));
        assertEquals(3, MenuEdits.depthOf(MENU, "s1"));
    }

    @Test
    void renameBindRemove() {
        List<MenuItem> menu = MenuEdits.rename(MENU, "s1", "  Stock levels ");
        assertEquals("Stock levels", MenuEdits.find(menu, "s1").orElseThrow().label());
        assertThrows(LocalizedException.class, () -> MenuEdits.rename(MENU, "s1", " "));
        assertEquals("d9", MenuEdits.find(MenuEdits.setDashboard(MENU, "east", "d9"), "east").orElseThrow().dashboardId());
        assertEquals(null, MenuEdits.find(MenuEdits.setDashboard(MENU, "east", null), "east").orElseThrow().dashboardId());
        assertThrows(LocalizedException.class, () -> MenuEdits.setDashboard(MENU, "sales", "d1"));
        assertEquals("sales(east,west),about", shape(MenuEdits.remove(MENU, "ops")), "removes the subtree");
        assertThrows(LocalizedException.class, () -> MenuEdits.remove(MENU, "nope"));
    }

    @Test
    void problemsAreWarningsByKind() {
        List<MenuItem> menu = List.of(
                group("a", group("b", group("c", page("deep", "d1")))),
                page("unbound", null),
                page("gone", "dX"),
                new MenuItem("empty", "Empty", null, List.of(), true));
        List<MenuEdits.Problem> problems = MenuEdits.problems(menu, List.of("d1"));
        assertEquals(List.of(ProblemKind.TOO_DEEP, ProblemKind.NO_DASHBOARD, ProblemKind.MISSING_DASHBOARD, ProblemKind.EMPTY_GROUP),
                problems.stream().map(MenuEdits.Problem::kind).toList());
        assertEquals("deep", problems.get(0).menuId());
        assertTrue(MenuEdits.problems(MENU, List.of("d1", "d2", "d3", "d4")).isEmpty());
    }
}
