package org.slackerdb.dbserver.server;

import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.dbserver.configuration.ServerConfiguration;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * moraine 湖的挂载选项，取自 {@code lake.moraine.*} 参数。只在 {@code ducklake_meta} 为
 * {@code moraine:} 时生效。见 docs/CLUSTER-POC-DESIGN.md「自动维护」。
 *
 * <table>
 *   <caption>参数</caption>
 *   <tr><td>lake.moraine.maintenance</td><td>自动维护总开关，默认 {@code true}</td></tr>
 *   <tr><td>lake.moraine.option.&lt;NAME&gt;</td><td>原样透传为 {@code META_<NAME> <值>}，值是 SQL 字面量</td></tr>
 * </table>
 *
 * <p>配置了任意一个 {@code option.MAINTENANCE_*} 时，内置的默认维护选项整组不用，不与之合并。</p>
 *
 * @param options  拼进 {@code ATTACH} 的选项，如 {@code META_MAINTENANCE_INTERVAL INTERVAL '10 minutes'}
 * @param warnings 启动时要记录的警告
 */
record MoraineLakeOptions(List<String> options, List<String> warnings) {

    static final String PREFIX = "lake.moraine";
    private static final String OPTION_PREFIX = "option.";
    private static final String MAINTENANCE_PREFIX = "MAINTENANCE_";

    /** 总开关为 true 且未自定义任何 {@code MAINTENANCE_*} 时使用的维护选项。 */
    static final Map<String, String> DEFAULT_MAINTENANCE = defaults();

    private static Map<String, String> defaults() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("MAINTENANCE_INTERVAL", "INTERVAL '10 minutes'");
        // 维护进度存在湖里：换主后新主节点接着按间隔执行，而不是从头计时
        m.put("MAINTENANCE_KIND", "'routine'");
        m.put("MAINTENANCE_AFTER_SNAPSHOTS", "20000");
        m.put("MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN", "INTERVAL '1 hour'");
        m.put("MAINTENANCE_FLUSH_INLINED_DATA", "true");
        m.put("MAINTENANCE_MERGE_ADJACENT_FILES", "true");
        m.put("MAINTENANCE_CLEANUP_OLD_FILES_OLDER_THAN", "INTERVAL '1 hour'");
        return java.util.Collections.unmodifiableMap(m);
    }

    static final MoraineLakeOptions NONE = new MoraineLakeOptions(List.of(), List.of());

    /** {@code ducklake_meta}（可带 {@code ducklake:} 前缀）是否指向 moraine。 */
    static boolean isMoraine(String ducklakeMeta) {
        if (ducklakeMeta == null) {
            return false;
        }
        String meta = ducklakeMeta.trim().toLowerCase(Locale.ROOT);
        if (meta.startsWith("ducklake:")) {
            meta = meta.substring("ducklake:".length());
        }
        return meta.startsWith("moraine:");
    }

    /**
     * @param configuration 服务器配置
     * @param metaOptions   {@code ducklake_meta} 查询串里已有的选项（小写、不含 {@code meta_} 前缀），用于查重
     * @param readOnly      只读挂载：moraine 不在只读挂载上维护，因此不加维护选项
     */
    static MoraineLakeOptions from(ServerConfiguration configuration, Set<String> metaOptions, boolean readOnly) {
        Map<String, String> p = configuration.getPluginProperties(PREFIX);
        if (!isMoraine(configuration.getDucklakeMeta())) {
            return p.isEmpty() ? NONE : new MoraineLakeOptions(List.of(),
                    List.of("lake.moraine.* is ignored: ducklake_meta is not a moraine catalog"));
        }
        boolean maintenance = parseSwitch(p.getOrDefault("maintenance", "true"));

        Map<String, String> custom = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : p.entrySet()) {
            String key = e.getKey();
            if (key.equals("maintenance")) {
                continue;
            }
            if (!key.startsWith(OPTION_PREFIX)) {
                throw new ServerException("unknown parameter lake.moraine." + key
                        + "; only lake.moraine.maintenance and lake.moraine.option.<NAME> are supported");
            }
            String name = key.substring(OPTION_PREFIX.length()).toUpperCase(Locale.ROOT);
            if (name.startsWith("META_")) {
                name = name.substring("META_".length());
            }
            if (!name.matches("[A-Z][A-Z0-9_]*")) {
                throw new ServerException("invalid option name in lake.moraine." + key);
            }
            String value = e.getValue() == null ? "" : e.getValue().trim();
            if (value.isEmpty()) {
                throw new ServerException("lake.moraine." + key + " needs a value");
            }
            if (metaOptions.contains(name.toLowerCase(Locale.ROOT))) {
                throw new ServerException("META_" + name + " is set both in lake.moraine." + key
                        + " and in ducklake_meta; keep one");
            }
            if (custom.put(name, value) != null) {
                throw new ServerException("META_" + name + " is set more than once in lake.moraine.option.*");
            }
        }

        boolean customMaintenance = custom.keySet().stream().anyMatch(n -> n.startsWith(MAINTENANCE_PREFIX));
        if (!maintenance && customMaintenance) {
            throw new ServerException("lake.moraine.maintenance=false but lake.moraine.option.MAINTENANCE_* is set; "
                    + "remove one or the other");
        }

        Map<String, String> chosen = new LinkedHashMap<>();
        List<String> warnings = new ArrayList<>();
        if (maintenance && !customMaintenance) {
            chosen.putAll(DEFAULT_MAINTENANCE);
        } else if (customMaintenance && !custom.containsKey("MAINTENANCE_KIND")) {
            warnings.add("lake.moraine.option.MAINTENANCE_KIND is not set: the maintenance timer restarts "
                    + "on every failover");
        }
        chosen.putAll(custom);
        if (readOnly) {
            chosen.keySet().removeIf(n -> n.startsWith(MAINTENANCE_PREFIX));
        }

        List<String> options = new ArrayList<>(chosen.size());
        chosen.forEach((name, value) -> options.add("META_" + name + " " + value));
        return new MoraineLakeOptions(List.copyOf(options), List.copyOf(warnings));
    }

    private static boolean parseSwitch(String value) {
        String v = value.trim();
        if (v.equalsIgnoreCase("true")) {
            return true;
        }
        if (v.equalsIgnoreCase("false")) {
            return false;
        }
        throw new ServerException("lake.moraine.maintenance must be true or false, got " + value);
    }
}
