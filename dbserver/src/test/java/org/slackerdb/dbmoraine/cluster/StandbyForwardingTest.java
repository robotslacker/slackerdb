package org.slackerdb.dbmoraine.cluster;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbmoraine.lease.LeaderInfo;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** StandBy 把整条连接转发到主节点：用一个真实的 {@link DBInstance} 当主节点，租约视图由测试给定。 */
class StandbyForwardingTest {

    private static final Logger LOG = LoggerFactory.getLogger(StandbyForwardingTest.class);
    private static DBInstance primary;
    private static String primaryAddress;

    @BeforeAll
    static void startPrimary() throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setData("standbyforwarding");
        cfg.setSqlHistory("OFF");
        primary = new DBInstance(cfg);
        primary.start();
        primaryAddress = "127.0.0.1:" + cfg.getPort();
    }

    @AfterAll
    static void stopPrimary() throws Exception {
        primary.stop();
    }

    private static StandbyListener standby(AtomicReference<LeaderInfo> view, Duration wait) throws Exception {
        return new StandbyListener("127.0.0.1", 0, () -> Optional.ofNullable(view.get()), "standby-1", wait, LOG);
    }

    private static Connection connect(StandbyListener standby) throws SQLException {
        Properties p = new Properties();
        p.setProperty("connectTimeout", "20");
        p.setProperty("socketTimeout", "20");
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + standby.port() + "/standbyforwarding", p);
    }

    private static LeaderInfo leaderAt(long term, String address) {
        return new LeaderInfo(term, "primary-1", address);
    }

    @Test
    void a_session_through_the_standby_runs_on_the_primary() throws Exception {
        AtomicReference<LeaderInfo> view = new AtomicReference<>(leaderAt(1, primaryAddress));
        try (StandbyListener standby = standby(view, Duration.ofSeconds(2));
             Connection c = connect(standby)) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                s.execute("create temp table t(i int)");
                s.execute("insert into t select * from range(100)");
                try (var ps = c.prepareStatement("select sum(i) from t where i < ?")) {
                    ps.setInt(1, 10);
                    try (ResultSet r = ps.executeQuery()) {
                        assertTrue(r.next());
                        assertEquals(45, r.getLong(1));
                    }
                }
            }
            c.commit();
            assertEquals(1, standby.forwardedCount());
        }
    }

    @Test
    void with_no_primary_a_new_connection_waits_then_gets_57p03() throws Exception {
        AtomicReference<LeaderInfo> view = new AtomicReference<>();
        try (StandbyListener standby = standby(view, Duration.ofMillis(500))) {
            long started = System.nanoTime();
            SQLException e = assertThrows(SQLException.class, () -> connect(standby));
            long waitedMs = (System.nanoTime() - started) / 1_000_000;
            assertEquals("57P03", e.getSQLState(), e.getMessage());
            assertTrue(waitedMs >= 450, "waited " + waitedMs + " ms");
        }
    }

    @Test
    void a_connection_waiting_for_a_primary_goes_through_once_one_is_known() throws Exception {
        AtomicReference<LeaderInfo> view = new AtomicReference<>();
        try (StandbyListener standby = standby(view, Duration.ofSeconds(5))) {
            CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS)
                    .execute(() -> view.set(leaderAt(1, primaryAddress)));
            try (Connection c = connect(standby); Statement s = c.createStatement(); ResultSet r = s.executeQuery("select 7")) {
                assertTrue(r.next());
                assertEquals(7, r.getInt(1));
            }
        }
    }

    @Test
    void an_unreachable_primary_that_still_renews_is_refused_at_once() throws Exception {
        // 节点间断网：租约刚续过，但主节点地址连不上 → 不等 forward_wait，立即 57P03
        int closedPort;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }
        AtomicReference<LeaderInfo> view = new AtomicReference<>(
                new LeaderInfo(4, "primary-1", "127.0.0.1:" + closedPort, 300));
        try (StandbyListener standby = standby(view, Duration.ofSeconds(10))) {
            long started = System.nanoTime();
            SQLException e = assertThrows(SQLException.class, () -> connect(standby));
            long tookMs = (System.nanoTime() - started) / 1_000_000;
            assertEquals("57P03", e.getSQLState());
            assertTrue(e.getMessage().contains("connect to it directly"), e.getMessage());
            assertTrue(tookMs < 2_000, "took " + tookMs + " ms");
        }
    }

    @Test
    void refusals_are_logged_with_the_reason_once_per_interval_and_recovery_is_reported() throws Exception {
        int closedPort;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("standby-refusals");
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        AtomicReference<LeaderInfo> view = new AtomicReference<>(
                new LeaderInfo(4, "primary-1", "127.0.0.1:" + closedPort, 300));
        try (StandbyListener standby = new StandbyListener("127.0.0.1", 0, () -> Optional.ofNullable(view.get()),
                "standby-1", Duration.ofSeconds(10), logger)) {
            for (int i = 0; i < 3; i++) {
                assertEquals("57P03", assertThrows(SQLException.class, () -> connect(standby)).getSQLState());
            }
            var warns = appender.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage).toList();
            assertEquals(1, warns.size(), warns.toString());
            assertTrue(warns.get(0).contains("is unreachable"), warns.get(0));
            assertTrue(warns.get(0).contains("lease view: term 4, holder primary-1 at 127.0.0.1:" + closedPort),
                    warns.get(0));

            view.set(leaderAt(5, primaryAddress));
            try (Connection c = connect(standby); Statement s = c.createStatement()) {
                s.execute("select 1");
            }
            var infos = appender.list.stream().filter(e -> e.getLevel() == ch.qos.logback.classic.Level.INFO)
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .filter(m -> m.contains("forwards again")).toList();
            assertEquals(1, infos.size(), appender.list.toString());
            assertTrue(infos.get(0).contains("after refusing 3 connection(s)"), infos.get(0));
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    void a_node_that_cannot_read_the_lease_says_so_to_the_client() throws Exception {
        // 本节点读不到租约（例如凭据不对）：客户端看到的原因不是笼统的"没有主节点"，而是本节点的问题
        try (StandbyListener standby = new StandbyListener("127.0.0.1", 0, Optional::empty,
                () -> Optional.of("this node cannot read the lease store (3 failed requests in 2000 ms: signature mismatch)"),
                "standby-1", Duration.ofMillis(300), LOG)) {
            SQLException e = assertThrows(SQLException.class, () -> connect(standby));
            assertEquals("57P03", e.getSQLState());
            assertTrue(e.getMessage().contains("no primary is known: this node cannot read the lease store"), e.getMessage());
            assertTrue(e.getMessage().contains("signature mismatch"), e.getMessage());
        }
        try (StandbyListener standby = new StandbyListener("127.0.0.1", 0, Optional::empty, Optional::empty,
                "standby-1", Duration.ofMillis(300), LOG)) {
            SQLException e = assertThrows(SQLException.class, () -> connect(standby));
            assertTrue(e.getMessage().contains("no primary is known; retry shortly"), e.getMessage());
        }
    }

    @Test
    void an_unreachable_primary_whose_lease_went_quiet_is_waited_for() throws Exception {
        // 主节点崩溃：租约不再变化 → 继续等（这里等满 600 ms 后回 57P03）
        int closedPort;
        try (java.net.ServerSocket probe = new java.net.ServerSocket(0)) {
            closedPort = probe.getLocalPort();
        }
        AtomicReference<LeaderInfo> view = new AtomicReference<>(
                new LeaderInfo(4, "primary-1", "127.0.0.1:" + closedPort, 3_000));
        try (StandbyListener standby = standby(view, Duration.ofMillis(600))) {
            long started = System.nanoTime();
            SQLException e = assertThrows(SQLException.class, () -> connect(standby));
            long tookMs = (System.nanoTime() - started) / 1_000_000;
            assertEquals("57P03", e.getSQLState());
            assertTrue(tookMs >= 550, "took " + tookMs + " ms");
        }
    }

    @Test
    void a_standby_does_not_forward_to_itself() throws Exception {
        AtomicReference<LeaderInfo> view = new AtomicReference<>(new LeaderInfo(3, "standby-1", primaryAddress));
        try (StandbyListener standby = standby(view, Duration.ofMillis(300))) {
            SQLException e = assertThrows(SQLException.class, () -> connect(standby));
            assertEquals("57P03", e.getSQLState());
            assertTrue(e.getMessage().contains("taking over"), e.getMessage());
        }
    }

    @Test
    void a_forwarded_connection_is_not_forwarded_again() throws Exception {
        // B 以为 A 是主节点，而 A 只是 StandBy（视图不一致）：A 必须拒绝，而不是再转发出去
        AtomicReference<LeaderInfo> viewOfA = new AtomicReference<>(leaderAt(1, primaryAddress));
        try (StandbyListener a = standby(viewOfA, Duration.ofSeconds(2));
             StandbyListener b = new StandbyListener("127.0.0.1", 0,
                     () -> Optional.of(new LeaderInfo(1, "standby-1", "127.0.0.1:" + a.port())), "standby-2",
                     Duration.ofSeconds(2), LOG)) {
            SQLException e = assertThrows(SQLException.class, () -> connect(b));
            assertEquals("57P03", e.getSQLState());
            // B 把 A 的拒绝当作「暂无可用主节点」，等满自己的时限后回 57P03
            assertTrue(e.getMessage().contains("which is not the primary"), e.getMessage());
            assertEquals(0, a.forwardedCount());
        }
    }

    @Test
    void a_target_that_refuses_is_retried_until_the_lease_names_the_real_primary() throws Exception {
        // 换主期间：B 的租约视图还指向刚重启、已是 StandBy 的旧主 A；随后视图更新为真正的主节点
        AtomicReference<LeaderInfo> viewOfA = new AtomicReference<>();
        try (StandbyListener a = standby(viewOfA, Duration.ofMillis(200))) {
            AtomicReference<LeaderInfo> viewOfB = new AtomicReference<>(
                    new LeaderInfo(1, "old-primary", "127.0.0.1:" + a.port()));
            try (StandbyListener b = new StandbyListener("127.0.0.1", 0, () -> Optional.ofNullable(viewOfB.get()),
                    "standby-2", Duration.ofSeconds(5), LOG)) {
                CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS)
                        .execute(() -> viewOfB.set(leaderAt(2, primaryAddress)));
                try (Connection c = connect(b); Statement s = c.createStatement(); ResultSet r = s.executeQuery("select 3")) {
                    assertTrue(r.next());
                    assertEquals(3, r.getInt(1));
                }
            }
        }
    }

    @Test
    void a_new_term_closes_connections_to_the_old_primary() throws Exception {
        AtomicReference<LeaderInfo> view = new AtomicReference<>(leaderAt(1, primaryAddress));
        try (StandbyListener standby = standby(view, Duration.ofSeconds(2));
             Connection c = connect(standby);
             Statement s = c.createStatement()) {
            s.execute("select 1");
            view.set(leaderAt(2, primaryAddress));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (standby.forwardedCount() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertEquals(0, standby.forwardedCount());
            SQLException e = assertThrows(SQLException.class, () -> s.execute("select 1"));
            assertEquals("08006", e.getSQLState(), e.getMessage());
            // 新连接接到新任期
            try (Connection again = connect(standby); Statement s2 = again.createStatement()) {
                s2.execute("select 1");
            }
        }
    }

    @Test
    void stop_accepting_frees_the_port_and_keeps_forwarded_connections() throws Exception {
        // 转成员：成员实例要监听同一端口，StandBy 已转发的连接继续连着主节点
        AtomicReference<LeaderInfo> view = new AtomicReference<>(leaderAt(1, primaryAddress));
        try (StandbyListener standby = standby(view, Duration.ofSeconds(2))) {
            int port = standby.port();
            Connection c = connect(standby);
            try (Statement s = c.createStatement()) {
                s.execute("select 1");
                standby.stopAccepting();
                assertFalse(standby.drained());
                // 成员实例（netty，SO_REUSEADDR）能绑定同一端口
                try (java.net.ServerSocket member = new java.net.ServerSocket()) {
                    member.setReuseAddress(true);
                    member.bind(new java.net.InetSocketAddress("127.0.0.1", port));
                    try (ResultSet r = s.executeQuery("select 41 + 1")) {
                        assertTrue(r.next());
                        assertEquals(42, r.getInt(1));
                    }
                    assertEquals(1, standby.forwardedCount());
                }
            }
            c.close();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!standby.drained() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(standby.drained(), "the listener finishes once its last connection ends");
        }
    }

    @Test
    void stop_accepting_with_no_connections_closes_at_once() throws Exception {
        AtomicReference<LeaderInfo> view = new AtomicReference<>(leaderAt(1, primaryAddress));
        try (StandbyListener standby = standby(view, Duration.ofSeconds(2))) {
            standby.stopAccepting();
            assertTrue(standby.drained());
        }
    }

    @Test
    void after_stop_accepting_a_new_term_still_closes_connections_to_the_old_primary() throws Exception {
        AtomicReference<LeaderInfo> view = new AtomicReference<>(leaderAt(1, primaryAddress));
        try (StandbyListener standby = standby(view, Duration.ofSeconds(2));
             Connection c = connect(standby);
             Statement s = c.createStatement()) {
            s.execute("select 1");
            standby.stopAccepting();
            view.set(leaderAt(2, primaryAddress));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!standby.drained() && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(standby.drained());
            SQLException e = assertThrows(SQLException.class, () -> s.execute("select 1"));
            assertEquals("08006", e.getSQLState(), e.getMessage());
        }
    }

    @Test
    void close_after_stop_accepting_ends_the_remaining_connections() throws Exception {
        // 转成主节点或停机：保留下来的连接也断开
        AtomicReference<LeaderInfo> view = new AtomicReference<>(leaderAt(1, primaryAddress));
        StandbyListener standby = standby(view, Duration.ofSeconds(2));
        try (Connection c = connect(standby); Statement s = c.createStatement()) {
            s.execute("select 1");
            standby.stopAccepting();
            standby.close();
            assertTrue(standby.drained());
            SQLException e = assertThrows(SQLException.class, () -> s.execute("select 1"));
            assertEquals("08006", e.getSQLState(), e.getMessage());
        }
    }

    @Test
    void the_old_term_vanishing_from_view_keeps_connections() throws Exception {
        // 读不到租约（存储抖动）不是换主的证据：已有连接保留
        AtomicReference<LeaderInfo> view = new AtomicReference<>(leaderAt(1, primaryAddress));
        try (StandbyListener standby = standby(view, Duration.ofSeconds(2));
             Connection c = connect(standby);
             Statement s = c.createStatement()) {
            view.set(null);
            Thread.sleep(StandbyListener.WATCH_INTERVAL_MS * 3);
            s.execute("select 1");
            assertEquals(1, standby.forwardedCount());
        }
    }

    @Test
    void a_cancel_reaches_the_primary_through_the_standby() throws Exception {
        AtomicReference<LeaderInfo> view = new AtomicReference<>(leaderAt(1, primaryAddress));
        try (StandbyListener standby = standby(view, Duration.ofSeconds(2));
             Connection c = connect(standby);
             Statement s = c.createStatement()) {
            CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS).execute(() -> {
                try {
                    s.cancel();
                } catch (SQLException ignored) {
                }
            });
            long started = System.nanoTime();
            SQLException e = assertThrows(SQLException.class,
                    () -> s.executeQuery("select count(*) from range(100000000000) a"));
            long tookMs = (System.nanoTime() - started) / 1_000_000;
            // dbserver 目前把 DuckDB 的中断报成 XX000（不是 PG 的 57014），与转发无关
            assertTrue(e.getMessage().contains("Interrupted"), e.getMessage());
            assertTrue(tookMs < 10_000, "took " + tookMs + " ms");
        }
    }

    @Test
    void startup_parameters_round_trip() {
        Map<String, String> p = new java.util.LinkedHashMap<>();
        p.put("user", "u");
        p.put("database", "mem");
        p.put("application_name", "");
        byte[] message = StandbyListener.startupMessage(p);
        byte[] body = java.util.Arrays.copyOfRange(message, 8, message.length);
        assertEquals(p, StandbyListener.startupParameters(body));
        assertEquals(message.length, java.nio.ByteBuffer.wrap(message).getInt());
    }

    @Test
    void addresses_parse_with_ipv6_brackets() {
        assertEquals(5432, StandbyListener.socketAddress("[::1]:5432").getPort());
        assertEquals("node-a", StandbyListener.socketAddress("node-a:15432").getHostString());
        assertThrows(IllegalArgumentException.class, () -> StandbyListener.socketAddress("node-a"));
    }
}
