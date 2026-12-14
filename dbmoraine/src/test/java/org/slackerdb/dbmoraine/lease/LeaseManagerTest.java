package org.slackerdb.dbmoraine.lease;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

class LeaseManagerTest {

    private static final Duration SECOND = Duration.ofSeconds(1);

    private final FakeClock clock = new FakeClock();
    private final MemoryLeaseStore store = new MemoryLeaseStore();

    /** 记录回调的监听器。 */
    static final class Events implements LeaseListener {
        final List<String> events = new ArrayList<>();

        @Override
        public void onAcquired(long term) {
            events.add("acquired " + term);
        }

        @Override
        public void onLost(long term, String reason) {
            events.add("lost " + term);
        }
    }

    private LeaseManager node(String id, Events events) {
        return new LeaseManager(LeaseConfig.defaults("c1", id, id + ":5432"), store, events, clock);
    }

    /** 让节点赢得任期并挂载完成。 */
    private void makePrimary(LeaseManager m) {
        m.tick();
        assertEquals(NodeRole.ATTACHING, m.role());
        assertTrue(m.confirmPrimary(m.term()));
        assertEquals(NodeRole.PRIMARY, m.role());
    }

    @Test
    void the_first_node_creates_the_lease_and_becomes_primary_only_after_confirming() {
        Events e = new Events();
        LeaseManager a = node("a", e);
        a.tick();
        assertEquals(NodeRole.ATTACHING, a.role());
        assertFalse(a.isPrimaryValid(), "an attaching node must not accept writes");
        assertEquals(List.of("acquired 1"), e.events);
        assertTrue(a.confirmPrimary(1));
        assertTrue(a.isPrimaryValid());
        assertEquals(1, store.peek().orElseThrow().term());
    }

    @Test
    void a_standby_follows_a_renewing_primary_and_never_elects() {
        LeaseManager a = node("a", new Events());
        LeaseManager b = node("b", new Events());
        makePrimary(a);
        for (int i = 0; i < 30; i++) {
            clock.advance(SECOND);
            a.tick();
            b.tick();
        }
        assertEquals(NodeRole.PRIMARY, a.role());
        assertEquals(NodeRole.STANDBY, b.role());
        assertEquals("a", b.leader().orElseThrow().holder());
        assertEquals("a:5432", b.leader().orElseThrow().address());
    }

    @Test
    void a_standby_takes_over_a_silent_primary_after_the_ttl_with_the_next_term() {
        LeaseManager a = node("a", new Events());
        Events eb = new Events();
        LeaseManager b = node("b", eb);
        makePrimary(a);
        b.tick();
        // a 停止续约（进程挂起或崩溃）
        for (int i = 0; i < 4; i++) {
            clock.advance(SECOND);
            b.tick();
            assertEquals(NodeRole.STANDBY, b.role(), "elected before the ttl at " + (i + 1) + "s");
        }
        clock.advance(SECOND);
        b.tick();
        assertEquals(NodeRole.ATTACHING, b.role());
        assertEquals(List.of("acquired 2"), eb.events);
        assertFalse(a.isPrimaryValid(), "the silent primary must already have stopped accepting writes");
        // a 恢复后续约冲突，立即降级
        a.tick();
        assertEquals(NodeRole.DEMOTING, a.role());
    }

    @Test
    void a_standby_with_a_shorter_ttl_waits_for_the_ttl_the_holder_wrote() {
        // a 用 60 秒 TTL、30 秒降级时限；b 还是默认的 5 秒 TTL（例如滚动修改配置期间）
        LeaseManager a = new LeaseManager(new LeaseConfig("c1", "a", "a:5432",
                Duration.ofSeconds(60), SECOND, Duration.ofSeconds(30)), store, new Events(), clock);
        Events eb = new Events();
        LeaseManager b = node("b", eb);
        makePrimary(a);
        b.tick();
        // a 停止续约：30 秒内它仍可写入，b 不能按自己的 5 秒竞选
        for (int i = 0; i < 59; i++) {
            clock.advance(SECOND);
            b.tick();
            assertEquals(NodeRole.STANDBY, b.role(), "elected before the holder's ttl at " + (i + 1) + "s");
            if (i + 1 >= 5 && i + 1 < 30) {
                assertTrue(b.leader().isPresent(), "the holder is still the leader at " + (i + 1) + "s");
            }
        }
        clock.advance(SECOND);
        b.tick();
        assertEquals(NodeRole.ATTACHING, b.role());
        assertEquals(List.of("acquired 2"), eb.events);
        assertFalse(a.isPrimaryValid());
    }

