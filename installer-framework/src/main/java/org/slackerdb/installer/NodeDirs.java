package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 选中的一个节点和它上面的目录（{@link InstallerPage#addNodeDirsField} 的一项）：某个服务只装到部分节点、
 * 每个节点用自己的一个或多个目录时使用。
 *
 * <pre>
 * demo:
 *   storage:
 *     - host: 10.0.0.11             # install.nodes 中的主机名
 *       dirs: [/disk1/demo, /disk2/demo]
 *     - host: local
 *       address: 10.0.0.12          # 其他节点访问它的地址；不写时用主机名
 *       dirs: [/data/demo]
 * </pre>
 *
 * <p>{@link #toString()} 只有主机名，与 {@link Node} 相同。</p>
 */
public record NodeDirs(String host, String address, List<String> dirs) {

    private static final Set<String> KEYS = Set.of("host", "address", "dirs");

    public NodeDirs {
        dirs = dirs == null ? List.of() : List.copyOf(dirs);
    }

    /** 选中了、还没有填目录的节点。 */
    public static NodeDirs of(String host) {
        return new NodeDirs(host, null, List.of());
    }

    /** 响应文件里的一项（只有主机名的字符串，或映射）；没有主机名时返回 null。 */
    public static NodeDirs parse(Object item) {
        if (item instanceof NodeDirs n) {
            return n;
        }
        if (item instanceof Map<?, ?> m) {
            String host = text(m.get("host"));
            return host == null ? null : new NodeDirs(host, text(m.get("address")), parseDirs(m.get("dirs")));
        }
        String s = text(item);
        return s == null ? null : of(s);
    }

    /** 目录列表；写成一段文字时每行一个（也可以用逗号分隔）。 */
    public static List<String> parseDirs(Object v) {
        Collection<?> items = v == null ? List.of() : v instanceof Collection<?> c ? c : Arrays.asList(String.valueOf(v).split("[\\r\\n,]+"));
        List<String> out = new ArrayList<>();
        for (Object o : items) {
            String s = text(o);
            if (s != null) {
                out.add(s);
            }
        }
        return out;
    }

    /** 响应文件里的一项有什么问题；没有时为空。 */
    public static List<String> problems(Object item) {
        List<String> out = new ArrayList<>();
        if (item instanceof Map<?, ?> m) {
            if (text(m.get("host")) == null) {
                out.add(I18n.t("node.noHost"));
            }
            for (Object k : m.keySet()) {
                if (!KEYS.contains(String.valueOf(k))) {
                    out.add(I18n.t("nodeDirs.unknownKey", k));
                }
            }
        }
        return out;
    }

    private static String text(Object o) {
        String s = o == null ? "" : String.valueOf(o).strip();
        return s.isEmpty() ? null : s;
    }

    /** 其他节点访问它的地址：没有写时是主机名。 */
    public String addressOrHost() {
        return address != null ? address : host;
    }

    public NodeDirs withAddress(String a) {
        return new NodeDirs(host, a, dirs);
    }

    /** 一行说明。 */
    public String describe() {
        return host + I18n.t("common.paren", String.join(", ", dirs));
    }

    @Override
    public String toString() {
        return host;
    }
}
