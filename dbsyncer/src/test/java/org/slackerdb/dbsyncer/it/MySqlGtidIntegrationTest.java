package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.slackerdb.dbsyncer.it.MySqlIt.DATABASE;
import static org.slackerdb.dbsyncer.it.MySqlIt.PASSWORD;
import static org.slackerdb.dbsyncer.it.MySqlIt.USER;

/**
 * GTID 检查点：主从切换后续传、源库清理了未应用的事务、file/position 检查点换源库。
 *
 * <p>需要两台开了 GTID 的 MySQL 8.4：主库（{@code dbsyncer.it.mysql.host}）和它的一个 GTID 复制从库
 * （{@code dbsyncer.it.mysql.replicaHost}，{@code SOURCE_AUTO_POSITION=1}、默认 {@code log_replica_updates=ON}）。
 * 没配从库时跳过。会在从库上执行 {@code PURGE BINARY LOGS}，不要指向共享环境的从库。</p>
 */
@Tag("integration")
class MySqlGtidIntegrationTest {

    private static final String REPLICA_HOST = IntegrationSupport.property("dbsyncer.it.mysql.replicaHost", "");

    private static String replicaServerUrl() {
        return "jdbc:mysql://" + REPLICA_HOST + "/?connectTimeout=5000&socketTimeout=60000"
                + "&allowPublicKeyRetrieval=true";
    }

    private static String jobUrl(String host) {
        return "jdbc:mysql://" + host + "/" + DATABASE + "?useCursorFetch=true&useServerPrepStmts=true";
    }

    @BeforeAll
    static void requireReplica() {
        Assumptions.assumeFalse(REPLICA_HOST.isBlank(), "dbsyncer.it.mysql.replicaHost is not set");
    }

