package org.slackerdb.dbsyncer.it;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * resync 的快照与复制起点必须对齐：快照里有的事务增量不能再来一次，快照里没有的事务增量必须补上。
 *
 * <p>几个写线程持续做单行提交（{@code synchronous_commit} 默认开启：提交记录写进 WAL 后要等刷盘才对外可见，
 * 这段时间里建立的快照看不到它），期间对作业反复 resync。写线程停下、增量追平后逐个 id 比较源与目标：
 * 不能缺（快照没看到、增量又从它之后开始）也不能重复（快照看到了、增量又重放一次）。</p>
 */
@Tag("integration")
class PostgresSnapshotConsistencyIntegrationTest {

    private static final int WRITERS = IntegrationSupport.intProperty("dbsyncer.it.pg.consistency.writers", 8);
    private static final int ROUNDS = IntegrationSupport.intProperty("dbsyncer.it.pg.consistency.rounds", 6);

    @Test
    void resyncUnderConcurrentCommitsNeitherLosesNorRepeatsRows() throws Exception {
        String suffix = IntegrationSupport.suffix();
        String schema = "it_snap_" + suffix;
        String jobName = "itpgsnap" + suffix;
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        AtomicBoolean writing = new AtomicBoolean(true);
        AtomicLong commits = new AtomicLong();
        List<Thread> writers = new ArrayList<>();
        List<Throwable> writerErrors = new java.util.concurrent.CopyOnWriteArrayList<>();
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".t (id BIGSERIAL PRIMARY KEY, w INTEGER, v TEXT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t (w, v) SELECT 0, 'seed' FROM generate_series(1, 1000)");

            for (int w = 0; w < WRITERS; w++) {
                int writer = w + 1;
                Thread thread = new Thread(() -> {
                    try (Connection connection = PgIt.connect(); Statement statement = connection.createStatement()) {
                        while (writing.get()) {
                            statement.execute("INSERT INTO " + schema + ".t (w, v) VALUES (" + writer + ", 'x')");
                            commits.incrementAndGet();
                            // 限速：每个写线程约 500 次提交/秒，不让目标永远追不上
                            Thread.sleep(2);
                        }
                    } catch (Throwable e) {
                        writerErrors.add(e);
                    }
                }, "it-pg-writer-" + writer);
                thread.start();
                writers.add(thread);
            }

            fixture = IntegrationSupport.start(config(schema, jobName));
            IntegrationSupport started = fixture;
            for (int round = 1; round <= ROUNDS; round++) {
                started.startJob(jobName, true);
                started.awaitState(jobName, "STREAMING", 120_000);
                IntegrationSupport.sleep(1_500);
                started.stopJob(jobName);
                System.out.println("[IT] round " + round + " done, source commits so far " + commits.get());
            }
            started.startJob(jobName, false);
            started.awaitState(jobName, "STREAMING", 120_000);
            IntegrationSupport.sleep(1_000);

            writing.set(false);
            for (Thread thread : writers) {
                thread.join(30_000);
            }
            assertTrue(writerErrors.isEmpty(), "writer failed: " + writerErrors);
            long sourceRows = IntegrationSupport.queryInt(pg, "SELECT count(*) FROM " + schema + ".t");
            System.out.println("[IT] writers stopped, source rows " + sourceRows);
            // 增量追平：目标行数不再变化且不少于源
            started.await("target caught up", 120_000, () -> targetRows(started) >= sourceRows);
            IntegrationSupport.sleep(2_000);

