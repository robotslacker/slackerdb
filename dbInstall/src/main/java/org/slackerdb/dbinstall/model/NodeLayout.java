package org.slackerdb.dbinstall.model;

/**
 * 节点上安装目录内的固定布局（设计文档 4.3）：
 *
 * <pre>
 * &lt;installDir&gt;/
 * ├── jdk/  jlib/  bin/  extensions/  conf/
 * ├── node/dbdesk.env, node/dbdesk-profiles.json      节点级服务（dbdesk）
 * ├── silo/silo, node/silo.conf                       部署 silo 的节点
 * ├── databases/&lt;db&gt;/                                每个数据库实例一个目录
 * │       instance.yaml  dbserver.conf  dbproxy.conf
 * ├── databases/.dropped/&lt;db&gt;-&lt;时间戳&gt;/               删除的实例（配置保留）
 * └── logs/desk/  logs/&lt;db&gt;/
 * </pre>
 *
 * @param installDir 安装目录（节点上的绝对路径）
 * @param windows    节点是 Windows（决定路径分隔符和可执行文件后缀）
 */
public record NodeLayout(String installDir, boolean windows) {

    public static final String DATABASES = "databases";
    public static final String DROPPED = ".dropped";
    public static final String INSTANCE_FILE = "instance.yaml";

    /** 安装目录下的路径。 */
    public String path(String relative) {
        String base = nativePath(installDir == null ? "" : installDir.trim());
        while (base.endsWith("/") || base.endsWith("\\")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + separator() + (backslash() ? relative.replace('/', '\\') : relative.replace('\\', '/'));
    }

    /**
     * 把节点上的路径统一成节点的分隔符：Linux 一律用 {@code /}；Windows 只有盘符或 UNC 路径才换成 {@code \}
     * （框架把路径统一成 {@code /}，换回来避免生成 {@code C:/a\b} 这种混合路径）。
     * Windows 节点上的 {@code /xxx} 不是 Windows 路径（只出现在本机模拟 Windows 的测试里），保持原样——
     * 否则 {@code /tmp/x} 会变成 {@code \tmp\x}，在 POSIX 文件系统上成了当前目录下名字带反斜杠的文件。
     */
    public String nativePath(String p) {
        if (p == null) {
            return null;
        }
        if (!windows) {
            return p.replace('\\', '/');
        }
        return isWindowsPath(p) ? p.replace('/', '\\') : p;
    }

    /** 安装目录下路径用的分隔符。 */
    public String separator() {
        return backslash() ? "\\" : "/";
    }

    private boolean backslash() {
        return windows && isWindowsPath(installDir == null ? "" : installDir.trim());
    }

    /** 盘符路径（{@code C:...}）或 UNC 路径（{@code \\server\share}、{@code //server/share}）。 */
    public static boolean isWindowsPath(String p) {
        return (p.length() >= 2 && Character.isLetter(p.charAt(0)) && p.charAt(1) == ':')
                || p.startsWith("\\\\") || p.startsWith("//");
    }

    public String databasesDir() {
        return path(DATABASES);
    }

    public String instanceDir(String db) {
        return path(DATABASES + "/" + db);
    }

    public String instanceFile(String db) {
        return path(DATABASES + "/" + db + "/" + INSTANCE_FILE);
    }

    public String serverConf(String db) {
        return path(DATABASES + "/" + db + "/dbserver.conf");
    }

    public String proxyConf(String db) {
        return path(DATABASES + "/" + db + "/dbproxy.conf");
    }

    public String logDir(String name) {
        return path("logs/" + name);
    }

    public String extensionsDir() {
        return path("extensions");
    }

    public String java() {
        return path(windows ? "jdk/bin/java.exe" : "jdk/bin/java");
    }

    /** silo 的可执行文件（只在部署 silo 的节点上）。 */
    public String silo() {
        return path(windows ? "silo/silo.exe" : "silo/silo");
    }

    /** silo 的端口和目录布局；存在就表示这个节点上部署了 silo。 */
    public String siloLayout() {
        return path("node/silo.conf");
    }

    public String siloCerts() {
        return path("node/silo-certs");
    }

    public String jlib() {
        return path("jlib");
    }

    public String deskEnv() {
        return path("node/dbdesk.env");
    }

    public String deskProfiles() {
        return path("node/dbdesk-profiles.json");
    }
}
