package org.slackerdb.dbdesk.access.profile;

/**
 * DbDesk 自己的一条连接历史。
 *
 * @param alias          显示名/唯一键
 * @param host           pgwire 主机
 * @param databasePort   pgwire 端口
 * @param managementPort 管理端口；null 表示没有管理口（仅 SQL）
 * @param database       数据库名（必填，无默认值）
 * @param managementPath 管理口的 base path；经 dbProxy 访问实例时形如 {@code /<别名>}，
 *                       null 表示直连（管理口就在根路径上）
 */
public record DbDeskProfile(
        String alias,
        String host,
        int databasePort,
        Integer managementPort,
        String database,
        String managementPath) {

    /** 兼容既有调用方：不带路径 = 直连。 */
    public DbDeskProfile(String alias, String host, int databasePort, Integer managementPort, String database) {
        this(alias, host, databasePort, managementPort, database, null);
    }

    public DbDeskProfile {
        if (alias == null || alias.isBlank()) {
            throw new IllegalArgumentException("连接别名不能为空");
        }
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("主机不能为空");
        }
        if (databasePort <= 0 || databasePort > 65535) {
            throw new IllegalArgumentException("数据库端口必须在 1-65535 之间");
        }
        if (managementPort != null && (managementPort <= 0 || managementPort > 65535)) {
            throw new IllegalArgumentException("管理端口必须在 1-65535 之间");
        }
        if (database == null || database.isBlank()) {
            throw new IllegalArgumentException("数据库名不能为空");
        }
        alias = alias.strip();
        host = host.strip();
        database = database.strip();
        managementPath = normalizePath(managementPath);
        if (managementPath != null && managementPort == null) {
            throw new IllegalArgumentException("填写了管理口路径但没有管理端口");
        }
    }

    /**
     * 规范化 base path：补前导斜杠、去掉尾部斜杠；空/"/" 视为"无路径"。
     *
     * <p>拒绝 {@code ..}、查询串和空白，避免把用户输入直接拼进 URL 后跑到别的端点。</p>
     */
    private static String normalizePath(String path) {
        if (path == null) {
            return null;
        }
        String value = path.strip();
        if (value.isEmpty() || "/".equals(value)) {
            return null;
        }
        if (!value.startsWith("/")) {
            value = "/" + value;
        }
        while (value.endsWith("/") && value.length() > 1) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.contains("..") || value.contains("?") || value.contains("#")
                || value.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException("管理口路径不合法：" + path);
        }
        return value;
    }

    public boolean hasManagement() {
        return managementPort != null;
    }

    public String jdbcUrl() {
        return "jdbc:postgresql://" + host + ":" + databasePort + "/" + database;
    }

    /**
     * 管理口地址；没有管理口时返回空串。
     *
     * <p>经 dbProxy 时形如 {@code http://proxy:8409/sales}，所有管理 API 都以它为 base，
     * 因此不需要在客户端逐个路径上拼别名。</p>
     */
    public String managementUrl() {
        if (managementPort == null) {
            return "";
        }
        return "http://" + host + ":" + managementPort + (managementPath == null ? "" : managementPath);
    }

    public DbDeskProfile withAlias(String newAlias) {
        return new DbDeskProfile(newAlias, host, databasePort, managementPort, database, managementPath);
    }

    public DbDeskProfile withManagementPath(String newPath) {
        return new DbDeskProfile(alias, host, databasePort, managementPort, database, newPath);
    }
}
