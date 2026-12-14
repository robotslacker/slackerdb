package org.slackerdb.dbmoraine.lease;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 基于租约对象的选主：竞选、续约、自我降级。
 *
 * <p>本类只负责「谁应该是主」，即可用性；写入正确性由 moraine 的写者 fencing 保证。
 * 规则（docs/CLUSTER-POC-DESIGN.md「写入安全」）：
 * <ol>
 *   <li>先拿租约再挂载：赢得任期后进入 {@link NodeRole#ATTACHING}，调用方挂载完成后
 *       调用 {@link #confirmPrimary(long)}，复读确认任期仍属于自己才成为主节点。</li>
 *   <li>被封即降级、不自动重挂：{@link #reportFenced(long)} 进入 {@link NodeRole#DEMOTING}，
 *       直到调用方断开 catalog 并调用 {@link #demotionComplete(boolean)} 才回到 StandBy。</li>
 *   <li>续约失败即自我降级：自上次续约成功的写入发起时刻起超过 {@code demoteAfter}，立即降级。</li>
 * </ol>
 *
 * <p>线程模型：{@link #tick()} 由单个租约线程按 {@code renewInterval} 调用（{@link #start()}），
 * 也可由测试直接调用。S3 读写在锁外进行；状态变更在锁内进行，并用代数（generation）
 * 丢弃在 I/O 期间已经过时的结果。{@link #isPrimaryValid()} 不加锁，可在每个事务前调用。
 */
public final class LeaseManager implements AutoCloseable {

    private static final Logger logger = LoggerFactory.getLogger(LeaseManager.class);

    /** 连续访问租约存储失败时，WARN 日志的最小间隔。 */
    static final Duration STORE_WARN_INTERVAL = Duration.ofSeconds(30);
    /** 连续访问租约存储失败这么久后重建存储的客户端，之后每隔这么久再重建一次。 */
    static final Duration STORE_RECONNECT_AFTER = Duration.ofSeconds(30);

    private final LeaseConfig config;
    private final LeaseStore store;
    private final LeaseListener listener;
    private final LongSupplier nanoClock;
    private final long ttlNanos;
    private final long demoteAfterNanos;

    /** 保护以下可变状态。 */
    private final Object lock = new Object();
    /** 串行化 tick，保证同一时刻只有一组 I/O 在推进状态。 */
    private final Object tickLock = new Object();

    private volatile NodeRole role = NodeRole.STANDBY;
    /** 主节点可以接受写入的截止时刻（单调时钟纳秒）；非主节点为 0。 */
    private volatile long primaryUntilNanos;
    private long generation;

    /** 本节点持有的任期、最近一次写入的内容与 ETag、最近一次成功续约的写入发起时刻。 */
    private long myTerm;
    private LeaseRecord myRecord;
    private String myEtag;
    private long lastRenewStartNanos;

    /** 观察到的租约版本，以及本节点第一次读到这个版本的时刻。 */
    private VersionedLease observed;
    private long observedSinceNanos;

    private ScheduledExecutorService scheduler;

    /** 租约存储最近一次有应答（读成功、写成功或条件不满足）的时刻；volatile，供看门狗读取。 */
    private volatile long storeAnsweredNanos;
    /** 以下由 {@code health} 保护：连续失败的次数、开始时刻、上次记 WARN 与上次重建客户端的时刻。 */
    private final Object health = new Object();
    private long storeFailures;
    private long storeFailingSinceNanos;
    private long storeWarnedNanos;
    private long storeReconnectedNanos;
    /** 最近一次失败的原因（一行），由 {@code health} 保护。 */
    private String storeLastError;

    public LeaseManager(LeaseConfig config, LeaseStore store, LeaseListener listener, LongSupplier nanoClock) {
        this.config = Objects.requireNonNull(config, "config");
        this.store = Objects.requireNonNull(store, "store");
        this.listener = Objects.requireNonNull(listener, "listener");
        this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
        this.ttlNanos = config.ttl().toNanos();
        this.demoteAfterNanos = config.demoteAfter().toNanos();
        this.storeAnsweredNanos = nanoClock.getAsLong();
    }

    public LeaseManager(LeaseConfig config, LeaseStore store, LeaseListener listener) {
        this(config, store, listener, System::nanoTime);
    }

    /** 启动租约线程，按 renewInterval 周期调用 {@link #tick()}。 */
    public synchronized void start() {
        if (scheduler != null) {
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "lease-" + config.nodeId());
            t.setDaemon(true);
            return t;
        });
        long period = config.renewInterval().toMillis();
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                tick();
            } catch (RuntimeException e) {
                logger.error("[LEASE] tick failed", e);
            }
        }, 0, period, TimeUnit.MILLISECONDS);
    }

    /** 停止租约线程。不会交出租约：调用方应先降级、断开 catalog，再用 demotionComplete(true) 交出。 */
    @Override
    public synchronized void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    public NodeRole role() {
        return role;
    }

    /** 本节点此刻是否可以接受写入：是主节点，且自上次续约成功起未超过 demoteAfter。 */
    public boolean isPrimaryValid() {
        return role == NodeRole.PRIMARY && nanoClock.getAsLong() - primaryUntilNanos < 0;
    }

    /** 本节点持有的任期；未持有时为 0。 */
    public long term() {
        synchronized (lock) {
            return role == NodeRole.ATTACHING || role == NodeRole.PRIMARY ? myTerm : 0;
        }
    }

    /**
     * 当前主节点，供 StandBy 转发：最近读到的租约未交出且未超时时返回其持有者。
     * 本节点是主节点时返回自己。选主期间返回空。
     */
    public Optional<LeaderInfo> leader() {
        synchronized (lock) {
            if (role == NodeRole.PRIMARY) {
                return Optional.of(new LeaderInfo(myTerm, config.nodeId(), config.address(), 0, config.restAddress(),
                        config.build()));
            }
            if (observed == null || observed.record().released()
                    || nanoClock.getAsLong() - observedSinceNanos >= expiryNanos(observed.record())) {
                return Optional.empty();
            }
            LeaseRecord r = observed.record();
            return Optional.of(new LeaderInfo(r.term(), r.holder(), r.address(),
                    (nanoClock.getAsLong() - observedSinceNanos) / 1_000_000, r.restAddress(), r.build()));
        }
    }

    /**
     * 观察到的租约多久没有变化才算过期：本节点的 TTL 与持有者写在租约里的 TTL 中较长的一个。
     * 安全条件 {@code demoteAfter < ttl} 是跨节点的（持有者的降级时限对观察者的 TTL），
     * 取较长者后，各节点的租约配置不同（例如滚动修改配置期间）也不会在持有者仍可写入时竞选。
     */
    private long expiryNanos(LeaseRecord observedRecord) {
        return Math.max(ttlNanos, Duration.ofMillis(Math.max(0, observedRecord.ttlMillis())).toNanos());
    }

    /** 一轮工作：主节点与挂载中的节点续约，StandBy 观察并在租约到期时竞选。 */
    public void tick() {
        synchronized (tickLock) {
            NodeRole current = role;
            switch (current) {
                case ATTACHING, PRIMARY -> renew();
                case STANDBY -> observe(true);
                case DEMOTING -> observe(false);
            }
        }
    }

    /**
     * 调用方挂载完成后确认成为主节点：复读租约，任期仍属于自己且未超过降级时限才返回 true。
     * 返回 false 时本节点已进入 DEMOTING（或本就不在 ATTACHING），调用方必须断开 catalog。
     */
    public boolean confirmPrimary(long term) {
        long gen;
        synchronized (lock) {
            if (role != NodeRole.ATTACHING || myTerm != term) {
                return false;
            }
            gen = generation;
        }
        Optional<VersionedLease> current;
        try {
            current = readStore();
        } catch (LeaseStoreException e) {
            lose(gen, "cannot confirm term " + term + ": " + e.getMessage());
            return false;
        }
        synchronized (lock) {
            if (generation != gen || role != NodeRole.ATTACHING) {
                return false;
            }
            boolean ours = current.isPresent()
                    && current.get().record().term() == myTerm
                    && current.get().record().holder().equals(config.nodeId())
                    && !current.get().record().released();
            long until = lastRenewStartNanos + demoteAfterNanos;
            if (ours && nanoClock.getAsLong() - until < 0) {
                role = NodeRole.PRIMARY;
                primaryUntilNanos = until;
                generation++;
                logger.info("[LEASE] node {} is primary for term {}", config.nodeId(), myTerm);
                return true;
            }
        }
        lose(gen, "term " + term + " no longer held at confirmation");
        return false;
    }

    /** 调用方的提交报 FENCED：立即降级。 */
    public void reportFenced(long term) {
        long gen;
        synchronized (lock) {
            if (myTerm != term || (role != NodeRole.ATTACHING && role != NodeRole.PRIMARY)) {
                return;
            }
            gen = generation;
        }
        lose(gen, "writer fenced");
    }

    /** 主动交出主节点身份（计划内切换或停机）：进入 DEMOTING，之后照常 demotionComplete(true)。 */
    public void stepDown(String reason) {
        long gen;
        synchronized (lock) {
            if (role != NodeRole.ATTACHING && role != NodeRole.PRIMARY) {
                return;
            }
            gen = generation;
        }
        lose(gen, "step down: " + reason);
    }

    /**
     * 调用方已断开 catalog，回到 StandBy。{@code release} 为 true 时，若租约仍是本节点上次写入的版本，
     * 就写入「已交出」，其他节点无需等待超时即可竞选。回到 StandBy 后至少再等一个完整租约周期
     * 才会重新竞选。
     */
    public void demotionComplete(boolean release) {
        LeaseRecord toRelease = null;
        String etag = null;
        synchronized (lock) {
            if (role != NodeRole.DEMOTING) {
                return;
            }
            if (release && myRecord != null && myEtag != null) {
                toRelease = withWrite(myRecord, myRecord.renewCount(), true, false);
                etag = myEtag;
            }
        }
        if (toRelease != null) {
            WriteOutcome outcome = replaceInStore(toRelease, etag);
            logger.info("[LEASE] node {} released term {}: {}", config.nodeId(), toRelease.term(), outcome);
        }
        synchronized (lock) {
            role = NodeRole.STANDBY;
            generation++;
            myRecord = null;
            myEtag = null;
            observed = null;
        }
    }

    private void observe(boolean mayElect) {
        Optional<VersionedLease> current;
        try {
            current = readStore();
        } catch (LeaseStoreException e) {
            // 已由 storeFailed 记录（限频的 WARN）
            return;
        }
        long now = nanoClock.getAsLong();
        long gen;
        boolean expired;
        synchronized (lock) {
            if (current.isPresent()) {
                VersionedLease v = current.get();
                if (observed == null || !observed.etag().equals(v.etag())) {
                    observed = v;
                    observedSinceNanos = now;
                }
            } else {
                observed = null;
            }
            if (!mayElect || role != NodeRole.STANDBY) {
                return;
            }
            gen = generation;
            expired = current.isEmpty()
                    || current.get().record().released()
                    || now - observedSinceNanos >= expiryNanos(current.get().record());
        }
        if (!expired) {
            return;
        }
        if (current.isPresent() && !current.get().record().cluster().equals(config.cluster())) {
            logger.error("[LEASE] lease object belongs to cluster {}, not {}; refusing to elect",
                    current.get().record().cluster(), config.cluster());
            return;
        }
        long term = current.map(v -> v.record().term() + 1).orElse(1L);
        LeaseRecord mine = new LeaseRecord(config.cluster(), term, config.nodeId(), config.address(),
                0, config.ttl().toMillis(), newWriteId(), false, false,
                nextAttachLimit(current.map(VersionedLease::record).orElse(null)).toMillis(), config.restAddress(),
                config.build());
        long start = nanoClock.getAsLong();
        WriteOutcome outcome = current.isEmpty()
                ? createInStore(mine)
                : replaceInStore(mine, current.get().etag());
        String etag = resolve(outcome, mine);
        if (etag == null) {
            synchronized (lock) {
                observed = null;
            }
            return;
        }
        synchronized (lock) {
            if (generation != gen || role != NodeRole.STANDBY) {
                return;
            }
            role = NodeRole.ATTACHING;
            generation++;
            myTerm = term;
            myRecord = mine;
            myEtag = etag;
            lastRenewStartNanos = start;
            observed = new VersionedLease(mine, etag);
            observedSinceNanos = start;
        }
        logger.info("[LEASE] node {} won term {}", config.nodeId(), term);
        listener.onAcquired(term);
    }

    /**
     * 续约。写入期间 {@link #confirmPrimary(long)} 可能把 ATTACHING 推进为 PRIMARY 并改变代数，
     * 但任期没变，续约结果仍然有效：这里不比较代数，而是比较「仍持有本次续约所基于的记录」。
     * 如果按代数丢弃一次已生效的续约，节点会留着旧 ETag，下一次续约得到 412 而误以为租约被抢。
     */
    private void renew() {
        long gen;
        LeaseRecord base;
        LeaseRecord next;
        String expected;
        synchronized (lock) {
            if (role != NodeRole.ATTACHING && role != NodeRole.PRIMARY) {
                return;
            }
            gen = generation;
            base = myRecord;
            if (nanoClock.getAsLong() - lastRenewStartNanos >= demoteAfterNanos) {
                next = null;
                expected = null;
            } else {
                // 确认成为主节点后的第一次续约起，记录里标明本任期挂载成功
                next = withWrite(myRecord, myRecord.renewCount() + 1, false, role == NodeRole.PRIMARY);
                expected = myEtag;
            }
        }
        if (next == null) {
            lose(gen, "renewal overdue");
            return;
        }
        long start = nanoClock.getAsLong();
        WriteOutcome outcome = replaceInStore(next, expected);
        if (outcome instanceof WriteOutcome.Conflict c) {
            synchronized (lock) {
                if (!holds(base)) {
                    return;
                }
                gen = generation;
            }
            lose(gen, "lease taken: " + c.detail());
            return;
        }
        String etag = resolve(outcome, next);
        synchronized (lock) {
            if (!holds(base)) {
                return;
            }
            gen = generation;
            if (etag != null) {
                myRecord = next;
                myEtag = etag;
                lastRenewStartNanos = start;
                if (role == NodeRole.PRIMARY) {
                    primaryUntilNanos = start + demoteAfterNanos;
                }
                return;
            }
            if (nanoClock.getAsLong() - lastRenewStartNanos < demoteAfterNanos) {
                return;
            }
        }
        lose(gen, "renewal overdue");
    }

    /** 调用方须持有 {@code lock}：仍在同一任期里，且最近一次生效的写入仍是 {@code base}。 */
    private boolean holds(LeaseRecord base) {
        return (role == NodeRole.ATTACHING || role == NodeRole.PRIMARY) && myRecord == base;
    }

    /**
     * 把写入结果归结为「写入生效时的 ETag」或 null（未生效或无法确认）。
     * 结果未知时重读对象：内容的 writeId 等于本次写入的，就说明写入已生效。
     */
    private String resolve(WriteOutcome outcome, LeaseRecord written) {
        return switch (outcome) {
            case WriteOutcome.Written w -> w.etag();
            case WriteOutcome.Conflict c -> null;
            case WriteOutcome.Unknown u -> {
                try {
                    Optional<VersionedLease> after = readStore();
                    yield after.isPresent() && after.get().record().writeId().equals(written.writeId())
                            ? after.get().etag()
                            : null;
                } catch (LeaseStoreException e) {
                    yield null;
                }
            }
        };
    }

    /**
     * 距租约存储上一次应答过去了多久。StandBy 每个周期读一次、主节点每个周期写一次，正常时不超过一两个周期；
     * 存储不可达，或租约线程卡在一次请求里，都会让它一直增长。供节点的看门狗判断要不要结束进程。
     */
    public Duration sinceStoreAnswered() {
        return Duration.ofNanos(Math.max(0, nanoClock.getAsLong() - storeAnsweredNanos));
    }

    /**
     * 租约存储正连续失败时，返回一句说明（失败了多久、多少次、最近一次的原因），否则为空。
     * 供 StandBy 拒绝客户端时说清楚：不是集群没有主节点，而是本节点读不到租约（例如本节点的凭据不对）。
     */
    public Optional<String> storeTrouble() {
        long failures;
        long since;
        String error;
        synchronized (health) {
            failures = storeFailures;
            since = storeFailingSinceNanos;
            error = storeLastError;
        }
        if (failures == 0) {
            return Optional.empty();
        }
        if (error != null && error.length() > 200) {
            error = error.substring(0, 200) + "...";
        }
        long ms = Math.max(0, nanoClock.getAsLong() - since) / 1_000_000;
        return Optional.of("this node cannot read the lease store (" + failures + " failed requests in " + ms
                + " ms: " + error + ")");
    }

    private Optional<VersionedLease> readStore() throws LeaseStoreException {
        Optional<VersionedLease> current;
        try {
            current = store.read();
        } catch (LeaseStoreException e) {
            storeFailed(e);
            throw e;
        }
        storeAnswered();
        return current;
    }

    private WriteOutcome createInStore(LeaseRecord record) {
        return answered(store.create(record));
    }

    private WriteOutcome replaceInStore(LeaseRecord record, String expectedEtag) {
        return answered(store.replace(record, expectedEtag));
    }

    private WriteOutcome answered(WriteOutcome outcome) {
        if (outcome instanceof WriteOutcome.Unknown u) {
            storeFailed(u.cause());
        } else {
            storeAnswered();
        }
        return outcome;
    }

    private void storeAnswered() {
        long now = nanoClock.getAsLong();
        storeAnsweredNanos = now;
        long failures;
        long since;
        synchronized (health) {
            failures = storeFailures;
            since = storeFailingSinceNanos;
            storeFailures = 0;
        }
        if (failures > 0) {
            logger.info("[LEASE] node {} reaches the lease store again after {} ms ({} failed requests)",
                    config.nodeId(), (now - since) / 1_000_000, failures);
        }
    }

    /**
     * 记一次失败。第一次立即记 WARN，之后每 {@link #STORE_WARN_INTERVAL} 记一次；连续失败满
     * {@link #STORE_RECONNECT_AFTER} 后重建存储的客户端（Linux AARCH64 第三轮：一个在 S3 黑洞期间启动的
     * 进程，黑洞撤掉后仍读不到租约，同一链路上重启的进程立即正常）。
     */
    private void storeFailed(Throwable e) {
        long now = nanoClock.getAsLong();
        boolean warn;
        boolean reconnect;
        long failures;
        long failingMs;
        synchronized (health) {
            if (storeFailures == 0) {
                storeFailingSinceNanos = now;
                storeWarnedNanos = now;
                storeReconnectedNanos = now;
                warn = true;
            } else {
                warn = now - storeWarnedNanos >= STORE_WARN_INTERVAL.toNanos();
                if (warn) {
                    storeWarnedNanos = now;
                }
            }
            storeFailures++;
            storeLastError = describe(e);
            reconnect = now - storeReconnectedNanos >= STORE_RECONNECT_AFTER.toNanos();
            if (reconnect) {
                storeReconnectedNanos = now;
            }
            failures = storeFailures;
            failingMs = (now - storeFailingSinceNanos) / 1_000_000;
        }
        if (warn) {
            if (failures == 1) {
                logger.warn("[LEASE] node {} cannot reach the lease store: {}", config.nodeId(), describe(e));
            } else {
                logger.warn("[LEASE] node {} still cannot reach the lease store after {} ms ({} failed requests): {}",
                        config.nodeId(), failingMs, failures, describe(e));
            }
        }
        if (reconnect) {
            logger.warn("[LEASE] node {} rebuilds its lease store client after {} ms of failures",
                    config.nodeId(), failingMs);
            try {
                store.reconnect();
            } catch (RuntimeException re) {
                logger.warn("[LEASE] node {} could not rebuild its lease store client: {}", config.nodeId(), describe(re));
            }
        }
    }

    /** 异常及其原因链，一行。 */
    static String describe(Throwable e) {
        StringBuilder sb = new StringBuilder();
        int depth = 0;
        for (Throwable t = e; t != null && depth < 5; t = t.getCause() == t ? null : t.getCause(), depth++) {
            if (depth > 0) {
                sb.append(" <- ");
            }
            sb.append(t.getClass().getSimpleName());
            if (t.getMessage() != null) {
                sb.append(": ").append(t.getMessage());
            }
        }
        return sb.toString();
    }

    private void lose(long gen, String reason) {
        long term;
        synchronized (lock) {
            if (generation != gen || (role != NodeRole.ATTACHING && role != NodeRole.PRIMARY)) {
                return;
            }
            role = NodeRole.DEMOTING;
            primaryUntilNanos = 0;
            generation++;
            term = myTerm;
        }
        logger.warn("[LEASE] node {} lost term {}: {}", config.nodeId(), term, reason);
        listener.onLost(term, reason);
    }

    private LeaseRecord withWrite(LeaseRecord base, long renewCount, boolean released, boolean confirmed) {
        return new LeaseRecord(base.cluster(), base.term(), base.holder(), base.address(),
                renewCount, base.ttlMillis(), newWriteId(), released, base.confirmed() || confirmed,
                base.attachLimitMillis(), base.restAddress(), base.build());
    }

    /**
     * 新任期的挂载上限。上一任确认成为主节点（或没有上一任）时用基础值；上一任没能确认——
     * 挂载超时被结束进程、挂载中崩溃——时是上一任上限的两倍，封顶 {@code attachLimitMax}。
     *
     * <p>计数存在租约对象里，所以被结束的进程不需要再写任何东西，重启也不会丢。机器整体变慢时，
     * 固定上限会让每个节点都在同一处被结束、永远选不出主；加倍保证总有一次挂载有足够的时间完成。
     * 挂载期间租约照常续约、确认时复读租约，所以上限超过租约 TTL 不影响安全。
     */
    Duration nextAttachLimit(LeaseRecord previous) {
        Duration base = config.attachLimit();
        if (previous == null || previous.confirmed()) {
            return base;
        }
        long prior = Math.max(previous.attachLimitMillis(), base.toMillis());
        long doubled = prior > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : prior * 2;
        return Duration.ofMillis(Math.min(doubled, config.attachLimitMax().toMillis()));
    }

    /** 本节点持有的任期 {@code term} 允许的挂载时间；不持有该任期时返回基础值。 */
    public Duration attachLimit(long term) {
        synchronized (lock) {
            if (myRecord != null && myTerm == term && myRecord.attachLimitMillis() > 0) {
                return Duration.ofMillis(myRecord.attachLimitMillis());
            }
            return config.attachLimit();
        }
    }

    private static String newWriteId() {
        return UUID.randomUUID().toString();
    }
}