    @Test
    void a_primary_that_cannot_renew_stops_accepting_writes_after_demote_after() {
        Events e = new Events();
        LeaseManager a = node("a", e);
        makePrimary(a);
        store.unavailable(true);
        clock.advance(SECOND);
        a.tick();
        clock.advance(SECOND);
        a.tick();
        assertTrue(a.isPrimaryValid());
        clock.advance(SECOND);
        assertFalse(a.isPrimaryValid(), "writes must stop at demoteAfter even before the next tick");
        a.tick();
        assertEquals(NodeRole.DEMOTING, a.role());
        assertEquals(List.of("acquired 1", "lost 1"), e.events);
    }

    @Test
    void a_renewal_whose_response_was_lost_but_landed_keeps_the_lease() {
        LeaseManager a = node("a", new Events());
        makePrimary(a);
        store.nextWrite(MemoryLeaseStore.Fault.UNKNOWN_APPLIED);
        clock.advance(SECOND);
        a.tick();
        clock.advance(SECOND);
        a.tick();
        assertEquals(NodeRole.PRIMARY, a.role());
        assertEquals(2, store.peek().orElseThrow().renewCount());
    }

    @Test
    void a_renewal_lost_in_flight_is_retried_with_the_same_etag() {
        LeaseManager a = node("a", new Events());
        makePrimary(a);
        store.nextWrite(MemoryLeaseStore.Fault.UNKNOWN_LOST);
        clock.advance(SECOND);
        a.tick();
        clock.advance(SECOND);
        a.tick();
        assertEquals(NodeRole.PRIMARY, a.role());
        assertTrue(a.isPrimaryValid());
    }

    @Test
    void a_renewal_that_lands_while_the_attach_is_confirmed_keeps_the_lease() {
        // 挂载完成的确认（cluster-role 线程）恰好发生在一次续约写入的途中（租约线程）。
        // 续约已经生效，它的 ETag 必须保留，否则下一次续约用旧 ETag 得到 412，误判为租约被抢。
        Events e = new Events();
        LeaseManager[] self = new LeaseManager[1];
        boolean[] confirmed = {false};
        LeaseStore confirmingMidWrite = new LeaseStore() {
            @Override
            public java.util.Optional<VersionedLease> read() throws LeaseStoreException {
                return store.read();
            }

            @Override
            public WriteOutcome create(LeaseRecord record) {
                return store.create(record);
            }

            @Override
            public WriteOutcome replace(LeaseRecord record, String expectedEtag) {
                WriteOutcome outcome = store.replace(record, expectedEtag);
                if (!confirmed[0] && self[0].role() == NodeRole.ATTACHING) {
                    confirmed[0] = true;
                    assertTrue(self[0].confirmPrimary(record.term()));
                }
                return outcome;
            }
        };
        LeaseManager a = new LeaseManager(LeaseConfig.defaults("c1", "a", "a:5432"), confirmingMidWrite, e, clock);
        self[0] = a;
        a.tick();
        clock.advance(SECOND);
        a.tick();
        assertTrue(confirmed[0]);
        assertEquals(NodeRole.PRIMARY, a.role());
        clock.advance(SECOND);
        a.tick();
        clock.advance(SECOND);
        a.tick();
        assertEquals(NodeRole.PRIMARY, a.role());
        assertTrue(a.isPrimaryValid());
        assertEquals(List.of("acquired 1"), e.events);
        assertEquals(3, store.peek().orElseThrow().renewCount());
    }

    /** 让一个新节点等租约过期后赢得下一任，但不确认（相当于挂载超时被结束进程），返回它的挂载上限（毫秒）。 */
    private long electWithoutConfirming(String id) {
        LeaseManager m = node(id, new Events());
        m.tick();
        clock.advance(Duration.ofMillis(5100));
        m.tick();
        assertEquals(NodeRole.ATTACHING, m.role());
        return m.attachLimit(m.term()).toMillis();
    }

