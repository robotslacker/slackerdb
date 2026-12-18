package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.postgresql.PGProperty;
import org.postgresql.replication.LogSequenceNumber;
import org.postgresql.replication.PGReplicationStream;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 复制槽被另一个连接占着（{@code DBSYNCER-PG-PLAN.md} 第 20 节）：集群换主时，被冻住（SIGSTOP、长 GC、网络分区）的旧主节点
 * 的复制连接还挂着，PostgreSQL 要等 {@code wal_sender_timeout} 才断开它。
 *
 * <p>这里用一个 {@code application_name} 与作业相同、开始复制后不再读的连接模拟它：新的一次运行终止它、接着同步；
 * 占用者是别的程序时不终止，重试用完后报出占用者。</p>
 */
@Tag("integration")
class PostgresSlotTakeoverIntegrationTest {

    @Test
    void anEarlierConnectionOfTheJobIsTakenOver() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_slottake_" + suffix;
        String jobName = "itpgslottake" + suffix;
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".t (k INT PRIMARY KEY, a INT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (1, 1)");
            fixture = IntegrationSupport.start(config(schema, jobName));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            it.stopJob(jobName);

            // 1. 本作业以前的连接（旧主节点）占着槽：终止它，接着同步停机期间的写入
            try (Holder frozen = Holder.start(pg, jobName, "slackerdb-dbsyncer/" + jobName)) {
                IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (2, 2)");
                long started = System.currentTimeMillis();
                it.startJob(jobName, false);
                it.awaitState(jobName, "STREAMING", 30_000);
                it.await("row written while the slot was held", 30_000, () -> IntegrationSupport.queryInt(it.duckDb(),
                        "SELECT count(*) FROM \"memory\".\"sync\".\"t\"") == 2);
                long took = System.currentTimeMillis() - started;
                System.out.println("[IT] took the slot over in " + took + " ms");
                assertTrue(took < 20_000, "took " + took + " ms, wal_sender_timeout was not needed");
                assertEquals(0, IntegrationSupport.queryInt(pg, "SELECT count(*) FROM pg_stat_activity WHERE pid = "
                        + frozen.pid), "the earlier connection was terminated");
            }
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (3, 3)");
            it.await("streaming after the take-over", 30_000, () -> IntegrationSupport.queryInt(it.duckDb(),
                    "SELECT count(*) FROM \"memory\".\"sync\".\"t\"") == 3);
            it.stopJob(jobName);

            // 2. 别的程序占着槽：不终止它；重试用完后失败，报出占用者
            try (Holder other = Holder.start(pg, jobName, "someone-else")) {
                it.startJob(jobName, false);
                String error = it.awaitFailure(jobName, "FAILED", 60_000);
                System.out.println("[IT] " + error);
                assertTrue(error.contains("is in use by PID " + other.pid) && error.contains("someone-else"), error);
                assertEquals(1, IntegrationSupport.queryInt(pg, "SELECT count(*) FROM pg_stat_activity WHERE pid = "
                        + other.pid), "a reader that is not this job is left alone");
            }
            it.startJob(jobName, false);
            it.awaitState(jobName, "STREAMING", 30_000);
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /** 开始复制后不再读：服务端的 walsender 一直占着槽。 */
    private static final class Holder implements AutoCloseable {
        final Connection connection;
        final PGReplicationStream stream;
        final int pid;

        private Holder(Connection connection, PGReplicationStream stream, int pid) {
            this.connection = connection;
            this.stream = stream;
            this.pid = pid;
        }

        static Holder start(Connection pg, String jobName, String applicationName) throws Exception {
            String slot = org.slackerdb.dbsyncer.util.ReplicationNames.slot(jobName);
            String lsn = IntegrationSupport.queryString(pg, "SELECT confirmed_flush_lsn FROM pg_replication_slots"
                    + " WHERE slot_name = '" + slot + "'");
            Properties properties = new Properties();
            PGProperty.USER.set(properties, PgIt.USER);
            PGProperty.PASSWORD.set(properties, PgIt.PASSWORD);
            PGProperty.REPLICATION.set(properties, "database");
            PGProperty.ASSUME_MIN_SERVER_VERSION.set(properties, "9.4");
            PGProperty.PREFER_QUERY_MODE.set(properties, "simple");
            PGProperty.APPLICATION_NAME.set(properties, applicationName);
            Connection connection = DriverManager.getConnection(PgIt.URL, properties);
            PGConnection replication = connection.unwrap(PGConnection.class);
            PGReplicationStream stream = replication.getReplicationAPI().replicationStream().logical()
                    .withSlotName(slot)
                    .withSlotOption("proto_version", 1)
                    .withSlotOption("publication_names",
                            org.slackerdb.dbsyncer.util.ReplicationNames.publication(jobName))
                    .withStartPosition(LogSequenceNumber.valueOf(lsn))
                    .withStatusInterval(1, TimeUnit.HOURS)
                    .start();
            return new Holder(connection, stream, replication.getBackendPID());
        }

        @Override
        public void close() {
            try {
                connection.close();
            } catch (Exception ignored) {
                // 已被终止
            }
        }
    }

    private static String config(String schema, String jobName) {
        return """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
                  reconnect:
                    maxAttempts: 3
                    intervalMs: 500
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
