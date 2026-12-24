package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.target.TargetConnector;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一个要安装的节点及它自己的设置（{@link NodesPage}、{@link InstallerPage#addNodesField} 的一项）。
 *
 * <pre>
 * install:
 *   nodes:
 *     - local                       # 只写名字：运行安装程序的这台机器
 *     - host: 10.0.0.11             # 主机名或 IP
 *       os: linux                   # linux | windows；写了就核对，不写按连接后识别的
 *       port: 22
 *       user: slacker
 *       password: ${env:NODE_PW}    # 或 keyFile，可以带 keyPassphrase
 *       keyFile: ~/.ssh/id_ed25519
 *       dir: /opt/demo              # 程序目录；不写用 install.dir
 * </pre>
 *
 * <p>没有写的项为 null；值可以是 {@code ${env:变量名}}，这里是原样，没有展开。
 * {@link #toString()} 只有主机名，所以节点列表转成文字时不会带出口令。</p>
 */
public record Node(String host, String os, Integer port, String user, String password, String keyFile,
                   String keyPassphrase, String dir) {

    public static final String LINUX = "linux";
    public static final String WINDOWS = "windows";
    private static final Set<String> KEYS = Set.of("host", "os", "port", "user", "password", "keyFile", "keyPassphrase", "dir");

    /** 只有名字的节点。 */
    public static Node of(String host) {
        return new Node(host.strip(), null, null, null, null, null, null, null);
    }

    /** 响应文件里的一项（字符串或映射）；没有主机名时返回 null。 */
    public static Node parse(Object item) {
        if (item instanceof Node n) {
            return n;
        }
        if (item instanceof Map<?, ?> m) {
            String host = text(m.get("host"));
            if (host == null) {
                return null;
            }
            String os = text(m.get("os"));
            return new Node(host, os == null ? null : os.toLowerCase(java.util.Locale.ROOT), port(m.get("port")), text(m.get("user")),
                    text(m.get("password")), text(m.get("keyFile")), text(m.get("keyPassphrase")), text(m.get("dir")));
        }
        String s = text(item);
        return s == null ? null : of(s);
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
                    out.add(I18n.t("node.unknownKey", k));
                }
            }
            String port = text(m.get("port"));
            if (port != null && port(port) == null) {
                out.add(I18n.t("node.badPort", port));
            }
            String os = text(m.get("os"));
            if (os != null && !os.equalsIgnoreCase(LINUX) && !os.equalsIgnoreCase(WINDOWS)) {
                out.add(I18n.t("node.badOs", os));
            }
        } else if (item instanceof java.util.Collection<?>) {
            out.add(I18n.t("node.noHost"));
        }
        return out;
    }

    private static String text(Object o) {
        String s = o == null ? "" : String.valueOf(o).strip();
        return s.isEmpty() ? null : s;
    }

    private static Integer port(Object o) {
        try {
            int p = Integer.parseInt(String.valueOf(o).strip());
            return p > 0 && p < 65536 ? p : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 运行安装程序的这台机器。 */
    public boolean isLocal() {
        return TargetConnector.LOCAL.equals(host);
    }

    public boolean isWindows() {
        return WINDOWS.equals(os);
    }

    /** 除主机名外还有自己的设置。 */
    public boolean hasSettings() {
        return !equals(of(host));
    }

    /** 没有写的项用 {@code d} 的（主机名和操作系统除外）；登录设置对本机没有意义。 */
    public Node orElse(Node d) {
        String dd = dir != null ? dir : d.dir;
        if (isLocal()) {
            return new Node(host, os, null, null, null, null, null, dd);
        }
        return new Node(host, os, port != null ? port : d.port, user != null ? user : d.user,
                password != null ? password : d.password, keyFile != null ? keyFile : d.keyFile,
                keyPassphrase != null ? keyPassphrase : d.keyPassphrase, dd);
    }

    /** 一行说明，不含口令。 */
    public String describe() {
        List<String> parts = new ArrayList<>();
        if (os != null) {
            parts.add(I18n.t("node.os." + (isWindows() ? WINDOWS : LINUX)));
        }
        if (user != null) {
            parts.add(user + (port != null && port != 22 ? ":" + port : ""));
        }
        if (dir != null) {
            parts.add(dir);
        }
        return parts.isEmpty() ? host : host + I18n.t("common.paren", String.join(", ", parts));
    }

    @Override
    public String toString() {
        return host;
    }
}
