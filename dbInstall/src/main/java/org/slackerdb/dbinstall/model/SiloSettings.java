package org.slackerdb.dbinstall.model;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.installer.NodeDirs;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * 由安装程序部署的 silo（<a href="https://github.com/pgsty/silo">pgsty/silo</a>，MinIO 的分支，兼容 S3）：
 * 响应文件 {@code shared.storage.type: silo} 和 {@code shared.storage.silo} 段。
 *
 * <p>选中的全部节点组成一个 silo 集群，端口相同，每个节点用自己的一个或多个目录。启动参数（各节点必须完全一样）：</p>
 * <ul>
 *   <li>一个节点：直接列出目录；</li>
 *   <li>多个节点：每个目录写成 {@code http://<地址>:<端口><目录>}。</li>
 * </ul>
 *
 * @param nodes       silo 节点及目录
 * @param port        S3 端口
 * @param consolePort 控制台端口
 */
public record SiloSettings(List<NodeDirs> nodes, int port, int consolePort) {

    public static final String TYPE = "silo";
    public static final String SERVICE = "slackerdb-silo";
    public static final String DEFAULT_ACCESS_KEY = "admin";
    /** 众所周知的缺省值：沿用它安装时要用户确认。 */
    public static final String DEFAULT_SECRET_KEY = "12345678";
    public static final int DEFAULT_PORT = 9000;
    public static final int DEFAULT_CONSOLE_PORT = 9001;
    /** silo 的一个纠删码组最多 16 个目录。 */
    private static final int MAX_SET = 16;

    /** 没有选择部署 silo 时为 null。 */
    public static SiloSettings fromVars(Function<String, String> v, Function<String, List<NodeDirs>> dirs) {
        if (!TYPE.equals(v.apply(Keys.STORAGE_TYPE))) {
            return null;
        }
        return new SiloSettings(dirs.apply(Keys.SILO_NODES), port(v.apply(Keys.SILO_PORT), DEFAULT_PORT),
                port(v.apply(Keys.SILO_CONSOLE_PORT), DEFAULT_CONSOLE_PORT));
    }

    private static int port(String s, int d) {
        try {
            return s == null ? d : Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return d;
        }
    }

    public List<String> hosts() {
        return nodes.stream().map(NodeDirs::host).toList();
    }

    /** 某个节点上的目录；这个节点不装 silo 时为空。 */
    public List<String> dirsOf(String node) {
        return nodes.stream().filter(n -> n.host().equals(node)).findFirst().map(NodeDirs::dirs).orElse(List.of());
    }

    public boolean runsOn(String node) {
        return hosts().contains(node);
    }

    /**
     * 某个节点上的数据库访问 silo 的地址：有 silo 的节点用自己的，其他节点固定用其中一个
     * （按节点名分配，增删节点时已有节点的地址不变）。
     */
    public String endpoint(String node) {
        NodeDirs n = nodes.stream().filter(x -> x.host().equals(node)).findFirst()
                .orElseGet(() -> nodes.get(Math.floorMod(node.hashCode(), nodes.size())));
        return url(n);
    }

    private String url(NodeDirs n) {
        return url(n.addressOrHost(), port);
    }

    /** 某个 silo 节点自己的控制台；这个节点不装 silo 时为 null。每个 silo 节点都有控制台，看到的是同一个集群。 */
    public String consoleUrl(String node) {
        return addressOf(node) == null ? null : url(addressOf(node), consolePort);
    }

    /** 其他节点访问这个 silo 节点用的地址；这个节点不装 silo 时为 null。 */
    public String addressOf(String node) {
        return nodes.stream().filter(n -> n.host().equals(node)).findFirst().map(NodeDirs::addressOrHost).orElse(null);
    }

    public static String url(String address, int port) {
        return "http://" + bracket(address) + ":" + port;
    }

    private static String bracket(String address) {
        return address.contains(":") && !address.startsWith("[") ? "[" + address + "]" : address;
    }

    /** {@code silo server} 的目录参数；全部 silo 节点相同。 */
    public List<String> volumes() {
        List<String> out = new ArrayList<>();
        for (NodeDirs n : nodes) {
            for (String d : n.dirs()) {
                String p = d.trim().replace('\\', '/');
                while (p.length() > 1 && p.endsWith("/")) {
                    p = p.substring(0, p.length() - 1);
                }
                out.add(nodes.size() == 1 ? p : url(n) + (p.startsWith("/") ? "" : "/") + p);
            }
        }
        return out;
    }

    public int dirCount() {
        return nodes.stream().mapToInt(n -> n.dirs().size()).sum();
    }

    /** silo 把全部目录平均分成若干组，每组 2 到 16 个（只有一个目录时不分组）；分不了时返回 0。 */
    static int setSize(int dirs) {
        for (int s = MAX_SET; s > 1; s--) {
            if (dirs % s == 0) {
                return s;
            }
        }
        return dirs == 1 ? 1 : 0;
    }

    public boolean validDirCount() {
        return setSize(dirCount()) > 0;
    }

    /** 一组里最多可以有几个目录不可用而仍能写入（silo 的缺省校验块数）。 */
    static int writeTolerance(int setSize) {
        int parity = setSize >= 8 ? 4 : setSize >= 6 ? 3 : setSize >= 4 ? 2 : setSize >= 2 ? 1 : 0;
        return setSize - parity == parity ? parity - 1 : parity;
    }

    /** 停掉其中一个就会使整个 silo 不能写入的节点。 */
    public List<String> criticalNodes() {
        int set = setSize(dirCount());
        if (set == 0) {
            return List.of();
        }
        int sets = dirCount() / set;
        return nodes.stream().filter(n -> Math.ceilDiv(n.dirs().size(), sets) > writeTolerance(set)).map(NodeDirs::host).toList();
    }

    /** 记录在节点上的布局：silo 不支持改变已有集群的节点和目录，重复安装时据此核对。 */
    public String layout() {
        return "port=" + port + "\nvolumes=" + String.join(" ", volumes()) + "\n";
    }
}
