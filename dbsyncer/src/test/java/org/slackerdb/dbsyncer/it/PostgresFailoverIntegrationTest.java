package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 主备切换（{@code DBSYNCER-PG-PLAN.md} 第 3 节问题 8）：PG 17 起逻辑复制槽可以设 {@code failover}，由备库的
 * {@code sync_replication_slots} 同步过去；提升备库后新主库上有这个槽，作业不 resync 按检查点续传。
 *
 * <p>测试自己 initdb 一主一备（本机临时目录，端口 {@code dbsyncer.it.pg.failover.ports}，默认 5420/5421），结束时删掉。
 * 需要 PG 18 的命令目录 {@code dbsyncer.it.pg.bin}（initdb、pg_ctl、pg_basebackup），没配时跳过。</p>
 */
@Tag("integration")
class PostgresFailoverIntegrationTest {

    private static final String[] PORTS = IntegrationSupport.property("dbsyncer.it.pg.failover.ports", "5420,5421")
            .split(",");
    private static final String TARGET = "\"memory\".\"sync\".\"t\"";

    @BeforeAll
    static void requireBinaries() {
        Assumptions.assumeTrue(PgLocalCluster.available(), "dbsyncer.it.pg.bin is not set");
    }

    /** failover 槽：切换后在新主库上续传，切换前已写进目标、但备库上的槽还没跟上的事务不重复。 */
    @Test
    @SuppressWarnings("try") // 停主库之前要先关掉 primary
    void failoverSlotResumesOnThePromotedStandby() throws Exception {
        try (PgLocalCluster rig = PgLocalCluster.create(PORTS[0], PORTS[1])) {
            String jobName = "itpgfo" + IntegrationSupport.suffix();
            String slot = org.slackerdb.dbsyncer.util.ReplicationNames.slot(jobName);
            try (Connection primary = rig.connect(0)) {
                IntegrationSupport.execute(primary, "CREATE TABLE t (k INT PRIMARY KEY, a INT)");
                IntegrationSupport.execute(primary, "INSERT INTO t SELECT g, g FROM generate_series(1, 100) g");
                try (IntegrationSupport it = IntegrationSupport.start(config(rig, jobName, true))) {
                    it.startJob(jobName, true);
                    it.awaitState(jobName, "STREAMING", 120_000);
                    assertEquals("t", text(primary, "SELECT failover FROM pg_replication_slots WHERE slot_name = '"
                            + slot + "'"));
                    IntegrationSupport.execute(primary, "INSERT INTO t SELECT g, g FROM generate_series(101, 200) g");
                    awaitSame(it, primary, "before failover");
                    // 等备库上的槽同步到作业已确认的位置
                    String confirmed = text(primary, "SELECT confirmed_flush_lsn FROM pg_replication_slots"
                            + " WHERE slot_name = '" + slot + "'");
                    try (Connection standby = rig.connect(1)) {
                        it.await("slot synced to the standby", 120_000, () -> "t".equals(text(standby,
                                "SELECT synced AND confirmed_flush_lsn >= '" + confirmed + "'::pg_lsn"
                                        + " FROM pg_replication_slots WHERE slot_name = '" + slot + "'")));
                    }
                    // 切换前再写一批：目标里有，备库上的槽多半还停在上面的位置
                    IntegrationSupport.execute(primary, "UPDATE t SET a = -a WHERE k <= 50");
                    IntegrationSupport.execute(primary, "INSERT INTO t SELECT g, g FROM generate_series(201, 250) g");
                    awaitSame(it, primary, "written just before failover");
                    primary.close();
                    // 快速关机要等 walsender 确认关机检查点：作业空闲时也要确认 keepalive 的位置，否则卡到 wal_sender_timeout
                    long stopStart = System.currentTimeMillis();
                    rig.stop(0);
                    long stopMs = System.currentTimeMillis() - stopStart;
                    System.out.println("[IT] primary stopped in " + stopMs + " ms");
                    assertTrue(stopMs < 10_000, "fast shutdown took " + stopMs + " ms");
                    rig.promote(1);
                    try (Connection promoted = rig.connect(1)) {
                        IntegrationSupport.execute(promoted, "INSERT INTO t SELECT g, g FROM generate_series(251, 300) g");
                        IntegrationSupport.execute(promoted, "DELETE FROM t WHERE k BETWEEN 60 AND 69");
                        awaitSame(it, promoted, "after failover");
                        assertEquals("STREAMING", it.module().jobManager().require(jobName).state().name());
                        assertEquals(290, IntegrationSupport.queryInt(it.duckDb(), "SELECT count(*) FROM " + TARGET));
                    }
                }
            }
        }
    }

    /** 没设 failover 的槽：新主库上没有它，作业失败并提示 resync；resync 后在新主库上建槽继续。 */
    @Test
    @SuppressWarnings("try") // 停主库之前要先关掉 primary
    void nonFailoverSlotFailsClearlyAfterPromotion() throws Exception {
        try (PgLocalCluster rig = PgLocalCluster.create(PORTS[0], PORTS[1])) {
            String jobName = "itpgnofo" + IntegrationSupport.suffix();
            try (Connection primary = rig.connect(0)) {
                IntegrationSupport.execute(primary, "CREATE TABLE t (k INT PRIMARY KEY, a INT)");
                IntegrationSupport.execute(primary, "INSERT INTO t SELECT g, g FROM generate_series(1, 100) g");
                try (IntegrationSupport it = IntegrationSupport.start(config(rig, jobName, false))) {
                    it.startJob(jobName, true);
                    it.awaitState(jobName, "STREAMING", 120_000);
                    awaitSame(it, primary, "before failover");
                    primary.close();
                    rig.stop(0);
                    rig.promote(1);
                    String error = it.awaitFailure(jobName, "FAILED", 120_000);
                    System.out.println("[IT] " + error);
                    assertTrue(error.contains("does not exist") && error.contains("failover")
                            && error.contains("resync=true"), error);
                    try (Connection promoted = rig.connect(1)) {
                        IntegrationSupport.execute(promoted, "INSERT INTO t VALUES (101, 101)");
                        it.startJob(jobName, true);
                        it.awaitState(jobName, "STREAMING", 120_000);
                        IntegrationSupport.execute(promoted, "INSERT INTO t VALUES (102, 102)");
                        awaitSame(it, promoted, "after resync on the new primary");
                    }
                }
            }
        }
    }

    private static void awaitSame(IntegrationSupport it, Connection pg, String when) {
        String sql = "SELECT count(*) * 1000000 + coalesce(sum(a), 0) FROM ";
        it.await(when, 120_000, () -> IntegrationSupport.queryInt(pg, sql + "t")
                == IntegrationSupport.queryInt(it.duckDb(), sql + TARGET));
    }

    private static String text(Connection connection, String sql) throws Exception {
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    private static String config(PgLocalCluster rig, String jobName, boolean failover) {
        return """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
                  reconnect:
                    maxAttempts: 60
                    intervalMs: 1000
                connections:
                  pg:
                    type: postgres
                    url: "jdbc:postgresql://127.0.0.1:%s,127.0.0.1:%s/postgres?targetServerType=primary&connectTimeout=3"
                    username: postgres
                    password: "unused"
                    replication:
                      statusIntervalMs: 300
                      failover: %s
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
                """.formatted(PORTS[0], PORTS[1], failover, jobName);
    }
}