    @Test
    void a_term_that_never_finished_attaching_doubles_the_next_attach_limit_up_to_the_cap() {
        LeaseManager first = node("n0", new Events());
        first.tick();
        assertEquals(4000, first.attachLimit(1).toMillis());
        // 每一任都在挂载中被结束：上限 8、16、32 秒，之后封顶 60 秒
        assertEquals(8000, electWithoutConfirming("n1"));
        assertEquals(16000, electWithoutConfirming("n2"));
        assertEquals(32000, electWithoutConfirming("n3"));
        assertEquals(60000, electWithoutConfirming("n4"));
        assertEquals(60000, electWithoutConfirming("n5"));
        assertFalse(store.peek().orElseThrow().confirmed());
        assertEquals(60000, store.peek().orElseThrow().attachLimitMillis(), "a renewal while attaching keeps the limit");
    }

    @Test
    void a_term_that_finished_attaching_resets_the_next_attach_limit() {
        assertEquals(4000, node("n0", new Events()).attachLimit(0).toMillis());
        LeaseManager first = node("n0", new Events());
        first.tick();
        assertEquals(8000, electWithoutConfirming("n1"));
        // 这一任完成挂载：确认之后的第一次续约在记录里标明 confirmed
        LeaseManager ok = node("n2", new Events());
        ok.tick();
        clock.advance(Duration.ofMillis(5100));
        ok.tick();
        assertEquals(16000, ok.attachLimit(ok.term()).toMillis());
        assertTrue(ok.confirmPrimary(ok.term()));
        assertFalse(store.peek().orElseThrow().confirmed(), "confirmation is written by the next renewal");
        clock.advance(SECOND);
        ok.tick();
        assertTrue(store.peek().orElseThrow().confirmed());
        // 它随后崩溃：下一任回到基础上限
        assertEquals(4000, electWithoutConfirming("n3"));
    }

    @Test
    void a_lease_written_before_attach_limits_existed_counts_as_unconfirmed() {
        LeaseRecord old = LeaseRecord.fromBytes(("{\"cluster\":\"c1\",\"term\":4,\"holder\":\"x\",\"address\":\"x:1\","
                + "\"renew_count\":3,\"ttl_ms\":5000,\"write_id\":\"w\",\"released\":false}").getBytes());
        assertFalse(old.confirmed());
        assertEquals(0, old.attachLimitMillis());
        assertEquals(old, LeaseRecord.fromBytes(old.toBytes()));
        assertEquals(store.create(old).getClass(), WriteOutcome.Written.class);
        assertEquals(8000, electWithoutConfirming("n1"));
    }

    @Test
    void an_election_whose_response_was_lost_but_landed_is_won() {
        Events e = new Events();
        LeaseManager a = node("a", e);
        store.nextWrite(MemoryLeaseStore.Fault.UNKNOWN_APPLIED);
        a.tick();
        assertEquals(NodeRole.ATTACHING, a.role());
        assertEquals(List.of("acquired 1"), e.events);
    }

    @Test
    void an_election_with_an_unknown_outcome_that_cannot_be_checked_is_not_won() {
        LeaseManager a = node("a", new Events());
        store.nextWrite(MemoryLeaseStore.Fault.UNKNOWN_APPLIED);
        store.readsFail(false);
        // 让写后的复读失败：写入生效，但无法确认
        LeaseStore flaky = new LeaseStore() {
            private int reads;

            @Override
            public java.util.Optional<VersionedLease> read() throws LeaseStoreException {
                if (++reads > 1) {
                    throw new LeaseStoreException("injected", null);
                }
                return store.read();
            }

            @Override
            public WriteOutcome create(LeaseRecord record) {
                return store.create(record);
            }

            @Override
            public WriteOutcome replace(LeaseRecord record, String expectedEtag) {
                return store.replace(record, expectedEtag);
            }
        };
        LeaseManager b = new LeaseManager(LeaseConfig.defaults("c1", "b", "b:5432"), flaky, new Events(), clock);
        b.tick();
        assertEquals(NodeRole.STANDBY, b.role());
        // 租约实际上已写成 b 的；b 只有等它过期后才能再竞选，期间 a 也不能当选
        a.tick();
        assertEquals(NodeRole.STANDBY, a.role());
        assertEquals("b", a.leader().orElseThrow().holder());
    }

