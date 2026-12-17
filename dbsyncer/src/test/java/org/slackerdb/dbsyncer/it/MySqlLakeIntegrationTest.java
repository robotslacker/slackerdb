package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.slackerdb.dbsyncer.it.MySqlIt.DATABASE;
import static org.slackerdb.dbsyncer.it.MySqlIt.PASSWORD;
import static org.slackerdb.dbsyncer.it.MySqlIt.USER;

/**
 * 目标是 DuckLake（集群模式的实例库，数据内联开启）：没有主键约束时的写入，以及换主后从检查点续传。
 *
 * <p>换主在进程内模拟：旧主节点 {@link IntegrationSupport#demote()}（不写状态就停下），
 * 新主节点打开同一份 DuckLake、把运行态的作业接着跑。真实两节点集群的验证见
 * {@code docs/DBSYNCER-MYSQL-PLAN.md}。</p>
 */
@Tag("integration")
class MySqlLakeIntegrationTest {

    @TempDir
    Path lake;

    /** 源库一直在写（小事务，INSERT/UPDATE/DELETE 混合），期间换主；最终目标与源库逐行一致、没有重复行。 */
    @Test
    void theNewPrimaryResumesFromTheCheckpoint() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String table = "itl" + suffix + "_fo";
        String jobName = "itlfo" + suffix;
        String t = DATABASE + "." + table;
        try (Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD)) {
            IntegrationSupport.execute(mysql, "CREATE TABLE " + t + " (id INT PRIMARY KEY, v VARCHAR(32), n INT)");
            IntegrationSupport.execute(mysql, "INSERT INTO " + t + " WITH RECURSIVE s(i) AS (SELECT 1 UNION ALL"
                    + " SELECT i + 1 FROM s WHERE i < 300) SELECT i, CONCAT('s', i), 0 FROM s");
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong statements = new AtomicLong();
            AtomicReference<Throwable> workloadError = new AtomicReference<>();
            Thread workload = new Thread(() -> runWorkload(t, running, statements, workloadError), "it-workload");
            try {
                IntegrationSupport first = IntegrationSupport.startOnLake(config(jobName, table), lake, false);
                try {
                    first.startJob(jobName, true);
                    first.awaitState(jobName, "STREAMING", 90_000);
                    workload.start();
                    IntegrationSupport.sleep(4_000);
                    first.demote();
                } finally {
                    first.close();
                }
                long atDemotion = statements.get();
                IntegrationSupport.sleep(2_000);
                try (IntegrationSupport second = IntegrationSupport.startOnLake(config(jobName, table), lake, true)) {
                    second.awaitState(jobName, "STREAMING", 90_000);
                    IntegrationSupport.sleep(4_000);
                    running.set(false);
                    workload.join(30_000);
                    assertNull(workloadError.get(), "workload failed");
                    System.out.println("[IT] workload: " + statements.get() + " statements, " + atDemotion
                            + " before the demotion");
                    IntegrationSupport.execute(mysql, "SET SESSION group_concat_max_len = 16777216");
                    String expected = IntegrationSupport.queryString(mysql, "SELECT GROUP_CONCAT(CONCAT_WS('|', id,"
                            + " v, n) ORDER BY id SEPARATOR ';') FROM " + t);
                    try {
                        second.await("target matches the source after the primary change", 60_000, () ->
                                expected.equals(IntegrationSupport.queryString(second.duckDb(),
                                        "SELECT string_agg(concat_ws('|', id, v, n), ';' ORDER BY id) FROM sync."
                                                + table)));
                    } catch (AssertionError e) {
                        String actual = IntegrationSupport.queryString(second.duckDb(),
                                "SELECT string_agg(concat_ws('|', id, v, n), ';' ORDER BY id) FROM sync." + table);
                        java.util.Set<String> source = new java.util.TreeSet<>(java.util.List.of(expected.split(";")));
                        java.util.Set<String> target = new java.util.TreeSet<>(java.util.List.of(actual.split(";")));
                        java.util.Set<String> missing = new java.util.TreeSet<>(source);
                        missing.removeAll(target);
                        java.util.Set<String> extra = new java.util.TreeSet<>(target);
                        extra.removeAll(source);
                        throw new AssertionError("only in the source " + missing + "; only in the target " + extra, e);
                    }
                    assertEquals(0, IntegrationSupport.queryInt(second.duckDb(), "SELECT count(*) - count(DISTINCT id)"
                            + " FROM sync." + table), "duplicate keys in the target");
                    assertEquals(1, IntegrationSupport.queryInt(second.duckDb(), "SELECT count(*) FROM"
                            + " sysaux.v$dbsync_checkpoint WHERE job_name = '" + jobName + "'"));
                    second.stopJob(jobName);
                }
            } finally {
                running.set(false);
                workload.join(30_000);
                IntegrationSupport.execute(mysql, "DROP TABLE IF EXISTS " + t);
            }
        }
    }

    /** 目标缺一行（模拟读不到内联行）时，源库对这一行的 UPDATE 让作业暂停，检查点不前进。 */
    @Test
    void aMissingTargetRowPausesTheJob() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String table = "itl" + suffix + "_miss";
        String jobName = "itlmiss" + suffix;
        String t = DATABASE + "." + table;
        try (Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD)) {
            IntegrationSupport.execute(mysql, "CREATE TABLE " + t + " (id INT PRIMARY KEY, v VARCHAR(32))");
            IntegrationSupport.execute(mysql, "INSERT INTO " + t + " VALUES (1, 'a'), (2, 'b')");
            try (IntegrationSupport it = IntegrationSupport.startOnLake(config(jobName, table), lake, false)) {
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 90_000);
                IntegrationSupport.execute(mysql, "UPDATE " + t + " SET v = 'b2' WHERE id = 2");
                it.await("first update applied", 30_000, () -> "b2".equals(IntegrationSupport.queryString(
                        it.duckDb(), "SELECT v FROM sync." + table + " WHERE id = 2")));
                String checkpoint = IntegrationSupport.queryString(it.duckDb(), "SELECT gtid_set FROM"
                        + " sysaux.v$dbsync_checkpoint WHERE job_name = '" + jobName + "'");

                IntegrationSupport.execute(it.duckDb(), "DELETE FROM sync." + table + " WHERE id = 1");
                IntegrationSupport.execute(mysql, "UPDATE " + t + " SET v = 'a2' WHERE id = 1");
                String error = it.awaitFailure(jobName, "PAUSED", 60_000);
                assertTrue(error.contains("matched no row"), error);
                assertEquals(checkpoint, IntegrationSupport.queryString(it.duckDb(), "SELECT gtid_set FROM"
                        + " sysaux.v$dbsync_checkpoint WHERE job_name = '" + jobName + "'"));
            } finally {
                IntegrationSupport.execute(mysql, "DROP TABLE IF EXISTS " + t);
            }
        }
    }

    private static void runWorkload(String table, AtomicBoolean running, AtomicLong statements,
                                    AtomicReference<Throwable> error) {
        try (Connection mysql = IntegrationSupport.connect(MySqlIt.SERVER_URL, USER, PASSWORD)) {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            while (running.get()) {
                int id = random.nextInt(1, 600);
                String sql = switch (random.nextInt(5)) {
                    case 4 -> "UPDATE " + table + " SET n = n + 1 WHERE id BETWEEN " + id + " AND " + (id + 20);
                    case 0 -> "INSERT INTO " + table + " VALUES (" + id + ", 'i" + id + "', 1)"
                            + " ON DUPLICATE KEY UPDATE n = n + 1";
                    case 1 -> "UPDATE " + table + " SET n = n + 1, v = CONCAT('u', n) WHERE id = " + id;
                    case 2 -> "DELETE FROM " + table + " WHERE id = " + id;
                    default -> "UPDATE " + table + " SET id = id + 1000 WHERE id = " + id
                            + " AND NOT EXISTS (SELECT 1 FROM (SELECT id FROM " + table + ") x WHERE x.id = "
                            + (id + 1000) + ")";
                };
                IntegrationSupport.execute(mysql, sql);
                statements.incrementAndGet();
                IntegrationSupport.sleep(5);
            }
        } catch (Throwable e) {
            error.set(e);
        }
    }

    private static String config(String jobName, String table) {
        return """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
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
                """.formatted(MySqlIt.JOB_URL, USER, PASSWORD, jobName, DATABASE, table);
    }
}