            TreeSet<Long> source = ids(pg, "SELECT id FROM " + schema + ".t");
            List<Long> target = new ArrayList<>();
            try (Statement statement = started.duckDb().createStatement();
                 ResultSet rs = statement.executeQuery("SELECT id FROM \"memory\".\"sync\".\"t\"")) {
                while (rs.next()) {
                    target.add(rs.getLong(1));
                }
            }
            TreeSet<Long> targetSet = new TreeSet<>(target);
            TreeSet<Long> missing = new TreeSet<>(source);
            missing.removeAll(targetSet);
            TreeSet<Long> extra = new TreeSet<>(targetSet);
            extra.removeAll(source);
            long duplicates = target.size() - targetSet.size();
            System.out.println("[IT] source rows " + source.size() + ", target rows " + target.size()
                    + ", missing " + missing.size() + ", extra " + extra.size() + ", duplicate rows " + duplicates
                    + ", resync rounds " + ROUNDS + ", writers " + WRITERS);
            assertEquals(0, missing.size(), "rows lost by the snapshot/replication gap: " + head(missing));
            assertEquals(0, duplicates, "rows applied twice");
            assertEquals(0, extra.size(), "rows that are not in the source: " + head(extra));
        } finally {
            writing.set(false);
            for (Thread thread : writers) {
                thread.join(30_000);
            }
            if (fixture != null) {
                fixture.close();
            }
            PgIt.dropReplication(pg, jobName);
            IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            pg.close();
        }
    }

    /**
     * 确定性地复现对齐缺口：提交记录已写进 WAL、但事务还没对新快照可见。
     *
     * <p>PostgreSQL 在提交记录刷盘之后、事务对外可见之前等同步备库确认。把 {@code synchronous_standby_names}
     * 指向一个不存在的备库，让一个写会话用 {@code synchronous_commit=on} 提交：它的提交记录在 WAL 里，
     * 但一直不可见，直到取消等待（取消后事务在本地已提交，变得可见）。其余会话用 {@code local}，不受影响。</p>
     *
     * <p>按 {@code pg_current_wal_lsn()} 取快照点时，这行既不在快照里，增量又从它之后开始，永远丢失。
     * 正确的实现在建快照时等这个事务结束，所以要在 resync 进行中把它放行。</p>
     *
     * <p>会改服务器级设置（ALTER SYSTEM），结束时恢复；共用测试库上可用
     * {@code -Ddbsyncer.it.pg.alterSystem=false} 跳过。</p>
     */
    @Test
    void snapshotWaitsForACommitThatIsInWalButNotYetVisible() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Boolean.parseBoolean(IntegrationSupport.property("dbsyncer.it.pg.alterSystem", "true")),
                "dbsyncer.it.pg.alterSystem=false");
        String suffix = IntegrationSupport.suffix();
        String schema = "it_snapgap_" + suffix;
        String jobName = "itpgsnapgap" + suffix;
        Connection pg = PgIt.connect();
        IntegrationSupport fixture = null;
        Thread stalled = null;
        try {
            IntegrationSupport.execute(pg, "CREATE SCHEMA " + schema);
            IntegrationSupport.execute(pg, "CREATE TABLE " + schema + ".t (id BIGINT PRIMARY KEY, v TEXT)");
            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (1, 'seed')");
            fixture = IntegrationSupport.start(config(schema, jobName));
            IntegrationSupport started = fixture;
            started.startJob(jobName, true);
            started.awaitState(jobName, "STREAMING", 120_000);
            started.stopJob(jobName);

            IntegrationSupport.execute(pg, "ALTER SYSTEM SET synchronous_commit = 'local'");
            IntegrationSupport.execute(pg, "ALTER SYSTEM SET synchronous_standby_names = 'dbsyncer_it_no_such_standby'");
            IntegrationSupport.execute(pg, "SELECT pg_reload_conf()");
            IntegrationSupport.sleep(500);

            java.util.concurrent.atomic.AtomicInteger stalledPid = new java.util.concurrent.atomic.AtomicInteger();
            List<Throwable> stalledErrors = new java.util.concurrent.CopyOnWriteArrayList<>();
            stalled = new Thread(() -> {
                try (Connection connection = PgIt.connect(); Statement statement = connection.createStatement()) {
                    try (ResultSet rs = statement.executeQuery("SELECT pg_backend_pid()")) {
                        rs.next();
                        stalledPid.set(rs.getInt(1));
                    }
                    statement.execute("SET synchronous_commit = on");
                    // 提交记录刷盘后在这里等一个不存在的备库；取消后返回一个 WARNING，事务已在本地提交
                    statement.execute("INSERT INTO " + schema + ".t VALUES (2, 'in wal, not visible')");
                } catch (Throwable e) {
                    stalledErrors.add(e);
                }
            }, "it-pg-stalled-commit");
            stalled.start();
            started.await("stalled commit waiting for the standby", 30_000, () -> stalledPid.get() > 0
                    && IntegrationSupport.queryInt(pg, "SELECT count(*) FROM pg_stat_activity WHERE pid = "
                    + stalledPid.get() + " AND wait_event = 'SyncRep'") == 1);
            assertEquals(1, IntegrationSupport.queryInt(pg, "SELECT count(*) FROM " + schema + ".t"),
                    "the stalled row must not be visible yet");

            // resync 进行中放行：正确实现此时在等这个事务结束；旧实现早已取完快照点
            Thread release = new Thread(() -> {
                IntegrationSupport.sleep(3_000);
                try {
                    IntegrationSupport.execute(pg, "SELECT pg_cancel_backend(" + stalledPid.get() + ")");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }, "it-pg-release");
            release.start();
            started.startJob(jobName, true);
            started.awaitState(jobName, "STREAMING", 120_000);
            release.join(30_000);
            stalled.join(30_000);
            assertEquals(2, IntegrationSupport.queryInt(pg, "SELECT count(*) FROM " + schema + ".t"),
                    "the stalled commit is visible after the cancel");

            IntegrationSupport.execute(pg, "INSERT INTO " + schema + ".t VALUES (3, 'after')");
            started.await("row 3 replicated", 60_000, () -> IntegrationSupport.queryInt(started.duckDb(),
                    "SELECT count(*) FROM \"memory\".\"sync\".\"t\" WHERE id = 3") == 1);
            TreeSet<Long> target = ids(started.duckDb(), "SELECT id FROM \"memory\".\"sync\".\"t\"");
            System.out.println("[IT] target ids after the stalled commit: " + target + ", stalled writer: "
                    + stalledErrors);
            assertEquals(new TreeSet<>(List.of(1L, 2L, 3L)), target,
                    "a commit that was in WAL but not visible at snapshot time was lost");
        } finally {
            try {
                IntegrationSupport.execute(pg, "ALTER SYSTEM RESET synchronous_standby_names");
                IntegrationSupport.execute(pg, "ALTER SYSTEM RESET synchronous_commit");
                IntegrationSupport.execute(pg, "SELECT pg_reload_conf()");
            } finally {
                if (stalled != null) {
                    stalled.join(30_000);
                }
                if (fixture != null) {
                    fixture.close();
                }
                PgIt.dropReplication(pg, jobName);
                IntegrationSupport.execute(pg, "DROP SCHEMA IF EXISTS " + schema + " CASCADE");
                pg.close();
            }
        }
    }

    private static long targetRows(IntegrationSupport fixture) throws Exception {
        return IntegrationSupport.queryInt(fixture.duckDb(), "SELECT count(*) FROM \"memory\".\"sync\".\"t\"");
    }

    private static TreeSet<Long> ids(Connection connection, String sql) throws Exception {
        TreeSet<Long> result = new TreeSet<>();
        try (Statement statement = connection.createStatement(); ResultSet rs = statement.executeQuery(sql)) {
            while (rs.next()) {
                result.add(rs.getLong(1));
            }
        }
        return result;
    }

    private static String head(TreeSet<Long> values) {
        return values.stream().limit(20).toList() + (values.size() > 20 ? " …" : "");
    }

    private static String config(String schema, String jobName) {
        return """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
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
                """.formatted(PgIt.URL, PgIt.USER, PgIt.PASSWORD, jobName, schema);
    }
}