    @Test
    void a_lease_taken_during_attach_fails_confirmation() {
        Events e = new Events();
        LeaseManager a = node("a", e);
        a.tick();
        // 另一个节点抢走了任期（例如 a 挂载期间长时间停顿）
        LeaseRecord theirs = new LeaseRecord("c1", 2, "x", "x:5432", 0, 5000, "w", false);
        VersionedLease cur = assertDoesNotThrow(() -> store.read().orElseThrow());
        store.replace(theirs, cur.etag());
        assertFalse(a.confirmPrimary(1));
        assertEquals(NodeRole.DEMOTING, a.role());
        assertEquals(List.of("acquired 1", "lost 1"), e.events);
    }

    @Test
    void confirmation_after_demote_after_has_passed_is_refused() {
        LeaseManager a = node("a", new Events());
        a.tick();
        store.unavailable(true);
        clock.advance(Duration.ofMillis(3500));
        store.unavailable(false);
        assertFalse(a.confirmPrimary(1));
        assertEquals(NodeRole.DEMOTING, a.role());
    }

    @Test
    void a_fenced_primary_does_not_reelect_until_it_has_detached() {
        Events e = new Events();
        LeaseManager a = node("a", e);
        makePrimary(a);
        a.reportFenced(1);
        assertEquals(NodeRole.DEMOTING, a.role());
        assertFalse(a.isPrimaryValid());
        for (int i = 0; i < 20; i++) {
            clock.advance(SECOND);
            a.tick();
        }
        assertEquals(NodeRole.DEMOTING, a.role(), "must not elect while the catalog may still be attached");
        a.demotionComplete(false);
        assertEquals(NodeRole.STANDBY, a.role());
    }

    @Test
    void a_released_lease_is_taken_without_waiting_for_the_ttl() {
        LeaseManager a = node("a", new Events());
        Events eb = new Events();
        LeaseManager b = node("b", eb);
        makePrimary(a);
        b.tick();
        a.stepDown("planned switchover");
        a.demotionComplete(true);
        assertTrue(store.peek().orElseThrow().released());
        b.tick();
        assertEquals(List.of("acquired 2"), eb.events);
        // a 回到 StandBy 后须等完整租约周期，不会立刻抢回
        a.tick();
        assertEquals(NodeRole.STANDBY, a.role());
    }

    @Test
    void of_two_candidates_racing_for_an_expired_lease_only_one_wins() {
        LeaseManager a = node("a", new Events());
        makePrimary(a);
        LeaseManager b = node("b", new Events());
        LeaseManager c = node("c", new Events());
        b.tick();
        c.tick();
        clock.advance(Duration.ofSeconds(5));
        b.tick();
        c.tick();
        int winners = (b.role() == NodeRole.ATTACHING ? 1 : 0) + (c.role() == NodeRole.ATTACHING ? 1 : 0);
        assertEquals(1, winners);
        assertEquals(2, store.peek().orElseThrow().term());
    }

    @Test
    void a_lease_from_another_cluster_is_never_taken() {
        LeaseRecord foreign = new LeaseRecord("other", 7, "x", "x:5432", 0, 5000, "w", true);
        store.create(foreign);
        LeaseManager a = node("a", new Events());
        a.tick();
        clock.advance(Duration.ofSeconds(10));
        a.tick();
        assertEquals(NodeRole.STANDBY, a.role());
        assertEquals("other", store.peek().orElseThrow().cluster());
    }

