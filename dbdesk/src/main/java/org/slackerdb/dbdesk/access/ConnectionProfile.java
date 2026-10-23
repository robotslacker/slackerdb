package org.slackerdb.dbdesk.access;

/**
 * 一个连接配置（多实例管理的最小单元）。
 *
 * @param name          显示名（唯一；用它做 upsert 的键）
 * @param jdbcUrl       pgwire 连接串，例如 {@code jdbc:postgresql://127.0.0.1:4409/m0}
 * @param managementUrl 管理口地址，例如 {@code http://127.0.0.1:8409}；留空表示"不管管理面"
 */
public record ConnectionProfile(String name, String jdbcUrl, String managementUrl) {

    public ConnectionProfile {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("连接名不能为空");
        }
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("JDBC URL 不能为空");
        }
        name = name.strip();
        jdbcUrl = jdbcUrl.strip();
        managementUrl = managementUrl == null ? "" : managementUrl.strip();
    }

    public static ConnectionProfile localDefault() {
        return new ConnectionProfile("本机 m0", "jdbc:postgresql://127.0.0.1:4409/m0", "http://127.0.0.1:8409");
    }
}
