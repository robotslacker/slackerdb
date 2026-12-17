package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 复制槽失效（{@code DBSYNCER-PG-PLAN.md} 第 3 节问题 7）：{@code max_slot_wal_keep_size} 删掉作业还要的 WAL、
 * PG 18 的 {@code idle_replication_slot_timeout}，以及作业运行中（重连间隙）槽被失效。不 resync 重启明确失败并提示
 * resync；resync 删掉失效的槽重建，目标与源库一致。
 *
 * <p>会临时改源库的全局参数（{@code ALTER SYSTEM}），结束时恢复。</p>
 */
@Tag("integration")
class PostgresSlotInvalidationIntegrationTest {

    private static final String TARGET = "\"memory\".\"sync\".\"t\"";

    @Test
    void walRemovedSlotFailsAndResyncRecreatesIt() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_slotwal_" + suffix;
        String jobName = "itpgslotwal" + suffix;
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        Setting keep = Setting.read(pg, "max_slot_wal_keep_size");
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".t (k INT PRIMARY KEY, a INT)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".filler (x TEXT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t SELECT g, g FROM generate_series(1, 10) g");
            fixture = IntegrationSupport.start(config(schema, jobName));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            awaitCount(it, pg, schema, "snapshot");

            // 作业停着时写入，再产生超过 1MB 的 WAL 并做 checkpoint：槽失效，停机期间的行读不到了
            it.stopJob(jobName);
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t SELECT g, g FROM generate_series(11, 20) g");
            setGlobal(pg, "max_slot_wal_keep_size", "'1MB'");
            fillWal(pg, schema);
            IntegrationSupport.execute(pg, "CHECKPOINT");
            assertEquals("wal_removed", invalidation(pg, jobName));
            keep.restore(pg);

            it.startJob(jobName, false);
            String error = it.awaitFailure(jobName, "FAILED", 60_000);
            System.out.println("[IT] " + error);
            assertTrue(error.contains("invalidated") && error.contains("wal_removed")
                    && error.contains("resync=true"), error);

            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            assertEquals(null, invalidation(pg, jobName));
            awaitCount(it, pg, schema, "after resync");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (21, 21)");
            awaitCount(it, pg, schema, "cdc on the new slot");
        } finally {
            keep.restore(pg);
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    @Test
    void idleTimeoutWhileStoppedAndWhileReconnecting() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_slotidle_" + suffix;
        String jobName = "itpgslotidle" + suffix;
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        Setting idle = Setting.read(pg, "idle_replication_slot_timeout");
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".t (k INT PRIMARY KEY, a INT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t SELECT g, g FROM generate_series(1, 10) g");
            fixture = IntegrationSupport.start(config(schema, jobName));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            awaitCount(it, pg, schema, "snapshot");

            // 1. 作业停着超过 idle_replication_slot_timeout，checkpoint 时失效
            it.stopJob(jobName);
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (11, 11)");
            setGlobal(pg, "idle_replication_slot_timeout", "'1s'");
            IntegrationSupport.sleep(2_000);
            IntegrationSupport.execute(pg, "CHECKPOINT");
            assertEquals("idle_timeout", invalidation(pg, jobName));
            idle.restore(pg);
            it.startJob(jobName, false);
            String error = it.awaitFailure(jobName, "FAILED", 60_000);
            System.out.println("[IT] " + error);
            assertTrue(error.contains("idle_timeout") && error.contains("resync=true"), error);
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            awaitCount(it, pg, schema, "after resync");

            // 2. 运行中：断开复制连接，重连间隙（reconnect.intervalMs=4s）槽不活动，被失效；重连时报错
            setGlobal(pg, "idle_replication_slot_timeout", "'1s'");
            IntegrationSupport.execute(pg, "SELECT pg_terminate_backend(active_pid) FROM pg_replication_slots"
                    + " WHERE slot_name = '" + org.slackerdb.dbsyncer.util.ReplicationNames.slot(jobName) + "'");
            IntegrationSupport.sleep(2_000);
            IntegrationSupport.execute(pg, "CHECKPOINT");
            assertEquals("idle_timeout", invalidation(pg, jobName));
            idle.restore(pg);
            error = it.awaitFailure(jobName, "FAILED", 60_000);
            System.out.println("[IT] " + error);
            assertTrue(error.contains("idle_timeout") && error.contains("resync=true"), error);
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (12, 12)");
            awaitCount(it, pg, schema, "cdc after the second resync");
        } finally {
            idle.restore(pg);
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /** 全局参数的原值：在 postgresql.auto.conf 里就写回，否则 RESET。 */
    private record Setting(String name, String value, boolean auto) {
        static Setting read(Connection pg, String name) throws Exception {
            try (Statement statement = pg.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT current_setting('" + name + "'),"
                         + " coalesce(sourcefile, '') LIKE '%postgresql.auto.conf' FROM pg_settings WHERE name = '"
                         + name + "'")) {
                rs.next();
                return new Setting(name, rs.getString(1), rs.getBoolean(2));
            }
        }

        void restore(Connection pg) throws Exception {
            IntegrationSupport.execute(pg, auto ? "ALTER SYSTEM SET " + name + " = '" + value + "'"
                    : "ALTER SYSTEM RESET " + name);
            IntegrationSupport.execute(pg, "SELECT pg_reload_conf()");
        }
    }

    private static void setGlobal(Connection pg, String name, String value) throws Exception {
        IntegrationSupport.execute(pg, "ALTER SYSTEM SET " + name + " = " + value);
        IntegrationSupport.execute(pg, "SELECT pg_reload_conf()");
        IntegrationSupport.sleep(500);
    }

    /** 往作业之外的表写约 80MB 并切换 WAL 段。 */
    private static void fillWal(Connection pg, String schema) throws Exception {
        for (int i = 0; i < 4; i++) {
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".filler SELECT repeat('x', 1000)"
                    + " FROM generate_series(1, 20000)");
            IntegrationSupport.execute(pg, "SELECT pg_switch_wal()");
        }
    }

    private static String invalidation(Connection pg, String jobName) throws Exception {
        try (Statement statement = pg.createStatement();
             ResultSet rs = statement.executeQuery("SELECT invalidation_reason FROM pg_replication_slots"
                     + " WHERE slot_name = '" + org.slackerdb.dbsyncer.util.ReplicationNames.slot(jobName) + "'")) {
            return rs.next() ? rs.getString(1) : "missing";
        }
    }

    private static void awaitCount(IntegrationSupport it, Connection pg, String schema, String when) {
        it.await(when, 60_000, () -> {
            String sql = "SELECT count(*) * 1000 + coalesce(sum(a), 0) FROM ";
            return IntegrationSupport.queryInt(pg, sql + schema + ".t")
                    == IntegrationSupport.queryInt(it.duckDb(), sql + TARGET);
        });
    }

    private static String config(String schema, String jobName) {
        return """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
                  reconnect:
                    intervalMs: 4000
                connections:
                  pg:
                    type: postgres
                    url: "%s"
                    username: %s
                    password: "%s"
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
                        - match: "%s.t"
                """.formatted(PgIt.URL, PgIt.USER, PgIt.PASSWORD, jobName, schema);
    }
}