    @Test
    void a_standby_that_cannot_read_the_lease_reconnects_every_30_seconds_until_it_can() {
        LeaseManager a = node("a", new Events());
        LeaseManager b = node("b", new Events());
        makePrimary(a);
        b.tick();
        assertTrue(b.sinceStoreAnswered().compareTo(SECOND) < 0);
        store.readsFail(true);
        for (int i = 1; i <= 75; i++) {
            clock.advance(SECOND);
            b.tick();
            // 第一次失败在第 1 秒，满 30 秒（第 31 秒）重建，之后每 30 秒一次
            int expected = i < 31 ? 0 : i < 61 ? 1 : 2;
            assertEquals(expected, store.reconnects, "reconnects after " + i + " s of failed reads");
        }
        assertEquals(Duration.ofSeconds(75), b.sinceStoreAnswered());
        assertEquals(NodeRole.STANDBY, b.role(), "a node that cannot read the lease must not elect");
        store.readsFail(false);
        clock.advance(SECOND);
        a.tick();
        b.tick();
        assertEquals(Duration.ZERO, b.sinceStoreAnswered());
        // 恢复后重新计时：再失败 29 秒不重建
        store.readsFail(true);
        for (int i = 0; i < 29; i++) {
            clock.advance(SECOND);
            b.tick();
        }
        assertEquals(2, store.reconnects);
    }

    @Test
    void a_conflicting_write_counts_as_an_answer_from_the_store() throws Exception {
        Events e = new Events();
        LeaseManager a = node("a", e);
        makePrimary(a);
        store.unavailable(true);
        clock.advance(SECOND);
        a.tick();
        assertEquals(SECOND, a.sinceStoreAnswered());
        store.unavailable(false);
        // 另一个节点抢走了租约：a 下一次续约得到 412，这也是存储的应答
        VersionedLease current = store.read().orElseThrow();
        store.replace(new LeaseRecord("c1", current.record().term() + 1, "b", "b:5432", 0, 5000, "w-b", false),
                current.etag());
        clock.advance(SECOND);
        a.tick();
        assertEquals(NodeRole.DEMOTING, a.role());
        assertEquals(Duration.ZERO, a.sinceStoreAnswered());
    }

    @Test
    void failures_are_described_with_their_causes() {
        String d = LeaseManager.describe(new LeaseStoreException("cannot read s3://b/k",
                new RuntimeException("Unable to execute HTTP request", new java.net.SocketTimeoutException("Read timed out"))));
        assertEquals("LeaseStoreException: cannot read s3://b/k <- RuntimeException: Unable to execute HTTP request"
                + " <- SocketTimeoutException: Read timed out", d);
    }

    @Test
    void config_rejects_a_demote_after_not_shorter_than_the_ttl() {
        assertThrows(IllegalArgumentException.class, () -> new LeaseConfig("c", "n", "a",
                Duration.ofSeconds(3), Duration.ofSeconds(1), Duration.ofSeconds(3)));
    }

    @Test
    void lease_records_round_trip_through_json() {
        LeaseRecord r = new LeaseRecord("c1", 3, "a", "h:1", 9, 5000, "w-1", true);
        assertEquals(r, LeaseRecord.fromBytes(r.toBytes()));
        assertThrows(IllegalArgumentException.class, () -> LeaseRecord.fromBytes("{\"term\":1}".getBytes()));
        assertThrows(IllegalArgumentException.class, () -> LeaseRecord.fromBytes("not json".getBytes()));
    }

    @Test
    void the_rest_address_round_trips_and_is_empty_in_older_records() {
        LeaseRecord r = new LeaseRecord("c1", 3, "a", "h:1", 9, 5000, "w-1", false, true, 4000, "h:8181");
        assertEquals(r, LeaseRecord.fromBytes(r.toBytes()));
        LeaseRecord old = new LeaseRecord("c1", 3, "a", "h:1", 9, 5000, "w-1", false, true, 4000);
        assertFalse(new String(old.toBytes()).contains("rest_address"), "older versions wrote no rest_address");
        assertEquals("", LeaseRecord.fromBytes(old.toBytes()).restAddress());
    }

    @Test
    void the_build_id_round_trips_and_is_empty_in_older_records() {
        LeaseRecord r = new LeaseRecord("c1", 3, "a", "h:1", 9, 5000, "w-1", false, true, 4000, "h:8181",
                "duckdb=2.0.1;moraine=0123456789abcdef");
        assertEquals(r, LeaseRecord.fromBytes(r.toBytes()));
        LeaseRecord noBuild = new LeaseRecord("c1", 3, "a", "h:1", 9, 5000, "w-1", false, true, 4000, "h:8181");
        assertFalse(new String(noBuild.toBytes()).contains("build"));
        assertEquals("", LeaseRecord.fromBytes(noBuild.toBytes()).build());
    }

