package org.slackerdb.dbdesk.access.dashboard;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 每种组件"有哪些字段映射角色、哪些可选项"的声明。设计器的配置表单按它生成，
 * 加组件类型/选项时改这里与前端 {@code desk/widgets.ts}，界面代码不用动。
 *
 * <p>键名必须与 {@code widgets.ts} 读取的 {@code mapping.*} / {@code options.*} 完全一致
 * （约定见 docs/DBDESK-WIDGET-DATA-GUIDE.md 第 3 章）；类型清单由 {@code WidgetSchemaTest} 与 {@code types.ts} 对照。</p>
 *
 * <p>文案键：{@code widget.type.<type>}、{@code widget.role.<key>}、{@code widget.option.<key>}、
 * 选项取值 {@code widget.choice.<key>.<value>}。</p>
 */
public final class WidgetSchema {

    /** 字段映射角色。{@code multi}：可选多个字段（y、表格列）；{@code numeric}：提示应选数值列。 */
    public record Role(String key, boolean required, boolean multi, boolean numeric) {
    }

    public enum OptionKind { BOOLEAN, CHOICE, INTEGER, TEXT, FORMAT }

    /** 组件可选项。{@code choices} 只对 CHOICE 有意义，空串表示"不设置"。 */
    public record Option(String key, OptionKind kind, Object defaultValue, List<String> choices) {
        static Option bool(String key, boolean defaultValue) {
            return new Option(key, OptionKind.BOOLEAN, defaultValue, List.of());
        }

        static Option choice(String key, String defaultValue, String... choices) {
            return new Option(key, OptionKind.CHOICE, defaultValue, List.of(choices));
        }

        static Option integer(String key, Integer defaultValue) {
            return new Option(key, OptionKind.INTEGER, defaultValue, List.of());
        }

        static Option text(String key) {
            return new Option(key, OptionKind.TEXT, null, List.of());
        }

        static Option format(String key) {
            return new Option(key, OptionKind.FORMAT, null, List.of());
        }
    }

    /**
     * 一种组件。{@code needsSource}：filter 可以没有数据源；{@code chart}：生成 ECharts option
     * （可用 optionOverride）；{@code defaultW/H}：拖入时的尺寸。
     */
    public record Type(String type, boolean needsSource, boolean chart, int defaultW, int defaultH,
                       List<Role> roles, List<Option> options) {
        public Optional<Role> role(String key) {
            return roles.stream().filter(r -> r.key().equals(key)).findFirst();
        }

        public Optional<Option> option(String key) {
            return options.stream().filter(o -> o.key().equals(key)).findFirst();
        }
    }

    public static final List<String> AGGREGATES = List.of("sum", "avg", "count", "min", "max", "first", "none");
    public static final List<Integer> REFRESH_PRESETS = List.of(0, 10, 30, 60, 300, 600);

    private static final Option MAX_ROWS = Option.integer("maxRows", 50_000);

    private static final Map<String, Type> TYPES = new LinkedHashMap<>();

    static {
        String[] agg = AGGREGATES.toArray(String[]::new);
        Role x = new Role("x", true, false, false);
        Role y = new Role("y", true, true, true);
        Role series = new Role("series", false, false, false);
        register(new Type("bar", true, true, 6, 4, List.of(x, y, series), List.of(
                Option.choice("aggregate", "sum", agg), Option.bool("stack", false), Option.bool("labels", false),
                Option.bool("horizontal", false), Option.choice("sort", "", "", "asc", "desc", "x"), MAX_ROWS)));
        register(new Type("line", true, true, 6, 4, List.of(x, y, series), List.of(
                Option.choice("aggregate", "sum", agg), Option.bool("stack", false), Option.bool("labels", false),
                Option.bool("smooth", false), Option.bool("area", false), Option.bool("connectNulls", false),
                Option.choice("sort", "", "", "asc", "desc", "x"), MAX_ROWS)));
        register(new Type("pie", true, true, 4, 4, List.of(
                new Role("name", true, false, false), new Role("value", true, false, true)), List.of(
                Option.choice("aggregate", "sum", agg), Option.bool("donut", false), Option.bool("labels", true),
                Option.bool("percent", false), Option.integer("top", 0), Option.text("otherLabel"), MAX_ROWS)));
        register(new Type("scatter", true, true, 6, 4, List.of(
                new Role("x", true, false, false), new Role("y", true, false, true),
                new Role("size", false, false, true), series), List.of(
                Option.integer("minSymbol", 6), Option.integer("maxSymbol", 36), MAX_ROWS)));
        register(new Type("kpi", true, false, 3, 2, List.of(
                new Role("value", true, false, true), new Role("compare", false, false, true),
                new Role("label", false, false, false)), List.of(
                Option.choice("aggregate", "first", agg), Option.format("format"), Option.bool("invertColors", false))));
        register(new Type("table", true, false, 6, 5, List.of(
                new Role("columns", false, true, false)), List.of(Option.integer("pageSize", 20), MAX_ROWS)));
        register(new Type("filter", false, false, 3, 2, List.of(
                new Role("field", true, false, false)), List.of(
                Option.choice("control", "select", "select", "multi", "text", "date-range"),
                Option.bool("sortChoices", true), Option.integer("maxChoices", 1000))));
        // 树：父子表（id/parent/name/value）或路径（path/value）二选一，设计器按"数据形态"切换显示
        register(new Type("tree", true, true, 6, 5, List.of(
                new Role("id", false, false, false), new Role("parent", false, false, false),
                new Role("name", false, false, false), new Role("path", false, false, false),
                new Role("value", false, false, true)), List.of(
                Option.choice("style", "tree", "tree", "treemap"), Option.choice("orient", "LR", "LR", "TB"),
                Option.integer("depth", 2), Option.text("separator"), Option.text("rootLabel"), MAX_ROWS)));
        register(new Type("custom", true, true, 6, 4, List.of(), List.of(MAX_ROWS)));
    }

    /** 树图两种数据形态各自用到的角色。 */
    public static final List<String> TREE_PARENT_ROLES = List.of("id", "parent", "name", "value");
    public static final List<String> TREE_PATH_ROLES = List.of("path", "value");

    private WidgetSchema() {
    }

    private static void register(Type type) {
        TYPES.put(type.type(), type);
    }

    public static List<String> types() {
        return List.copyOf(TYPES.keySet());
    }

    public static Optional<Type> of(String type) {
        return Optional.ofNullable(TYPES.get(type));
    }

    public static Type require(String type) {
        return of(type).orElseThrow(() ->
                new org.slackerdb.dbdesk.i18n.LocalizedException("error.dashboard.unknownWidgetType", type));
    }
}
