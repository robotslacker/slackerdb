package org.slackerdb.dbflink.sinker;

import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** An in-process dbserver: single node (DuckDB file) or DuckLake with a local metadata file. */
final class EmbeddedSlackerDb implements AutoCloseable {

    static final String SINGLE = "single";
    static final String DUCKLAKE = "ducklake";

    private final DBInstance instance;
    private final ServerConfiguration cfg;

    private EmbeddedSlackerDb(DBInstance instance, ServerConfiguration cfg) {
        this.instance = instance;
        this.cfg = cfg;
    }

    static EmbeddedSlackerDb start(String mode, Path dir) throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setPortX(-1);
        cfg.setData("flink");
        cfg.setLog_level("WARN");
        cfg.setSqlHistory("OFF");
        if (DUCKLAKE.equals(mode)) {
            assumeTrue(ducklakeInstalled(), "the ducklake extension is not installed in DuckDB's extension directory");
            cfg.setData_dir(":ducklake:");
            cfg.setDucklakeMeta(dir.resolve("meta.ducklake").toString());
            cfg.setDucklakePath(dir.resolve("lake_data") + "/");
        } else {
            cfg.setData_dir(dir.toString());
        }
        DBInstance instance = new DBInstance(cfg);
        instance.start();
        return new EmbeddedSlackerDb(instance, cfg);
    }

    private static boolean ducklakeInstalled() {
        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT installed FROM duckdb_extensions() WHERE extension_name = 'ducklake'")) {
            return rs.next() && rs.getBoolean(1);
        } catch (Exception e) {
            return false;
        }
    }

    String url() {
        return "jdbc:slackerdb://127.0.0.1:" + cfg.getPort() + "/" + cfg.getData();
    }

    Connection connect() throws SQLException {
        Properties p = new Properties();
        p.setProperty("user", "main");
        p.setProperty("password", "");
        return new org.slackerdb.jdbc.Driver().connect(url(), p);
    }

    void exec(String... sqls) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            for (String sql : sqls) {
                s.execute(sql);
            }
        }
    }

    long scalarLong(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    List<List<Object>> rows(String sql) throws SQLException {
        List<List<Object>> out = new ArrayList<>();
        try (Connection c = connect(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            int n = rs.getMetaData().getColumnCount();
            while (rs.next()) {
                List<Object> row = new ArrayList<>();
                for (int i = 1; i <= n; i++) {
                    row.add(rs.getObject(i));
                }
                out.add(row);
            }
        }
        return out;
    }

    /** Staging tables still present in the default staging schema. */
    long stagingTables() throws SQLException {
        return scalarLong("SELECT count(*) FROM information_schema.tables WHERE table_catalog = current_database() "
                + "AND table_schema = '__dbflink' AND table_name LIKE 'stg\\_%' ESCAPE '\\'");
    }

    @Override
    public void close() throws Exception {
        instance.stop();
    }
}
