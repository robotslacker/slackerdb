package org.slackerdb.dbsyncer.it;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * PostgreSQL 的 {@code lag.seconds}：按源库提交时间计算，追平时为 0。
 *
 * <ul>
 *   <li>刚启动、源库空闲：0（没有新 WAL，靠 {@code pg_stat_replication.sent_lsn} 判断追平）；</li>
 *   <li>事件在缓冲里等攒批：等于该事务在源库提交至今的秒数（不是读到它的本机时间）；</li>
 *   <li>写进目标后：回到 0（walsender 等新 WAL 时发的 keepalive）；</li>
 *   <li>源库持续写作业之外的表：仍是 0，不会因为"最近读到的事务"越来越旧而虚涨；</li>
 *   <li>重启后源库空闲：0；表状态的 {@code last_event_at} 是源库提交时间。</li>
 * </ul>
 */
@Tag("integration")
class PostgresLagIntegrationTest {

    /** 攒批间隔：一行写入会在缓冲里停这么久，期间 lag.seconds 应随源库提交时间增长。 */
    private static final int FLUSH_INTERVAL_MS = 8_000;

    @Test
    void lagSecondsFollowsTheSourceCommitTime() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_lag_" + suffix;
        String jobName = "itpglag" + suffix;
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".t (id BIGINT PRIMARY KEY, v TEXT)");
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".other (id BIGSERIAL PRIMARY KEY, v TEXT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (1, 'seed')");
            fixture = IntegrationSupport.start(config(schema, jobName));
            IntegrationSupport it = fixture;
            it.startJob(jobName, true);
            it.awaitState(jobName, "STREAMING", 120_000);
            it.await("lag.seconds is 0 right after start", 30_000, () -> Long.valueOf(0).equals(lagSeconds(it, jobName)));

            // 源库提交后，事件在缓冲里等下一次定时 flush（固定间隔，等 0 到 FLUSH_INTERVAL_MS）；
            // 等待期间 lag 应等于提交至今的秒数。落在刚好要 flush 的时刻就换一行再来。
            long committedAt = 0;
            long bufferedSamples = 0;
            long id = 1;
            for (int attempt = 1; attempt <= 5 && bufferedSamples == 0; attempt++) {
                id++;
                committedAt = System.currentTimeMillis();
                IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (" + id + ", 'buffered')");
                long expectedRows = id;
                while (IntegrationSupport.queryInt(it.duckDb(), "SELECT count(*) FROM \"memory\".\"sync\".\"t\"")
                        < expectedRows) {
                    long elapsedMs = System.currentTimeMillis() - committedAt;
                    Long seconds = lagSeconds(it, jobName);
                    if (elapsedMs >= 2_000 && IntegrationSupport.queryInt(it.duckDb(),
                            "SELECT count(*) FROM \"memory\".\"sync\".\"t\"") < expectedRows) {
                        long elapsed = elapsedMs / 1000;
                        assertTrue(seconds != null && Math.abs(seconds - elapsed) <= 1,
                                "lag.seconds while row " + expectedRows + " is buffered: " + seconds
                                        + ", elapsed since commit " + elapsed + " s");
                        bufferedSamples++;
                    }
                    assertTrue(elapsedMs < 30_000, "row " + expectedRows + " was never written");
                    IntegrationSupport.sleep(250);
                }
                System.out.println("[IT] attempt " + attempt + ": " + bufferedSamples
                        + " lag samples taken 2 s or more after the commit while the row was buffered");
            }
            assertTrue(bufferedSamples > 0, "every row was flushed within 2 s; no buffered sample");
            long rows = id;
            it.await("lag.seconds back to 0", 30_000, () -> Long.valueOf(0).equals(lagSeconds(it, jobName)));

            // 表状态的事件时间是源库提交时间
            long lastEventAt;
            try (Statement statement = it.duckDb().createStatement();
                 ResultSet rs = statement.executeQuery("SELECT last_event_at FROM memory.sysaux.\"v$dbsync_table\""
                         + " WHERE job_name = '" + jobName + "' AND source_table = 't'")) {
                assertTrue(rs.next());
                lastEventAt = rs.getTimestamp(1).getTime();
            }
            System.out.println("[IT] last_event_at - local commit time: " + (lastEventAt - committedAt) + " ms");
            assertTrue(Math.abs(lastEventAt - committedAt) < 1_000,
                    "last_event_at should be the source commit time, was " + (lastEventAt - committedAt) + " ms off");

            // 源库持续写作业之外的表：WAL 在前进、但没有作业的事务，lag 仍是 0
            AtomicBoolean writing = new AtomicBoolean(true);
            Thread writer = new Thread(() -> {
                try (Connection connection = PgIt.connect(); Statement statement = connection.createStatement()) {
                    while (writing.get()) {
                        statement.execute("INSERT INTO " + schema + ".other (v) VALUES ('noise')");
                        Thread.sleep(5);
                    }
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, "it-pg-noise");
            writer.start();
            List<Long> samples = new ArrayList<>();
            try {
                for (int i = 0; i < 8; i++) {
                    IntegrationSupport.sleep(1_000);
                    samples.add(lagSeconds(it, jobName));
                }
            } finally {
                writing.set(false);
                writer.join(10_000);
            }
            System.out.println("[IT] lag.seconds under writes to an unsynced table: " + samples);
            assertTrue(samples.stream().allMatch(s -> s != null && s <= 1),
                    "lag.seconds must not grow while the source only writes other tables: " + samples);

            // 重启后源库空闲：没有新 WAL，keepalive 不推进 LSN，靠 sent_lsn 判断
            it.stopJob(jobName);
            it.startJob(jobName, false);
            it.awaitState(jobName, "STREAMING", 60_000);
            it.await("lag.seconds is 0 after a restart on an idle source", 30_000,
                    () -> Long.valueOf(0).equals(lagSeconds(it, jobName)));

            // 作业停着时提交的事务：启动后才读到，lag 仍从源库提交时刻算起（不是读到它的本机时间）
            it.stopJob(jobName);
            long backlogCommittedAt = System.currentTimeMillis();
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (100, 'backlog')");
            IntegrationSupport.sleep(6_000);
            it.startJob(jobName, false);
            it.awaitState(jobName, "STREAMING", 60_000);
            it.await("backlog row read", 30_000, () -> {
                Long seconds = lagSeconds(it, jobName);
                return seconds != null && seconds > 0;
            });
            Long backlog = lagSeconds(it, jobName);
            long backlogElapsed = (System.currentTimeMillis() - backlogCommittedAt) / 1000;
            System.out.println("[IT] lag.seconds for a backlog row: " + backlog + " (elapsed since commit "
                    + backlogElapsed + " s)");
            assertTrue(backlog >= 6 && backlog <= backlogElapsed + 1,
                    "lag.seconds for a row committed while the job was stopped: " + backlog);
            it.await("backlog row written", 30_000, () -> IntegrationSupport.queryInt(it.duckDb(),
                    "SELECT count(*) FROM \"memory\".\"sync\".\"t\"") == rows + 1);
            it.await("lag.seconds back to 0 after the backlog", 30_000,
                    () -> Long.valueOf(0).equals(lagSeconds(it, jobName)));
        } finally {
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    private static Long lagSeconds(IntegrationSupport it, String jobName) {
        JSONObject lag = it.module().jobManager().require(jobName).status().getJSONObject("lag");
        return lag == null ? null : lag.getLong("seconds");
    }

    private static String config(String schema, String jobName) {
        return """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: %d
                connections:
                  pg:
                    type: postgres
                    url: "%s"
                    username: %s
                    password: "%s"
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
                """.formatted(FLUSH_INTERVAL_MS, PgIt.URL, PgIt.USER, PgIt.PASSWORD, jobName, schema);
    }
}
