package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 源库重启（{@code DBSYNCER-PG-PLAN.md} 第 3 节问题 9）：快速重启、崩溃（immediate）后恢复，期间一直有写入；
 * 作业按 {@code reconnect} 重连，状态保持 {@code STREAMING}，不丢不重。测试自己 initdb 一个实例（{@link PgLocalCluster}）。
 */
@Tag("integration")
class PostgresRestartIntegrationTest {

    private static final String PORT = IntegrationSupport.property("dbsyncer.it.pg.restart.port", "5422");
    private static final String TARGET = "\"memory\".\"sync\".\"t\"";

    @BeforeAll
    static void requireBinaries() {
        Assumptions.assumeTrue(PgLocalCluster.available(), "dbsyncer.it.pg.bin is not set");
    }

    @Test
    void reconnectsAcrossFastRestartAndCrash() throws Exception {
        try (PgLocalCluster pg = PgLocalCluster.create(PORT)) {
            String jobName = "itpgrestart" + IntegrationSupport.suffix();
            try (Connection setup = pg.connect(0)) {
                IntegrationSupport.execute(setup, "CREATE TABLE t (k INT PRIMARY KEY, a INT)");
                IntegrationSupport.execute(setup, "INSERT INTO t SELECT g, g FROM generate_series(1, 100) g");
            }
            try (IntegrationSupport it = IntegrationSupport.start(config(jobName))) {
                it.startJob(jobName, true);
                it.awaitState(jobName, "STREAMING", 120_000);
                // 一直写：每个事务插一行，源库不可用时重试同一行
                AtomicBoolean stop = new AtomicBoolean();
                AtomicInteger next = new AtomicInteger(101);
                Thread writer = new Thread(() -> write(pg, stop, next), "it-writer");
                writer.start();
                try {
                    for (String mode : new String[]{"fast", "immediate", "fast"}) {
                        IntegrationSupport.sleep(1_000);
                        pg.stop(0, mode);
                        IntegrationSupport.sleep(2_500);
                        pg.start(0);
                        System.out.println("[IT] restarted (" + mode + ")");
                        IntegrationSupport.sleep(1_500);
                        assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name(),
                                it.module().jobManager().require(jobName).lastError());
                    }
                } finally {
                    stop.set(true);
                    writer.join(30_000);
                }
                int rows = next.get() - 1;
                System.out.println("[IT] source rows: " + rows);
                assertTrue(rows > 150, "writer made progress: " + rows);
                try (Connection check = pg.connect(0)) {
                    it.await("target caught up", 60_000, () -> IntegrationSupport.queryInt(check,
                            "SELECT count(*) FROM t") == IntegrationSupport.queryInt(it.duckDb(),
                            "SELECT count(*) FROM " + TARGET));
                    assertEquals(IntegrationSupport.queryInt(check, "SELECT sum(k) FROM t"),
                            IntegrationSupport.queryInt(it.duckDb(), "SELECT sum(k) FROM " + TARGET));
                }
                assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name());
            }
        }
    }

    private static void write(PgLocalCluster pg, AtomicBoolean stop, AtomicInteger next) {
        Connection connection = null;
        while (!stop.get()) {
            try {
                if (connection == null) {
                    connection = pg.connect(0);
                }
                int k = next.get();
                IntegrationSupport.execute(connection, "INSERT INTO t VALUES (" + k + ", " + k + ")"
                        + " ON CONFLICT (k) DO NOTHING");
                next.incrementAndGet();
                IntegrationSupport.sleep(20);
            } catch (Exception e) {
                // 提交结果不确定（崩溃时）：ON CONFLICT 让重试同一行是安全的
                try {
                    if (connection != null) {
                        connection.close();
                    }
                } catch (SQLException ignored) {
                }
                connection = null;
                IntegrationSupport.sleep(200);
            }
        }
        try {
            if (connection != null) {
                connection.close();
            }
        } catch (SQLException ignored) {
        }
    }

    private static String config(String jobName) {
        return """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
                  reconnect:
                    maxAttempts: 30
                    intervalMs: 500
                connections:
                  pg:
                    type: postgres
                    url: "jdbc:postgresql://127.0.0.1:%s/postgres?connectTimeout=3"
                    username: postgres
                    password: "unused"
                    replication:
                      statusIntervalMs: 300
                targets:
                  duck:
                    schema: sync
                jobs:
                  - name: %s
                    source: pg
                    target: duck
                    mode: snapshot+cdc
                    tables:
                      include:
                        - match: "public.t"
                """.formatted(PORT, jobName);
    }
}
