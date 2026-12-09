package org.slackerdb.dbdesk.access.portal;

import org.slackerdb.dbdesk.access.portal.Portal.MenuItem;
import org.slackerdb.dbdesk.i18n.LocalizedException;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 门户菜单树的编辑规则（D6，纯函数）：每个操作返回一棵新的菜单树，原树不变；不合法的操作抛
 * {@link LocalizedException}，界面就地提示、菜单不变。设计器（{@code ui/PortalsView}）只负责把
 * 按钮与拖放翻译成这些调用。
 */
public final class MenuEdits {

    /** 相对目标节点放到哪里：前面、后面、作为它的最后一个子节点（目标须是分组）。 */
    public enum Position { BEFORE, AFTER, INSIDE }

    /** 界面建议的最大层级；更深仍可保存与发布，只提示。 */
    public static final int SUGGESTED_DEPTH = 3;

    /** 菜单检查结果的种类，界面按种类给出文案。 */
    public enum ProblemKind { NO_DASHBOARD, MISSING_DASHBOARD, EMPTY_GROUP, TOO_DEEP }

    public record Problem(ProblemKind kind, String menuId, String label) {
    }

    private MenuEdits() {
    }

    /** 第一个未用的 {@code mN}。 */
    public static String nextId(List<MenuItem> menu) {
        Set<String> used = new HashSet<>();
        Portal.flatten(menu).forEach(item -> used.add(item.id()));
        int n = 1;
        while (used.contains("m" + n)) {
            n++;
        }
        return "m" + n;
    }

    public static Optional<MenuItem> find(List<MenuItem> menu, String id) {
        return Portal.flatten(menu).stream().filter(item -> item.id().equals(id)).findFirst();
    }

    /** id 的父节点；顶层返回空。 */
    public static Optional<MenuItem> parentOf(List<MenuItem> menu, String id) {
        return Portal.flatten(menu).stream()
                .filter(item -> item.children().stream().anyMatch(child -> child.id().equals(id))).findFirst();
    }

    /** 节点所在层级（顶层为 1），找不到为 0。 */
    public static int depthOf(List<MenuItem> menu, String id) {
        return depthOf(menu, id, 1);
    }

    private static int depthOf(List<MenuItem> items, String id, int level) {
        for (MenuItem item : items) {
            if (item.id().equals(id)) {
                return level;
            }
            int inner = depthOf(item.children(), id, level + 1);
            if (inner > 0) {
                return inner;
            }
        }
        return 0;
    }

    /** 整棵树的层数。 */
    public static int depth(List<MenuItem> menu) {
        int max = 0;
        for (MenuItem item : menu) {
            max = Math.max(max, 1 + depth(item.children()));
        }
        return max;
    }

    /**
     * 新增节点：相对 {@code targetId} 按 {@code position} 放置；{@code targetId} 为 null 时追加到顶层末尾。
     */
    public static List<MenuItem> insert(List<MenuItem> menu, MenuItem item, String targetId, Position position) {
        if (find(menu, item.id()).isPresent()) {
            throw new LocalizedException("error.portal.menuIdDuplicate", item.id());
        }
        if (targetId == null) {
            List<MenuItem> copy = new ArrayList<>(menu);
            copy.add(item);
            return List.copyOf(copy);
        }
        MenuItem target = require(menu, targetId);
        if (position == Position.INSIDE && !target.group()) {
            throw new LocalizedException("error.portal.menuNotGroup", target.label());
        }
        return place(menu, item, targetId, position);
    }

    /**
     * 设计器里的"添加"：选中分组时加到分组末尾，选中页面时加到它后面，没有选中时加到顶层末尾。
     */
    public static List<MenuItem> add(List<MenuItem> menu, MenuItem item, String selectedId) {
        if (selectedId == null || find(menu, selectedId).isEmpty()) {
            return insert(menu, item, null, Position.AFTER);
        }
        MenuItem selected = require(menu, selectedId);
        return insert(menu, item, selectedId, selected.group() ? Position.INSIDE : Position.AFTER);
    }

    public static List<MenuItem> remove(List<MenuItem> menu, String id) {
        require(menu, id);
        return removeFrom(menu, id);
    }

    public static List<MenuItem> rename(List<MenuItem> menu, String id, String label) {
        if (label == null || label.isBlank()) {
            throw new LocalizedException("error.portal.menuLabelRequired");
        }
        require(menu, id);
        return map(menu, id, item -> item.withLabel(label));
    }

    /** 页面绑定仪表板（null 解除绑定）；分组不能绑定。 */
    public static List<MenuItem> setDashboard(List<MenuItem> menu, String id, String dashboardId) {
        MenuItem item = require(menu, id);
        if (item.group()) {
            throw new LocalizedException("error.portal.menuLeafOrGroup", item.label());
        }
        return map(menu, id, node -> node.withDashboard(dashboardId));
    }

