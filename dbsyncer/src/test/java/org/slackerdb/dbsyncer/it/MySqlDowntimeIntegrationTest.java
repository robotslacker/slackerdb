package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.slackerdb.dbsyncer.it.MySqlIt.DATABASE;
import static org.slackerdb.dbsyncer.it.MySqlIt.PASSWORD;
import static org.slackerdb.dbsyncer.it.MySqlIt.USER;

/**
 * 源库或作业"不在线"期间发生的事：源库重启、作业停止期间源库执行 DDL。
 */
@Tag("integration")
class MySqlDowntimeIntegrationTest {

    /** 源库重启会清空 caching_sha2_password 的认证缓存；作业账号要用自己的，避免被测试连接"预热"。 */
    private static final String JOB_USER = "itcold";
    private static final String JOB_PASSWORD = "cold_pw";

    /**
     * 源库重启（{@code RESTART}，需要 mysqld_safe/systemd 之类的守护进程）：作业重连并继续同步，
     * 包括认证缓存为空时 binlog 连接的完整认证。会让共享源库重启，默认关闭：
     * {@code -Ddbsyncer.it.mysql.allowRestart=true}。
     */
    @Test
    void sourceRestartIsSurvived() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Boolean.parseBoolean(IntegrationSupport.property("dbsyncer.it.mysql.allowRestart", "false")),
                "dbsyncer.it.mysql.allowRestart is not set");
        String suffix = IntegrationSupport.suffix();
        String table = "itr" + suffix + "_orders";
        String jobName = "itrestart" + suffix;
        Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD);
        try {
            IntegrationSupport.execute(mysql, "CREATE USER IF NOT EXISTS '" + JOB_USER + "'@'%'"
                    + " IDENTIFIED WITH caching_sha2_password BY '" + JOB_PASSWORD + "'");
            IntegrationSupport.execute(mysql, "GRANT SELECT, RELOAD, SHOW VIEW, REPLICATION SLAVE,"
                    + " REPLICATION CLIENT ON *.* TO '" + JOB_USER + "'@'%'");
            IntegrationSupport.execute(mysql, "CREATE TABLE " + DATABASE + "." + table
                    + " (id INT PRIMARY KEY, v VARCHAR(32))");
            insert(mysql, table, 1, 3);
            try (IntegrationSupport it = IntegrationSupport.start(config(jobName, table, JOB_USER, JOB_PASSWORD,
                    60, 1000))) {
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 90_000);
                insert(mysql, table, 4, 5);
                awaitRows(it, table, 5);

                IntegrationSupport.execute(mysql, "RESTART");
                mysql.close();
                mysql = awaitServer();
                insert(mysql, table, 6, 8);
                awaitRows(it, table, 8, 90_000);
                assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name());
            }
        } finally {
            IntegrationSupport.execute(mysql, "DROP TABLE IF EXISTS " + DATABASE + "." + table);
            IntegrationSupport.execute(mysql, "DROP USER IF EXISTS '" + JOB_USER + "'@'%'");
            mysql.close();
        }
    }

    /**
     * 作业停止期间，源库先写入旧结构的行、再改表结构、再写入新结构的行；续传（不 resync）时
     * 按 binlog 顺序重放 DDL，DDL 之前的行按旧结构解码。
     */
    @Test
    void ddlWhileTheJobIsStoppedIsReplayed() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String table = "itd" + suffix + "_orders";
        String jobName = "itddl" + suffix;
        String t = DATABASE + "." + table;
        try (Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD)) {
            try (IntegrationSupport it = IntegrationSupport.start(config(jobName, table, USER, PASSWORD, 2, 500))) {
                IntegrationSupport.execute(mysql, "CREATE TABLE " + t
                        + " (id INT PRIMARY KEY, name VARCHAR(32), note VARCHAR(32))");
                IntegrationSupport.execute(mysql, "INSERT INTO " + t + " VALUES (1, 'n1', 'note1')");
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 90_000);
                awaitRows(it, table, 1);
                it.stopJob(jobName);

                IntegrationSupport.execute(mysql, "INSERT INTO " + t + " VALUES (2, 'n2', 'note2')");
                IntegrationSupport.execute(mysql, "ALTER TABLE " + t + " ADD COLUMN extra INT AFTER name");
                IntegrationSupport.execute(mysql, "INSERT INTO " + t + " VALUES (3, 'n3', 33, 'note3')");
                IntegrationSupport.execute(mysql, "ALTER TABLE " + t + " DROP COLUMN note");
                IntegrationSupport.execute(mysql, "INSERT INTO " + t + " VALUES (4, 'n4', 44)");
                IntegrationSupport.execute(mysql, "UPDATE " + t + " SET name = 'u2' WHERE id = 2");

                it.startJob(jobName, false);
                it.awaitState(jobName, "STREAMING", 90_000);
                awaitRows(it, table, 4);
                assertEquals("id,name,extra", IntegrationSupport.queryString(it.duckDb(),
                        "SELECT string_agg(column_name, ',' ORDER BY ordinal_position) FROM information_schema.columns"
                                + " WHERE table_schema = 'sync' AND table_name = '" + table + "'"));
                assertEquals("1|n1|null;2|u2|null;3|n3|33;4|n4|44", IntegrationSupport.queryString(it.duckDb(),
                        "SELECT string_agg(concat_ws('|', id, name, coalesce(CAST(extra AS VARCHAR), 'null')), ';'"
                                + " ORDER BY id) FROM sync." + table));
                assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name());
                assertNull(it.module().jobManager().require(jobName).lastError());

                // 之后的增量照常。
                IntegrationSupport.execute(mysql, "INSERT INTO " + t + " VALUES (5, 'n5', 55)");
                awaitRows(it, table, 5);
            } finally {
                IntegrationSupport.execute(mysql, "DROP TABLE IF EXISTS " + t);
            }
        }
    }

    /**
     * 作业停止期间的表级 DDL：改名（新名仍命中规则）、删表、新建表并写入、新表随后再改结构。
     * 续传时不应整作业 resync，重放后与源库一致。
     */
    @Test
    void tableDdlWhileTheJobIsStoppedIsReplayed() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String prefix = "itt" + suffix + "_";
        String jobName = "ittbl" + suffix;
        String a = prefix + "a";
        String a2 = prefix + "a2";
        String b = prefix + "b";
        String c = prefix + "c";
        try (Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD)) {
            try (IntegrationSupport it = IntegrationSupport.start(prefixConfig(jobName, prefix))) {
                for (String table : new String[]{a, b}) {
                    IntegrationSupport.execute(mysql, "CREATE TABLE " + DATABASE + "." + table
                            + " (id INT PRIMARY KEY, v VARCHAR(32))");
                    insert(mysql, table, 1, 2);
                }
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 90_000);
                awaitRows(it, b, 2);
                it.stopJob(jobName);
                // 只在目标里的标记行：续传如果退化成整作业 resync，它会被清掉；重放 RENAME 则随表保留。
                IntegrationSupport.execute(it.duckDb(), "INSERT INTO sync." + a + " VALUES (100, 'marker')");

                insert(mysql, a, 3, 3);
                IntegrationSupport.execute(mysql, "RENAME TABLE " + DATABASE + "." + a + " TO " + DATABASE + "." + a2);
                insert(mysql, a2, 4, 4);
                IntegrationSupport.execute(mysql, "DROP TABLE " + DATABASE + "." + b);
                IntegrationSupport.execute(mysql, "CREATE TABLE " + DATABASE + "." + c
                        + " (id INT PRIMARY KEY, v VARCHAR(32))");
                insert(mysql, c, 1, 2);
                IntegrationSupport.execute(mysql, "ALTER TABLE " + DATABASE + "." + c + " ADD COLUMN w INT");
                IntegrationSupport.execute(mysql, "INSERT INTO " + DATABASE + "." + c + " VALUES (3, 'v3', 33)");

                it.startJob(jobName, false);
                it.awaitState(jobName, "STREAMING", 90_000);
                awaitRows(it, a2, 5);
                assertEquals("marker", IntegrationSupport.queryString(it.duckDb(),
                        "SELECT v FROM sync." + a2 + " WHERE id = 100"), "the job resynced instead of replaying");
                awaitRows(it, c, 3);
                assertEquals(false, IntegrationSupport.tableExists(it.duckDb(), "memory", "sync", a));
                assertEquals(false, IntegrationSupport.tableExists(it.duckDb(), "memory", "sync", b));
                assertEquals("1|null;2|null;3|33", IntegrationSupport.queryString(it.duckDb(),
                        "SELECT string_agg(concat_ws('|', id, coalesce(CAST(w AS VARCHAR), 'null')), ';' ORDER BY id)"
                                + " FROM sync." + c));
                assertNull(it.module().jobManager().require(jobName).lastError());
            } finally {
                for (String table : new String[]{a, a2, b, c}) {
                    IntegrationSupport.execute(mysql, "DROP TABLE IF EXISTS " + DATABASE + "." + table);
                }
            }
        }
    }

    private static Connection awaitServer() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 120_000;
        SQLException last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                return IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD);
            } catch (SQLException e) {
                last = e;
                Thread.sleep(500);
            }
        }
        throw new AssertionError("source did not come back after RESTART", last);
    }

    private static void insert(Connection mysql, String table, int from, int to) throws SQLException {
        for (int id = from; id <= to; id++) {
            IntegrationSupport.execute(mysql, "INSERT INTO " + DATABASE + "." + table + " VALUES (" + id + ", 'v"
                    + id + "')");
        }
    }

    private static void awaitRows(IntegrationSupport it, String table, int expected) {
        awaitRows(it, table, expected, 30_000);
    }

    private static void awaitRows(IntegrationSupport it, String table, int expected, long timeoutMs) {
        it.await(table + " has " + expected + " rows", timeoutMs, () -> {
            return IntegrationSupport.tableExists(it.duckDb(), "memory", "sync", table)
                    && IntegrationSupport.queryInt(it.duckDb(), "SELECT count(*) FROM sync." + table) == expected;
        });
    }

    private static String prefixConfig(String jobName, String prefix) {
        return config(jobName, prefix + "{.*}", USER, PASSWORD, 2, 500);
    }

    private static String config(String jobName, String table, String user, String password, int reconnects,
                                 long reconnectIntervalMs) {
        return """
                version: 1
                defaults:
                  batch:
                    maxRows: 500
                    flushIntervalMs: 300
                  reconnect:
                    maxAttempts: %d
                    intervalMs: %d
                connections:
                  mysql:
                    type: mysql
                    url: %s
                    username: %s
                    password: "%s"
                targets:
                  duck:
                    schema: sync
                jobs:
                  - name: %s
                    source: mysql
                    target: duck
                    mode: snapshot+cdc
                    tables:
                      include:
                        - match: "%s.%s"
                """.formatted(reconnects, reconnectIntervalMs, MySqlIt.JOB_URL, user, password, jobName,
                DATABASE, table);
    }
}
