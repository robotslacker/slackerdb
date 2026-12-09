package org.slackerdb.dbdesk.access.portal;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * 门户（D1 新模型）：多级菜单，每个叶子菜单绑定一个仪表板；可发布到 {@code /p/{publishPath}}。
 *
 * <ul>
 *   <li><b>发布</b> = 配置 {@code publishPath}（全局唯一）；<b>撤销发布</b> = 清空它，原地址立即失效。</li>
 *   <li>菜单节点要么是叶子（有 {@code dashboardId}、无子节点），要么是分组（有子节点、无仪表板）。</li>
 *   <li>不做任何访问控制（内部工具）。</li>
 * </ul>
 *
 * <p>存储格式带 {@code "format": 2}；旧版（单仪表板 + token）门户没有这个标记，读取时忽略。</p>
 */
public record Portal(String id, String name, String title, String publishPath,
                     List<MenuItem> menu, String updatedAt) {

    public static final int FORMAT = 2;

    /** 发布路径：小写字母、数字、连字符，1–63 位，不以连字符开头。 */
    public static final Pattern PUBLISH_PATH = Pattern.compile("[a-z0-9][a-z0-9-]{0,62}");

    /**
     * 菜单节点：分组（{@code group}，可以暂时没有子节点）或页面（叶子，绑定一个仪表板，可以暂未绑定）。
     * 有子节点的一定是分组；分组不能绑定仪表板。
     */
    public record MenuItem(String id, String label, String dashboardId, List<MenuItem> children, boolean group) {
        public MenuItem {
            if (label == null || label.isBlank()) {
                throw new org.slackerdb.dbdesk.i18n.LocalizedException("error.portal.menuLabelRequired");
            }
            id = id == null || id.isBlank() ? "m" + UUID.randomUUID().toString().substring(0, 8) : id.strip();
            label = label.strip();
            dashboardId = dashboardId == null || dashboardId.isBlank() ? null : dashboardId.strip();
            children = children == null ? List.of() : List.copyOf(children);
            group = group || !children.isEmpty();
            if (dashboardId != null && group) {
                throw new org.slackerdb.dbdesk.i18n.LocalizedException("error.portal.menuLeafOrGroup", label);
            }
        }

        /** 有子节点即分组（D1 的写法）。 */
        public MenuItem(String id, String label, String dashboardId, List<MenuItem> children) {
            this(id, label, dashboardId, children, false);
        }

        public static MenuItem leaf(String label, String dashboardId) {
            return new MenuItem(null, label, dashboardId, List.of(), false);
        }

        public static MenuItem group(String label, List<MenuItem> children) {
            return new MenuItem(null, label, null, children, true);
        }

        public boolean isLeaf() {
            return !group;
        }

        public MenuItem withLabel(String newLabel) {
            return new MenuItem(id, newLabel, dashboardId, children, group);
        }

        public MenuItem withDashboard(String newDashboardId) {
            return new MenuItem(id, label, newDashboardId, children, group);
        }

        public MenuItem withChildren(List<MenuItem> newChildren) {
            return new MenuItem(id, label, dashboardId, newChildren, group);
        }
    }

    public Portal {
        if (name == null || name.isBlank()) {
            throw new org.slackerdb.dbdesk.i18n.LocalizedException("error.portal.nameRequired");
        }
        id = id == null ? "" : id.strip();
        name = name.strip();
        title = title == null || title.isBlank() ? name : title.strip();
        publishPath = normalizePath(publishPath);
        menu = menu == null ? List.of() : List.copyOf(menu);
        Set<String> ids = new LinkedHashSet<>();
        for (MenuItem item : flatten(menu)) {
            if (!ids.add(item.id())) {
                throw new org.slackerdb.dbdesk.i18n.LocalizedException("error.portal.menuIdDuplicate", item.id());
            }
        }
        updatedAt = updatedAt == null ? "" : updatedAt;
    }

    public static Portal create(String name, String title, List<MenuItem> menu) {
        return new Portal("", name, title, null, menu, Instant.now().toString());
    }

    /** 规范化并校验发布路径；空表示未发布。 */
    public static String normalizePath(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        String value = path.strip().toLowerCase(Locale.ROOT);
        if (!PUBLISH_PATH.matcher(value).matches()) {
            throw new org.slackerdb.dbdesk.i18n.LocalizedException("error.portal.publishPathInvalid", path);
        }
        return value;
    }

    public boolean published() {
        return publishPath != null;
    }

    public Portal withPublishPath(String path) {
        return new Portal(id, name, title, path, menu, updatedAt);
    }

    public Portal withMenu(List<MenuItem> newMenu) {
        return new Portal(id, name, title, publishPath, newMenu, updatedAt);
    }

    public Portal withNameAndTitle(String newName, String newTitle) {
        return new Portal(id, newName, newTitle, publishPath, menu, updatedAt);
    }

    /** 按 id 找菜单节点（任意层级）。 */
    public Optional<MenuItem> findMenu(String menuId) {
        if (menuId == null) {
            return Optional.empty();
        }
        return flatten(menu).stream().filter(item -> item.id().equals(menuId)).findFirst();
    }

    /** 第一个叶子菜单（打开门户时的默认页）。 */
    public Optional<MenuItem> firstLeaf() {
        return flatten(menu).stream().filter(item -> item.isLeaf() && item.dashboardId() != null).findFirst();
    }

    /** 所有叶子菜单（深度优先）。 */
    public List<MenuItem> leaves() {
        return flatten(menu).stream().filter(MenuItem::isLeaf).toList();
    }

    /** 全部节点（深度优先）。 */
    public static List<MenuItem> flatten(List<MenuItem> items) {
        List<MenuItem> all = new ArrayList<>();
        for (MenuItem item : items) {
            all.add(item);
            all.addAll(flatten(item.children()));
        }
        return all;
    }

    // ------------------------------------------------------------ 存储映射

    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        if (!id.isBlank()) {
            map.put("id", id);
        }
        map.put("format", FORMAT);
        map.put("name", name);
        map.put("title", title);
        map.put("publishPath", publishPath);
        map.put("menu", menu.stream().map(Portal::menuToMap).toList());
        map.put("updatedAt", updatedAt);
        return map;
    }

    private static Map<String, Object> menuToMap(MenuItem item) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", item.id());
        map.put("label", item.label());
        if (item.dashboardId() != null) {
            map.put("dashboardId", item.dashboardId());
        }
        if (item.group()) {
            // 空分组也写 children: []，读回来仍是分组
            map.put("children", item.children().stream().map(Portal::menuToMap).toList());
        }
        return map;
    }

    public static Portal fromMap(Map<String, Object> map) {
        return new Portal(text(map.get("id")), text(map.get("name")), text(map.get("title")),
                map.get("publishPath") == null ? null : text(map.get("publishPath")),
                menuFrom(map.get("menu")), text(map.get("updatedAt")));
    }

    private static List<MenuItem> menuFrom(Object value) {
        List<MenuItem> items = new ArrayList<>();
        if (value instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> node) {
                    items.add(new MenuItem(text(node.get("id")), text(node.get("label")),
                            node.get("dashboardId") == null ? null : text(node.get("dashboardId")),
                            menuFrom(node.get("children")), node.get("children") instanceof List<?>));
                }
            }
        }
        return items;
    }

    public static boolean isCurrentFormat(Map<String, Object> map) {
        return map.get("format") instanceof Number number && number.intValue() == FORMAT;
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