    /** 作业从主库切到从库（不 resync）：按 GTID 接上，不丢不重；之后主库的写入经从库继续同步。 */
    @Test
    void failoverToAReplicaResumesByGtid() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String table = "itg" + suffix + "_orders";
        String jobName = "itgtid" + suffix;
        try (Connection primary = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD);
             Connection replica = IntegrationSupport.connect(replicaServerUrl(), USER, PASSWORD)) {
            String primaryUuid = IntegrationSupport.queryString(primary, "SELECT @@server_uuid");
            String replicaUuid = IntegrationSupport.queryString(replica, "SELECT @@server_uuid");
            try (IntegrationSupport it = IntegrationSupport.start(config(MySqlIt.HOST, jobName, table))) {
                IntegrationSupport.execute(primary, "CREATE TABLE " + DATABASE + "." + table
                        + " (id INT PRIMARY KEY, v VARCHAR(32))");
                insert(primary, table, 1, 10);
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 90_000);
                insert(primary, table, 11, 20);
                awaitRows(it, table, 20);

                var checkpoint = it.module().jobManager().require(jobName).status().getJSONObject("checkpoint");
                assertNotNull(checkpoint.getString("gtidSet"), checkpoint.toString());
                assertTrue(checkpoint.getString("gtidSet").contains(primaryUuid), checkpoint.toString());
                assertEquals(primaryUuid, checkpoint.getString("serverUuid"));

                it.stopJob(jobName);
                // 停机期间主库继续写；切换前等从库追上（模拟计划内切换）。
                insert(primary, table, 21, 30);
                IntegrationSupport.execute(primary, "UPDATE " + DATABASE + "." + table + " SET v='changed' WHERE id=5");
                IntegrationSupport.execute(primary, "DELETE FROM " + DATABASE + "." + table + " WHERE id=6");
                awaitReplica(primary, replica);

                it.reload(config(REPLICA_HOST, jobName, table));
                it.startJob(jobName, false);
                it.awaitState(jobName, "STREAMING", 90_000);
                awaitRows(it, table, 29);

                insert(primary, table, 31, 35);
                awaitRows(it, table, 34);
                assertEquals("changed", IntegrationSupport.queryString(it.duckDb(),
                        "SELECT v FROM sync." + table + " WHERE id=5"));
                assertEquals(0, IntegrationSupport.queryInt(it.duckDb(),
                        "SELECT count(*) FROM sync." + table + " WHERE id=6"));
                assertEquals(34, IntegrationSupport.queryInt(it.duckDb(),
                        "SELECT count(DISTINCT id) FROM sync." + table));
                var after = it.module().jobManager().require(jobName).status().getJSONObject("checkpoint");
                assertEquals(replicaUuid, after.getString("serverUuid"));
            } finally {
                IntegrationSupport.execute(primary, "DROP TABLE IF EXISTS " + DATABASE + "." + table);
            }
        }
    }

    /** 源库已经清理了作业还没应用的事务：启动时明确报错要求 resync，而不是连上后报 1236 或静默跳过。 */
    @Test
    void purgedTransactionsRequireResync() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String table = "itp" + suffix + "_orders";
        String jobName = "itpurge" + suffix;
        try (Connection primary = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD);
             Connection replica = IntegrationSupport.connect(replicaServerUrl(), USER, PASSWORD)) {
            try (IntegrationSupport it = IntegrationSupport.start(config(REPLICA_HOST, jobName, table))) {
                IntegrationSupport.execute(primary, "CREATE TABLE " + DATABASE + "." + table
                        + " (id INT PRIMARY KEY, v VARCHAR(32))");
                insert(primary, table, 1, 5);
                awaitReplica(primary, replica);
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 90_000);
                awaitRows(it, table, 5);
                it.stopJob(jobName);

                insert(primary, table, 6, 10);
                awaitReplica(primary, replica);
                IntegrationSupport.execute(replica, "FLUSH BINARY LOGS");
                String last = IntegrationSupport.queryString(replica, "SHOW BINARY LOG STATUS");
                IntegrationSupport.execute(replica, "PURGE BINARY LOGS TO '" + last + "'");

                it.startJob(jobName, false);
                String error = it.awaitFailure(jobName, "FAILED", 30_000);
                assertTrue(error.contains("purged") && error.contains("resync"), error);

                // 按提示 resync 之后恢复。
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 90_000);
                awaitRows(it, table, 10);
            } finally {
                IntegrationSupport.execute(primary, "DROP TABLE IF EXISTS " + DATABASE + "." + table);
            }
        }
    }

    /**
     * 没有 GTID 的检查点（0.2.2 及更早版本写的，或源库未开 GTID）只在写它的那台源库上有效：换了源库要报错，
     * 不能按 file/position 在另一台库上"续传"到不相干的位置。同一台库上照常续传。
     */
    @Test
    void filePositionCheckpointIsBoundToItsServer() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String table = "itf" + suffix + "_orders";
        String jobName = "itfile" + suffix;
        try (Connection primary = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD);
             Connection replica = IntegrationSupport.connect(replicaServerUrl(), USER, PASSWORD)) {
            try (IntegrationSupport it = IntegrationSupport.start(config(MySqlIt.HOST, jobName, table))) {
                IntegrationSupport.execute(primary, "CREATE TABLE " + DATABASE + "." + table
                        + " (id INT PRIMARY KEY, v VARCHAR(32))");
                insert(primary, table, 1, 5);
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 90_000);
                awaitRows(it, table, 5);
                it.stopJob(jobName);
                // 模拟旧版本写的检查点：没有 GTID。
                IntegrationSupport.execute(it.duckDb(), "UPDATE memory.sysaux.\"v$dbsync_checkpoint\""
                        + " SET gtid_set = NULL WHERE job_name = '" + jobName + "'");

                insert(primary, table, 6, 8);
                it.startJob(jobName, false);
                it.awaitState(jobName, "STREAMING", 90_000);
                awaitRows(it, table, 8);
                var checkpoint = it.module().jobManager().require(jobName).status().getJSONObject("checkpoint");
                assertNull(checkpoint.getString("gtidSet"), "a file/position checkpoint stays file/position");
                it.stopJob(jobName);

                awaitReplica(primary, replica);
                it.reload(config(REPLICA_HOST, jobName, table));
                it.startJob(jobName, false);
                String error = it.awaitFailure(jobName, "FAILED", 30_000);
                assertTrue(error.contains("server changed") && error.contains("resync"), error);
            } finally {
                IntegrationSupport.execute(primary, "DROP TABLE IF EXISTS " + DATABASE + "." + table);
            }
        }
    }

    private static void insert(Connection mysql, String table, int from, int to) throws SQLException {
        for (int id = from; id <= to; id++) {
            IntegrationSupport.execute(mysql, "INSERT INTO " + DATABASE + "." + table + " VALUES (" + id + ", 'v"
                    + id + "')");
        }
    }

    private static void awaitRows(IntegrationSupport it, String table, int expected) {
        it.await(table + " has " + expected + " rows", 30_000, () -> IntegrationSupport.tableExists(it.duckDb(),
                "memory", "sync", table)
                && IntegrationSupport.queryInt(it.duckDb(), "SELECT count(*) FROM sync." + table) == expected);
    }

    /** 等从库应用完主库当前的全部事务。 */
    private static void awaitReplica(Connection primary, Connection replica) throws SQLException {
        String executed = IntegrationSupport.queryString(primary, "SELECT @@GLOBAL.gtid_executed");
        int timedOut = IntegrationSupport.queryInt(replica,
                "SELECT WAIT_FOR_EXECUTED_GTID_SET('" + executed + "', 30)");
        assertEquals(0, timedOut, "replica did not catch up with " + executed);
    }

    private static String config(String host, String jobName, String table) {
        return """
                version: 1
                defaults:
                  batch:
                    maxRows: 500
                    flushIntervalMs: 300
                  reconnect:
                    maxAttempts: 2
                    intervalMs: 500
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
                """.formatted(jobUrl(host), USER, PASSWORD, jobName, DATABASE, table);
    }
}
