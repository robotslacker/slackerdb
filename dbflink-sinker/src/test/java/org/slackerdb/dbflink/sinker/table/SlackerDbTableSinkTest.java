package org.slackerdb.dbflink.sinker.table;

import org.apache.flink.table.api.EnvironmentSettings;
import org.apache.flink.table.api.TableEnvironment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SlackerDbTableSinkTest {

    @TempDir
    Path dir;

    private static long scalar(String url, String sql) throws Exception {
        Properties p = new Properties();
        p.setProperty("user", "main");
        p.setProperty("password", "");
        try (Connection c = new org.slackerdb.jdbc.Driver().connect(url, p); Statement s = c.createStatement();
             ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static void exec(String url, String sql) throws Exception {
        Properties p = new Properties();
        p.setProperty("user", "main");
        p.setProperty("password", "");
        try (Connection c = new org.slackerdb.jdbc.Driver().connect(url, p); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    @Test
    void insertIntoWithSql() throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setPortX(-1);
        cfg.setData("flink");
        cfg.setData_dir(dir.toString());
        cfg.setLog_level("WARN");
        cfg.setSqlHistory("OFF");
        DBInstance instance = new DBInstance(cfg);
        instance.start();
        String url = "jdbc:slackerdb://127.0.0.1:" + cfg.getPort() + "/flink";
        try {
            exec(url, "CREATE TABLE events (id BIGINT, name VARCHAR, amount DECIMAL(10,2), ts TIMESTAMP, "
                    + "loaded_at TIMESTAMP DEFAULT now())");
            TableEnvironment t = TableEnvironment.create(EnvironmentSettings.inStreamingMode());
            t.getConfig().set("execution.checkpointing.interval", "100ms");
            t.getConfig().set("parallelism.default", "2");
            t.executeSql("CREATE TABLE src (id BIGINT, name STRING, amount DECIMAL(10,2), ts TIMESTAMP(3)) WITH ("
                    + "'connector' = 'datagen', 'number-of-rows' = '5000', 'rows-per-second' = '5000', "
                    + "'fields.id.kind' = 'sequence', 'fields.id.start' = '1', 'fields.id.end' = '5000')");
            t.executeSql("CREATE TABLE snk (id BIGINT, name STRING, amount DECIMAL(10,2), ts TIMESTAMP(3)) WITH ("
                    + "'connector' = 'slackerdb', 'url' = '" + url + "', 'username' = 'main', 'password' = '', "
                    + "'table-name' = 'events', 'sink.id' = 'sql_events', 'sink.buffer-flush.max-rows' = '500')");
            t.executeSql("INSERT INTO snk SELECT * FROM src").await();

            assertEquals(5000, scalar(url, "SELECT count(*) FROM events"));
            assertEquals(5000, scalar(url, "SELECT count(DISTINCT id) FROM events"));
            assertEquals(0, scalar(url, "SELECT count(*) FROM events WHERE loaded_at IS NULL"));

            // the sink is append-only: an updating query is rejected at planning time
            Exception e = assertThrows(Exception.class,
                    () -> t.executeSql("INSERT INTO snk SELECT id, max(name), sum(amount), max(ts) FROM src GROUP BY id"));
            assertTrue(String.valueOf(e.getMessage()).contains("doesn't support consuming update"), e.getMessage());

            // a missing required option fails at planning time
            t.executeSql("CREATE TABLE bad (id BIGINT) WITH ('connector' = 'slackerdb', 'url' = '" + url
                    + "', 'table-name' = 'events')");
            assertThrows(Exception.class, () -> t.executeSql("INSERT INTO bad SELECT id FROM src"));
        } finally {
            instance.stop();
        }
    }
}