    /** 拖放：把 id（连同子孙）移到 target 的前面、后面或里面。不能移到自己的子孙里。 */
    public static List<MenuItem> move(List<MenuItem> menu, String id, String targetId, Position position) {
        MenuItem moving = require(menu, id);
        MenuItem target = require(menu, targetId);
        if (id.equals(targetId)) {
            return menu;
        }
        if (Portal.flatten(moving.children()).stream().anyMatch(child -> child.id().equals(targetId))) {
            throw new LocalizedException("error.portal.menuMoveIntoSelf", moving.label());
        }
        if (position == Position.INSIDE && !target.group()) {
            throw new LocalizedException("error.portal.menuNotGroup", target.label());
        }
        return place(removeFrom(menu, id), moving, targetId, position);
    }

    /** 同级上移一位；已在最前不变。 */
    public static List<MenuItem> moveUp(List<MenuItem> menu, String id) {
        List<MenuItem> siblings = siblings(menu, id);
        int index = indexOf(siblings, id);
        return index <= 0 ? menu : move(menu, id, siblings.get(index - 1).id(), Position.BEFORE);
    }

    /** 同级下移一位；已在最后不变。 */
    public static List<MenuItem> moveDown(List<MenuItem> menu, String id) {
        List<MenuItem> siblings = siblings(menu, id);
        int index = indexOf(siblings, id);
        return index < 0 || index >= siblings.size() - 1 ? menu : move(menu, id, siblings.get(index + 1).id(), Position.AFTER);
    }

    /** 降一级：成为前一个同级分组的最后一个子节点；前一个不是分组（或没有前一个）时不变。 */
    public static List<MenuItem> indent(List<MenuItem> menu, String id) {
        List<MenuItem> siblings = siblings(menu, id);
        int index = indexOf(siblings, id);
        if (index <= 0 || !siblings.get(index - 1).group()) {
            return menu;
        }
        return move(menu, id, siblings.get(index - 1).id(), Position.INSIDE);
    }

    /** 升一级：移到父分组的后面；已在顶层不变。 */
    public static List<MenuItem> outdent(List<MenuItem> menu, String id) {
        return parentOf(menu, id).map(parent -> move(menu, id, parent.id(), Position.AFTER)).orElse(menu);
    }

    /** 检查菜单：未绑定仪表板的页面、绑定的仪表板不存在、空分组、超过建议层级。都不阻止保存与发布。 */
    public static List<Problem> problems(List<MenuItem> menu, Collection<String> knownDashboards) {
        List<Problem> problems = new ArrayList<>();
        collect(menu, knownDashboards, 1, problems);
        return problems;
    }

    private static void collect(List<MenuItem> items, Collection<String> known, int level, List<Problem> problems) {
        for (MenuItem item : items) {
            if (level > SUGGESTED_DEPTH) {
                problems.add(new Problem(ProblemKind.TOO_DEEP, item.id(), item.label()));
            }
            if (item.group()) {
                if (item.children().isEmpty()) {
                    problems.add(new Problem(ProblemKind.EMPTY_GROUP, item.id(), item.label()));
                }
                collect(item.children(), known, level + 1, problems);
            } else if (item.dashboardId() == null) {
                problems.add(new Problem(ProblemKind.NO_DASHBOARD, item.id(), item.label()));
            } else if (!known.contains(item.dashboardId())) {
                problems.add(new Problem(ProblemKind.MISSING_DASHBOARD, item.id(), item.label()));
            }
        }
    }

    // ------------------------------------------------------------ 内部

    private static MenuItem require(List<MenuItem> menu, String id) {
        return find(menu, id).orElseThrow(() -> new LocalizedException("error.portal.menuNotFound", id));
    }

    private static List<MenuItem> siblings(List<MenuItem> menu, String id) {
        require(menu, id);
        return parentOf(menu, id).map(MenuItem::children).orElse(menu);
    }

    private static int indexOf(List<MenuItem> items, String id) {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).id().equals(id)) {
                return i;
            }
        }
        return -1;
    }

    private static List<MenuItem> removeFrom(List<MenuItem> items, String id) {
        List<MenuItem> result = new ArrayList<>();
        for (MenuItem item : items) {
            if (item.id().equals(id)) {
                continue;
            }
            result.add(item.group() ? item.withChildren(removeFrom(item.children(), id)) : item);
        }
        return List.copyOf(result);
    }

    private static List<MenuItem> place(List<MenuItem> items, MenuItem node, String targetId, Position position) {
        List<MenuItem> result = new ArrayList<>();
        for (MenuItem item : items) {
            if (item.id().equals(targetId)) {
                switch (position) {
                    case BEFORE -> {
                        result.add(node);
                        result.add(item);
                    }
                    case AFTER -> {
                        result.add(item);
                        result.add(node);
                    }
                    case INSIDE -> {
                        List<MenuItem> children = new ArrayList<>(item.children());
                        children.add(node);
                        result.add(item.withChildren(children));
                    }
                }
            } else {
                result.add(item.group() ? item.withChildren(place(item.children(), node, targetId, position)) : item);
            }
        }
        return List.copyOf(result);
    }

    private static List<MenuItem> map(List<MenuItem> items, String id, java.util.function.UnaryOperator<MenuItem> change) {
        List<MenuItem> result = new ArrayList<>();
        for (MenuItem item : items) {
            MenuItem next = item.id().equals(id) ? change.apply(item) : item;
            result.add(next.group() ? next.withChildren(map(next.children(), id, change)) : next);
        }
        return List.copyOf(result);
    }
}
