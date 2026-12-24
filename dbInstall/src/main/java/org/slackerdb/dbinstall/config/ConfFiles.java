package org.slackerdb.dbinstall.config;

import org.slackerdb.dbinstall.DbType;
import org.slackerdb.dbinstall.model.Instance;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.SharedSettings;
import org.slackerdb.installer.Messages;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 由 {@link Instance} 生成一个实例的 dbserver.conf / dbproxy.conf。
 *
 * <p>服务统一以前台方式运行（{@code daemon=false}，D15），由 systemd / WinSW 托管；日志写到
 * {@code logs/<db>/}；离线扩展从 {@code <installDir>/extensions} 加载。</p>
 */
public final class ConfFiles {

    private ConfFiles() {
    }

    /** dbserver.conf 的键值（顺序即写出顺序）。 */
    public static Map<String, String> serverEntries(Instance i, NodeLayout l, SharedSettings shared) {
        Map<String, String> m = new LinkedHashMap<>();
        String dataDir = l.nativePath(i.dataDir());
        m.put("data", i.name());
        switch (i.type()) {
            case STANDALONE -> {
                m.put("data_dir", dataDir);
                m.put("ducklake_meta", "");
                m.put("ducklake_path", "");
            }
            case STANDALONE_LAKE -> {
                m.put("data_dir", ":ducklake:");
                m.put("ducklake_meta", join(dataDir, i.name() + ".ducklake", l));
                m.put("ducklake_path", join(dataDir, i.name() + "_lake", l) + sep(dataDir, l));
            }
            case CLUSTER_LAKE -> {
                m.put("data_dir", ":ducklake:");
                m.put("ducklake_meta", shared.ducklakeMeta(i.name(), i.restPort()));
                m.put("ducklake_path", shared.ducklakePath(i.name()));
                if (i.metadataSchema() != null) {
                    // 共用一个元数据库的各个库各用一个 schema（dbserver 的系统 lake 随之用 slackerdb_sys_<schema>）
                    m.put("ducklake_metadata_schema", i.metadataSchema());
                }
            }
        }
        m.put("extension_dir", l.extensionsDir());
        m.put("daemon", "false");
        m.put("log", "CONSOLE," + join(l.logDir(i.name()), "dbserver.log", l));
        m.put("port", Integer.toString(i.port()));
        m.put("port_x", Integer.toString(i.portX()));
        m.put("bind", "0.0.0.0");
        m.put("advertise_address", i.proxyEnabled() ? i.discovery() : "");
        m.put("memory_limit", i.memoryLimit() == null ? "" : i.memoryLimit());
        m.putAll(i.params());
        return m;
    }

    /** dbproxy.conf 的键值。代理通过组播（listener_address）发现同一个库在各节点上的 dbserver。 */
    public static Map<String, String> proxyEntries(Instance i, NodeLayout l) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("log", "CONSOLE," + join(l.logDir(i.name()), "dbproxy.log", l));
        m.put("daemon", "false");
        m.put("port", Integer.toString(i.proxyPort()));
        m.put("port_x", Integer.toString(i.proxyPortX()));
        m.put("bind", "0.0.0.0");
        m.put("listener_address", i.discovery() == null ? "" : i.discovery());
        return m;
    }

    public static String render(String headerKey, String db, Map<String, String> entries) {
        StringBuilder sb = new StringBuilder();
        for (String line : Messages.get(headerKey, db).split("\n")) {
            sb.append("# ").append(line).append('\n');
        }
        entries.forEach((k, v) -> sb.append(k).append('=').append(v == null ? "" : v).append('\n'));
        return sb.toString();
    }

    public static String serverConf(Instance i, NodeLayout l, SharedSettings shared) {
        return render("conf.server.header", i.name(), serverEntries(i, l, shared));
    }

    public static String proxyConf(Instance i, NodeLayout l) {
        return render("conf.proxy.header", i.name(), proxyEntries(i, l));
    }

    /** 数据库类型需要本地数据目录。 */
    public static boolean needsDataDir(DbType t) {
        return t.isSingleNode();
    }

    static String join(String dir, String name, NodeLayout l) {
        if (dir == null) {
            return name;
        }
        return dir.endsWith("/") || dir.endsWith("\\") ? dir + name : dir + sep(dir, l) + name;
    }

    /** {@code dir} 下的分隔符：Windows 节点上的 Windows 路径用 {@code \}，其余用 {@code /}。 */
    private static String sep(String dir, NodeLayout l) {
        return l.windows() && NodeLayout.isWindowsPath(dir) ? "\\" : "/";
    }
}
