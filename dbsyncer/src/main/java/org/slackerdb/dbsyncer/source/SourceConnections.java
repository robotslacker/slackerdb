package org.slackerdb.dbsyncer.source;

import org.slackerdb.dbsyncer.config.SyncConfig;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/** 源库 JDBC 连接（元数据/快照/回源补齐共用）。 */
public final class SourceConnections {

    private SourceConnections() {
    }

    public static Connection open(SyncConfig.ConnectionConfig config) throws SQLException {
        loadDriver(config);
        Properties properties = new Properties();
        properties.setProperty("user", config.username);
        properties.setProperty("password", config.password == null ? "" : config.password);
        if (config.type == SyncConfig.SourceType.POSTGRES) {
            properties.setProperty("ApplicationName", "slackerdb-dbsyncer");
        }
        config.properties.forEach(properties::setProperty);
        return DriverManager.getConnection(config.url, properties);
    }

    /**
     * Spring Boot fat jar 下 DriverManager 的自动发现依赖线程上下文/驱动类加载，
     * 这里显式加载，避免 "No suitable driver found"。
     */
    public static void loadDriver(SyncConfig.ConnectionConfig config) throws SQLException {
        String className = config.type == SyncConfig.SourceType.POSTGRES
                ? "org.postgresql.Driver"
                : "com.mysql.cj.jdbc.Driver";
        try {
            Class.forName(className);
        } catch (ClassNotFoundException e) {
            throw new SQLException("JDBC driver [" + className + "] is not on the classpath", e);
        }
    }
}
