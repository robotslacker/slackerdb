package org.slackerdb.dbflink.sinker.internal;

import java.io.Serializable;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;

/**
 * Opens connections with the SlackerDB driver directly (not through {@code DriverManager}, which
 * does not see drivers loaded by Flink's user-code class loader).
 *
 * <p>The URL may list several nodes ({@code jdbc:slackerdb://n1:5432,n2:5432/db}); the driver
 * tries them in order.</p>
 */
public final class ConnectionFactory implements Serializable {
    private static final long serialVersionUID = 1L;

    private final String url;
    private final String username;
    private final String password;
    private final Map<String, String> properties;

    public ConnectionFactory(String url, String username, String password, Map<String, String> properties) {
        if (url == null || !url.startsWith("jdbc:slackerdb:")) {
            throw new IllegalArgumentException("url must start with jdbc:slackerdb: but was [" + url + "]");
        }
        this.url = url;
        this.username = username;
        this.password = password;
        this.properties = Map.copyOf(properties);
    }

    public String url() {
        return url;
    }

    public Connection open() throws SQLException {
        Properties p = new Properties();
        p.putAll(properties);
        if (username != null) {
            p.setProperty("user", username);
        }
        if (password != null) {
            p.setProperty("password", password);
        }
        p.putIfAbsent("ApplicationName", "dbflink-sinker");
        Connection connection = new org.slackerdb.jdbc.Driver().connect(url, p);
        if (connection == null) {
            throw new SQLException("The SlackerDB driver does not accept url [" + url + "]");
        }
        connection.setAutoCommit(true);
        return connection;
    }
}
