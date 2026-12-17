package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.slackerdb.dbsyncer.it.MySqlIt.DATABASE;
import static org.slackerdb.dbsyncer.it.MySqlIt.PASSWORD;
import static org.slackerdb.dbsyncer.it.MySqlIt.USER;

/**
 * resync 快照的 FLUSH TABLES WITH READ LOCK 不能把源库卡住。
 *
 * <p>FTWRL 要等正在执行的语句结束，等待期间（甚至它超时放弃后、长语句结束前）这些表的新写入都会被堵住。</p>
 */
@Tag("integration")
class MySqlSnapshotLockIntegrationTest {

    /** 有长语句时先不加锁：作业报出是哪条语句，期间源库写入不受影响；语句结束后 resync 成功。 */
    @Test
    void longQueriesPostponeTheSnapshotLock() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String table = "itl" + suffix + "_orders";
        String jobName = "itlock" + suffix;
        try (Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD);
             Connection blocker = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD)) {
            IntegrationSupport.execute(mysql, "CREATE TABLE " + DATABASE + "." + table + " (id INT PRIMARY KEY)");
            IntegrationSupport.execute(mysql, "INSERT INTO " + DATABASE + "." + table + " VALUES (1)");
            long blockerId = Long.parseLong(IntegrationSupport.queryString(blocker, "SELECT CONNECTION_ID()"));
            CompletableFuture<Void> longQuery = runLongQuery(blocker, table);
            try (IntegrationSupport it = IntegrationSupport.start(config(jobName, table, 1, 2))) {
                IntegrationSupport.sleep(1500);
                it.startJob(jobName, true);
                // 作业在推迟加锁期间，源库写入照常（FTWRL 一旦发出，这条 INSERT 要等长语句结束）。
                IntegrationSupport.sleep(500);
                long start = System.currentTimeMillis();
                IntegrationSupport.execute(mysql, "INSERT INTO " + DATABASE + "." + table + " VALUES (2)");
                long insertMs = System.currentTimeMillis() - start;
                String error = it.awaitFailure(jobName, "FAILED", 30_000);
                assertTrue(error.contains("or longer on the source") && error.contains("id=" + blockerId), error);
                assertTrue(insertMs < 1000, "an INSERT during the postponed lock took " + insertMs + " ms");

                IntegrationSupport.execute(mysql, "KILL QUERY " + blockerId);
                longQuery.handle((ignored, failure) -> null).get();
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 60_000);
            } finally {
                IntegrationSupport.execute(mysql, "DROP TABLE IF EXISTS " + DATABASE + "." + table);
            }
        }
    }

    /** 不检查长语句时，FTWRL 本身也有超时（lock_wait_timeout），超时后报错而不是无限等待。 */
    @Test
    void theSnapshotLockWaitIsBounded() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String table = "itw" + suffix + "_orders";
        String jobName = "itwait" + suffix;
        try (Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD);
             Connection blocker = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD)) {
            IntegrationSupport.execute(mysql, "CREATE TABLE " + DATABASE + "." + table + " (id INT PRIMARY KEY)");
            IntegrationSupport.execute(mysql, "INSERT INTO " + DATABASE + "." + table + " VALUES (1)");
            long blockerId = Long.parseLong(IntegrationSupport.queryString(blocker, "SELECT CONNECTION_ID()"));
            CompletableFuture<Void> longQuery = runLongQuery(blocker, table);
            try (IntegrationSupport it = IntegrationSupport.start(config(jobName, table, 0, 1))) {
                IntegrationSupport.sleep(500);
                long start = System.currentTimeMillis();
                it.startJob(jobName, true);
                String error = it.awaitFailure(jobName, "FAILED", 30_000);
                long elapsed = System.currentTimeMillis() - start;
                assertTrue(error.contains("timed out after 2s"), error);
                assertTrue(elapsed < 15_000, "the lock wait was not bounded: " + elapsed + " ms");
            } finally {
                IntegrationSupport.execute(mysql, "KILL QUERY " + blockerId);
                longQuery.handle((ignored, failure) -> null).get();
                IntegrationSupport.execute(mysql, "DROP TABLE IF EXISTS " + DATABASE + "." + table);
            }
        }
    }

    private static CompletableFuture<Void> runLongQuery(Connection connection, String table) {
        return CompletableFuture.runAsync(() -> {
            try {
                IntegrationSupport.queryInt(connection, "SELECT SLEEP(60) FROM " + DATABASE + "." + table);
            } catch (SQLException ignored) {
                // KILL QUERY
            }
        });
    }

    private static String config(String jobName, String table, int guardSeconds, int attempts) {
        return """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
                  snapshot:
                    lockWaitTimeoutSeconds: 2
                    longQueryGuardSeconds: %d
                    lockAttempts: %d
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
                """.formatted(guardSeconds, attempts, MySqlIt.JOB_URL, USER, PASSWORD, jobName, DATABASE, table);
    }
}