    @Test
    void an_observer_sees_the_primary_build() {
        FakeClock clk = new FakeClock();
        MemoryLeaseStore st = new MemoryLeaseStore();
        LeaseConfig base = LeaseConfig.defaults("c1", "a", "a:5432").withRestAddress("a:8181").withBuild("b-1");
        Events ea = new Events();
        Events eb = new Events();
        LeaseManager a = new LeaseManager(base, st, ea, clk);
        LeaseManager b = new LeaseManager(LeaseConfig.defaults("c1", "b", "b:5432"), st, eb, clk);
        a.tick();
        a.confirmPrimary(a.term());
        b.tick();
        assertEquals("b-1", a.leader().orElseThrow().build());
        assertEquals("b-1", b.leader().orElseThrow().build());
        assertEquals("a:8181", b.leader().orElseThrow().restAddress());
    }

    /**
     * 随机故障下的不变式：任何时刻至多一个节点可以接受写入；任期单调递增；
     * 一个任期只属于一个节点。节点挂载耗时、存储故障、进程停顿都随机发生。
     */
    @Test
    void at_most_one_node_accepts_writes_under_random_faults() {
        for (long seed = 0; seed < 200; seed++) {
            simulate(seed);
        }
    }

    private void simulate(long seed) {
        Random rnd = new Random(seed);
        FakeClock clk = new FakeClock();
        MemoryLeaseStore st = new MemoryLeaseStore();
        int n = 3;
        LeaseManager[] nodes = new LeaseManager[n];
        Events[] events = new Events[n];
        int[] attachLeft = new int[n];
        int[] pausedLeft = new int[n];
        for (int i = 0; i < n; i++) {
            events[i] = new Events();
            nodes[i] = new LeaseManager(LeaseConfig.defaults("c1", "n" + i, "n" + i + ":5432"), st, events[i], clk);
        }
        long lastTerm = 0;
        int primaries = 0;
        for (int step = 0; step < 2000; step++) {
            clk.advance(Duration.ofMillis(100 + rnd.nextInt(200)));
            boolean outage = rnd.nextInt(100) < 3;
            st.unavailable(outage);
            if (rnd.nextInt(100) < 5) {
                st.nextWrite(rnd.nextBoolean() ? MemoryLeaseStore.Fault.UNKNOWN_APPLIED : MemoryLeaseStore.Fault.UNKNOWN_LOST);
            }
            for (int i = 0; i < n; i++) {
                if (pausedLeft[i] > 0) {
                    pausedLeft[i]--;
                    continue;
                }
                if (rnd.nextInt(1000) < 5) {
                    pausedLeft[i] = 10 + rnd.nextInt(60);
                    continue;
                }
                LeaseManager m = nodes[i];
                m.tick();
                switch (m.role()) {
                    case ATTACHING -> {
                        if (attachLeft[i] == 0) {
                            attachLeft[i] = 1 + rnd.nextInt(15);
                        } else if (--attachLeft[i] == 0) {
                            m.confirmPrimary(m.term());
                        }
                    }
                    case DEMOTING -> {
                        attachLeft[i] = 0;
                        m.demotionComplete(rnd.nextBoolean());
                    }
                    case PRIMARY -> {
                        if (rnd.nextInt(1000) < 2) {
                            m.reportFenced(m.term());
                        }
                    }
                    default -> {
                    }
                }
            }
            int valid = 0;
            for (LeaseManager m : nodes) {
                if (m.isPrimaryValid()) {
                    valid++;
                }
            }
            assertTrue(valid <= 1, "seed " + seed + " step " + step + ": " + valid + " nodes accept writes");
            if (valid == 1) {
                primaries++;
            }
        }
        for (LeaseRecord r : st.history) {
            assertTrue(r.term() >= lastTerm, "seed " + seed + ": term went back");
            lastTerm = r.term();
        }
        java.util.Map<Long, String> holders = new java.util.HashMap<>();
        for (LeaseRecord r : st.history) {
            String prev = holders.putIfAbsent(r.term(), r.holder());
            assertTrue(prev == null || prev.equals(r.holder()), "seed " + seed + ": term " + r.term() + " had two holders");
        }
        assertTrue(primaries > 1000, "seed " + seed + ": cluster had a primary in only " + primaries + " of 2000 steps");
    }
}
