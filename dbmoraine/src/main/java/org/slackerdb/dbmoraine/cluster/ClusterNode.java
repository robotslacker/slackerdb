package org.slackerdb.dbmoraine.cluster;

import org.slackerdb.dbmoraine.lease.LeaderInfo;
import org.slackerdb.dbmoraine.lease.LeaseListener;
import org.slackerdb.dbmoraine.lease.LeaseManager;
import org.slackerdb.dbmoraine.lease.NodeRole;
import org.slackerdb.dbmoraine.lease.FileLeaseStore;
import org.slackerdb.dbmoraine.lease.LeaseStore;
import org.slackerdb.dbmoraine.lease.S3LeaseStore;
import org.slf4j.Logger;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * moraine 集群中的一个节点：用租约决定本节点是否运行数据库实例（{@link PrimaryInstance}）。
 *
 * <p>只用于 {@code ducklake_meta=moraine:...}：moraine 只允许一个写者，换主必须由程序完成。
 * 其他元数据方式（PostgreSQL、quack 等）的切换与可靠性由元数据服务自己保证，dbserver 不建节点、不转发，
 * 每个节点都直接读写。</p>
 *
 * <ul>
 *   <li>StandBy / 挂载中 / 降级中：不持有任何 DuckDB 实例，PG 端口由 {@link StandbyListener} 把连接转发到主节点。</li>
 *   <li>赢得任期（{@link #onAcquired}）：关闭 StandBy 监听，新建并启动实例（挂载 catalog），
 *       完成后 {@link LeaseManager#confirmPrimary} 复读确认，才开始接受写入。</li>
 *   <li>失去任期（{@link #onLost}，含 fence、续约超时、确认失败）：以 {@link PrimaryInstance#stopForDemotion()}
 *       关闭整个实例（跳过检查点），再回到 StandBy。降级后不自动重挂，只能经下一轮竞选。</li>
 *   <li>挂载或降级超过上限：直接 {@link Runtime#halt} 结束进程，由服务管理器重启。
 *       M0 实测 S3 中断时挂载无法取消，只有结束进程才能保证它不会在之后完成并封住合法主节点。
 *       挂载上限随「上一任没能完成挂载」加倍（{@link LeaseManager#attachLimit}），机器整体变慢时不会每个节点都在
 *       同一处被结束、永远选不出主。</li>
 *   <li>租约存储连续 {@code cluster.lease_unreachable_halt_ms} 没有应答：同样结束进程。租约线程每 30 秒会先重建一次
 *       存储客户端；仍不行时，StandBy 既不能竞选也不能转发，留着它只会让经它的连接一直失败。</li>
 * </ul>
 *
 * <p>REST 方式（见 docs/RESTAPI-POC-PLAN.md）：主节点同时以 DuckLake REST 服务提供 catalog；
 * 非主节点不再整条转发，而是运行自己的实例（{@link MemberInstanceFactory}），经本机 {@link RestRelay} 挂载主节点的
 * catalog，在本机执行 SQL。非主节点每秒尝试加入一次：看到续约正常的主节点、且其 REST 端口可连，才启动成员实例，
 * 挂载完成、即将监听同一端口时 StandBy 让出端口；StandBy 已在转发的连接不断开，继续连着主节点直到客户端断开或换主。
 * 启动失败就回到 StandBy 监听，下一秒再试。赢得任期时先关闭成员实例，再按原流程挂载；这时 StandBy 的连接全部断开。</p>
 *
 * <p>角色切换全部在单个线程上串行执行；租约线程只负责投递，不做耗时操作。</p>
 *
 * <p>组播通告由调用方在 {@link #start()} 时开启（{@code advertise}）。配置了 {@code advertise_address} 时，
 * 节点从启动到停机一直以本节点的 PG 端口发组播通告，不分角色：
 * dbproxy 因此认识全部节点，连到 StandBy 时由它转发，连不上或收到 {@code 57P03} 时换下一台。
 * 实例自己不再通告，换主时不会出现「旧主已 BYE、新主还没 HELLO」的空档。</p>
 */
public final class ClusterNode implements LeaseListener, AutoCloseable {

    /** 进程因挂载或降级超时而结束时的退出码。 */
    public static final int HALT_EXIT_CODE = 3;

    private final ClusterConfig config;
    private final String bindHost;
    private final int port;
    private final PrimaryInstanceFactory instances;
    /** 为非主节点新建成员实例。 */
    private final MemberInstanceFactory members;
    /** 开启组播通告，返回用于停止通告的句柄；不通告时返回 null。 */
    private final Supplier<AutoCloseable> advertise;
    private final Logger logger;
    private final ExecutorService roles = Executors.newSingleThreadExecutor(
            r -> Thread.ofPlatform().daemon().name("cluster-role").unstarted(r));
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(
            r -> Thread.ofPlatform().daemon().name("cluster-watchdog").unstarted(r));

    private LeaseStore store;
    private LeaseManager lease;
    /** 以下只在 roles 线程上访问。 */
    private PrimaryInstance instance;
    private StandbyListener standby;
    /** 转成员时停止接受、仍有连接在转发的 StandBy 监听器；转成主节点或停机时全部断开。只在 roles 线程上改。 */
    private final java.util.List<StandbyListener> draining = new java.util.ArrayList<>();
    private PrimaryInstance member;
    private RestRelay relay;
    private long joinFailures;
    /** 成员实例启动失败的连续次数，以及下一次可以再试的时刻（退避，见 {@link #tryJoin()}）。 */
    private int joinStartFailures;
    private long nextJoinAtNanos;
    private long joinFailedTerm = -1;
    private long buildMismatchTerm = -1;
    private long buildMismatchChecks;

    static final long JOIN_BACKOFF_MAX_MS = 60_000;
    private AutoCloseable advertiser;
    private volatile boolean shuttingDown;

    /**
     * @param config    集群配置
     * @param bindHost  PG 端口的监听地址（StandBy 期间由 {@link StandbyListener} 占用）
     * @param port      PG 端口，必须固定
     * @param instances 为每个任期新建实例
     * @param members   为非主节点新建成员实例
     * @param advertise 开启组播通告；不通告时返回 null
     * @param logger    日志
     */
    public ClusterNode(ClusterConfig config, String bindHost, int port, PrimaryInstanceFactory instances,
                       MemberInstanceFactory members, Supplier<AutoCloseable> advertise, Logger logger) {
        if (members == null) {
            throw new IllegalArgumentException("a cluster node needs a member instance factory");
        }
        this.members = members;
        this.config = config;
        this.bindHost = bindHost;
        this.port = port;
        this.instances = instances;
        this.advertise = advertise;
        this.logger = logger;
    }

    public synchronized void start() {
        if (port <= 0) {
            throw new IllegalStateException("cluster mode needs a fixed port");
        }
        logger.info("[CLUSTER] Node starting: {}", config);
        store = config.isS3Lease()
                ? new S3LeaseStore(() -> S3LeaseStore.client(
                        config.s3Endpoint(), config.s3Region(), config.accessKey(), config.secretKey(),
                        config.leaseRequestTimeout()), config.leaseBucket(), config.leaseKey())
                : new FileLeaseStore(java.nio.file.Path.of(config.lease()));
        lease = new LeaseManager(config.leaseConfig(), store, this);
        ClusterSignals.onFenced(() -> {
            long term = lease.term();
            if (term > 0) {
                lease.reportFenced(term);
            }
        });
        runOnRoles(this::openStandby);
        try {
            relay = new RestRelay(0, () -> lease.leader(), logger);
        } catch (IOException e) {
            throw new IllegalStateException("cannot open the REST relay: " + e.getMessage(), e);
        }
        advertiser = advertise.get();
        lease.start();
        watchdog.scheduleWithFixedDelay(() -> roles.execute(this::tryJoin), 1, 1, TimeUnit.SECONDS);
        watchdog.scheduleWithFixedDelay(() -> roles.execute(this::checkOwnRest), 1, 1, TimeUnit.SECONDS);
        long haltMs = config.leaseUnreachableHalt().toMillis();
        if (haltMs > 0) {
            long period = Math.max(1000, Math.min(5000, haltMs / 10));
            watchdog.scheduleWithFixedDelay(() -> {
                long silentMs = lease.sinceStoreAnswered().toMillis();
                if (silentMs >= haltMs && !shuttingDown) {
                    halt("the lease store has not answered for " + silentMs + " ms");
                }
            }, period, period, TimeUnit.MILLISECONDS);
        }
    }

    /** 当前角色，供管理接口与测试使用。 */
    public NodeRole role() {
        return lease == null ? NodeRole.STANDBY : lease.role();
    }

    /** 本节点的 ID（租约里的 holder）。 */
    public String nodeId() {
        return config.nodeId();
    }

    /** 当前主节点（本节点是主节点时是自己）；选主期间为空。供管理接口显示。 */
    public Optional<LeaderInfo> leader() {
        return lease == null ? Optional.empty() : lease.leader();
    }

    @Override
    public void onAcquired(long term) {
        roles.execute(() -> becomePrimary(term));
    }

    @Override
    public void onLost(long term, String reason) {
        roles.execute(() -> demote(term, reason));
    }

    private void becomePrimary(long term) {
        if (shuttingDown) {
            return;
        }
        if (lease.role() != NodeRole.ATTACHING || lease.term() != term) {
            return;
        }
        stopMember("term " + term + " was won");
        closeStandby();
        long started = System.nanoTime();
        long limitMs = lease.attachLimit(term).toMillis();
        if (limitMs > config.attachTimeout().toMillis()) {
            logger.warn("[CLUSTER] The previous term never finished attaching; term {} may attach for up to {} ms.",
                    term, limitMs);
        }
        ScheduledFuture<?> guard = watchdog.schedule(
                () -> halt("attaching term " + term + " took longer than " + limitMs + " ms"),
                limitMs, TimeUnit.MILLISECONDS);
        PrimaryInstance candidate = instances.create(config.preAttachSql(), lease::isPrimaryValid);
        instance = candidate;
        try {
            candidate.start();
        } catch (RuntimeException e) {
            guard.cancel(false);
            logger.error("[CLUSTER] Attaching term {} failed; giving the term up.", term, e);
            lease.stepDown("attach failed: " + e.getMessage());
            return;
        }
        guard.cancel(false);
        long attachMs = (System.nanoTime() - started) / 1_000_000;
        if (lease.confirmPrimary(term)) {
            logger.info("[CLUSTER] Node {} is primary for term {} (attach {} ms).", config.nodeId(), term, attachMs);
        } else {
            logger.warn("[CLUSTER] Term {} was lost while attaching ({} ms); detaching.", term, attachMs);
        }
    }

    private void demote(long term, String reason) {
        logger.warn("[CLUSTER] Node {} leaves term {}: {}", config.nodeId(), term, reason);
        PrimaryInstance stopping = instance;
        instance = null;
        if (stopping != null) {
            ScheduledFuture<?> guard = watchdog.schedule(
                    () -> halt("detaching term " + term + " took longer than " + config.demoteTimeout().toMillis() + " ms"),
                    config.demoteTimeout().toMillis(), TimeUnit.MILLISECONDS);
            try {
                stopping.stopForDemotion();
            } catch (RuntimeException e) {
                logger.warn("[CLUSTER] Stopping the instance of term {} failed: {}", term, e.getMessage());
            } finally {
                guard.cancel(false);
            }
        }
        lease.demotionComplete(shuttingDown);
        if (!shuttingDown) {
            openStandby();
        }
    }

    /**
     * 非主节点加入当前主节点，见类说明。只在 roles 线程上执行。
     */
    private void tryJoin() {
        if (shuttingDown || member != null || instance != null || lease.role() != NodeRole.STANDBY) {
            return;
        }
        java.util.Optional<org.slackerdb.dbmoraine.lease.LeaderInfo> leader = lease.leader();
        if (leader.isEmpty() || leader.get().holder().equals(config.nodeId())
                || leader.get().renewedAgoMillis() > StandbyListener.LIVE_LEASE_MS) {
            return;
        }
        String theirs = leader.get().build();
        String ours = config.buildId();
        if (!theirs.isEmpty() && !theirs.equals(ours)) {
            // 版本不一致：不加入，留在 StandBy 转发（整条连接转给主节点，与版本无关）。每个任期报一次，之后每分钟一次。
            if (buildMismatchTerm != leader.get().term()) {
                buildMismatchTerm = leader.get().term();
                buildMismatchChecks = 0;
            }
            if (buildMismatchChecks++ % 60 == 0) {
                logger.error("[CLUSTER] Not joining primary {} (term {}): it runs build {}, this node runs {}. "
                                + "Every node must use the same DuckDB JDBC and moraine extension; "
                                + "connections to this node are forwarded to the primary meanwhile.",
                        leader.get().holder(), leader.get().term(), theirs, ours);
            }
            return;
        }
        String rest = leader.get().restAddress();
        if (ClusterConfig.portOf(rest) <= 0) {
            if (joinFailures++ % 30 == 0) {
                logger.warn("[CLUSTER] Primary {} (term {}) has no REST address; does it run an older version?",
                        leader.get().holder(), leader.get().term());
            }
            return;
        }
        if (leader.get().term() != joinFailedTerm) {
            // 换了主节点：之前的失败不作数，立即尝试
            joinStartFailures = 0;
        }
        if (joinStartFailures > 0 && System.nanoTime() - nextJoinAtNanos < 0) {
            // 上次启动成员实例失败（如 token 不对、扩展版本不一致）：退避期间不动 StandBy 监听，
            // 避免每秒关一次监听、刷三行日志。
            return;
        }
        try (java.net.Socket probe = new java.net.Socket()) {
            probe.connect(new java.net.InetSocketAddress(ClusterConfig.hostOf(rest), ClusterConfig.portOf(rest)), 1000);
        } catch (IOException e) {
            if (joinFailures++ % 30 == 0) {
                logger.info("[CLUSTER] Primary {} (term {}) does not serve REST at {} yet: {}",
                        leader.get().holder(), leader.get().term(), rest, e.getMessage());
            }
            return;
        }
        long started = System.nanoTime();
        long limitMs = config.attachTimeoutMax().toMillis();
        ScheduledFuture<?> guard = watchdog.schedule(
                () -> halt("joining term " + leader.get().term() + " over REST took longer than " + limitMs + " ms"),
                limitMs, TimeUnit.MILLISECONDS);
        PrimaryInstance candidate = members.create(config.preAttachSql(), relay.baseUrl(), config.restToken());
        try {
            // StandBy 监听一直开着，直到成员实例挂载完成、要监听同一端口的那一刻才停止接受；
            // 已在转发的连接继续连着主节点，直到客户端断开
            candidate.start(this::handOverStandby);
        } catch (RuntimeException e) {
            guard.cancel(false);
            joinFailedTerm = leader.get().term();
            long backoffMs = joinBackoffMillis(++joinStartFailures);
            nextJoinAtNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(backoffMs);
            logger.warn("[CLUSTER] Joining primary {} (term {}) over REST failed (attempt {}); retrying in {} s: {}",
                    leader.get().holder(), leader.get().term(), joinStartFailures, backoffMs / 1000, causes(e));
            try {
                candidate.stopForDemotion();
            } catch (RuntimeException ignored) {
                // 启动失败的实例可能已部分关闭
            }
            openStandby();
            return;
        }
        guard.cancel(false);
        member = candidate;
        joinFailures = 0;
        joinStartFailures = 0;
        logger.info("[CLUSTER] Node {} serves as a member of term {} (primary {}, join {} ms).", config.nodeId(),
                leader.get().term(), leader.get().holder(), (System.nanoTime() - started) / 1_000_000);
    }

    /** 主节点自查 REST 服务连续失败的次数。 */
    private int ownRestFailures;

    /** 连续这么多次连不上自己的 REST 服务（期间已尝试重启）就让出任期。 */
    static final int OWN_REST_FAILURES_TO_STEP_DOWN = 3;

    /**
     * 主节点每秒探测自己的 REST 监听端口。REST 服务跑在本进程的 DuckDB 里：
     * 有人执行了 {@code ducklake_rest_stop}，或服务线程异常退出时，本节点照常续约，所有成员却都取不到元数据，
     * 整个集群只剩主节点可用。连不上时先就地重启服务；重启失败、或连续 {@value #OWN_REST_FAILURES_TO_STEP_DOWN}
     * 次连不上，就让出任期，由别的节点接任。
     *
     * <p>探测的是本机的监听端口，不是租约里的地址：后者可能经过 NAT 或代理，网络分区时连不上并不代表服务停了。</p>
     */
    private void checkOwnRest() {
        PrimaryInstance current = instance;
        if (shuttingDown || current == null || lease.role() != NodeRole.PRIMARY) {
            ownRestFailures = 0;
            return;
        }
        String host = bindHost == null || bindHost.isBlank() || "0.0.0.0".equals(bindHost) ? "127.0.0.1" : bindHost;
        try (java.net.Socket probe = new java.net.Socket()) {
            probe.connect(new java.net.InetSocketAddress(host, config.restPort()), 1000);
            ownRestFailures = 0;
            return;
        } catch (IOException e) {
            ownRestFailures++;
        }
        if (ownRestFailures >= OWN_REST_FAILURES_TO_STEP_DOWN) {
            logger.error("[CLUSTER] The REST service at {}:{} is still not reachable; giving term {} up.",
                    host, config.restPort(), lease.term());
            ownRestFailures = 0;
            lease.stepDown("the REST service is not reachable");
            return;
        }
        boolean restarted = current.restartRestService();
        logger.warn("[CLUSTER] The REST service at {}:{} is not reachable; restart {}.", host,
                config.restPort(), restarted ? "succeeded" : "failed");
        if (!restarted) {
            ownRestFailures = 0;
            lease.stepDown("the REST service is not reachable and could not be restarted");
        }
    }

    /** 第 n 次（从 1 起）启动失败后的等待：1、2、4 … 秒，最多 {@value #JOIN_BACKOFF_MAX_MS} ms。 */
    static long joinBackoffMillis(int failures) {
        return Math.min(JOIN_BACKOFF_MAX_MS, 1000L << Math.min(16, Math.max(0, failures - 1)));
    }

    /** 异常及其各层原因的消息，去重后用 " <- " 连接。dbserver 的包装消息不含真正的原因（如 REST 的 401）。 */
    static String causes(Throwable e) {
        StringBuilder text = new StringBuilder();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Throwable t = e; t != null && seen.size() < 8; t = t.getCause()) {
            String message = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage().strip();
            int newline = message.indexOf('\n');
            if (newline > 0) {
                message = message.substring(0, newline).strip();
            }
            if (seen.add(message)) {
                text.append(text.length() == 0 ? "" : " <- ").append(message);
            }
        }
        return text.toString();
    }

    /** 关闭成员实例。只在 roles 线程上执行。 */
    private void stopMember(String reason) {
        PrimaryInstance stopping = member;
        member = null;
        if (stopping == null) {
            return;
        }
        logger.info("[CLUSTER] Stopping the member instance: {}", reason);
        ScheduledFuture<?> guard = watchdog.schedule(
                () -> halt("stopping the member instance took longer than " + config.demoteTimeout().toMillis() + " ms"),
                config.demoteTimeout().toMillis(), TimeUnit.MILLISECONDS);
        try {
            stopping.stopForDemotion();
        } catch (RuntimeException e) {
            logger.warn("[CLUSTER] Stopping the member instance failed: {}", e.getMessage());
        } finally {
            guard.cancel(false);
        }
    }

    private void openStandby() {
        if (standby != null) {
            return;
        }
        try {
            standby = new StandbyListener(bindHost, port,
                    () -> lease == null ? java.util.Optional.empty() : lease.leader(),
                    () -> lease == null ? java.util.Optional.empty() : lease.storeTrouble(), config.nodeId(),
                    config.forwardWait(), logger);
        } catch (IOException e) {
            halt("cannot open the standby listener on port " + port + ": " + e.getMessage());
        }
    }

    /** 转成员：让出监听端口，已在转发的连接保留（见 {@link StandbyListener#stopAccepting()}）。 */
    private void handOverStandby() {
        draining.removeIf(StandbyListener::drained);
        if (standby != null) {
            standby.stopAccepting();
            if (!standby.drained()) {
                draining.add(standby);
            }
            standby = null;
        }
    }

    /** 转成主节点或停机：关闭监听，断开所有转发中的连接，包括转成员时保留下来的。 */
    private void closeStandby() {
        if (standby != null) {
            standby.close();
            standby = null;
        }
        for (StandbyListener old : draining) {
            old.close();
        }
        draining.clear();
    }

    private void halt(String reason) {
        logger.error("[CLUSTER] Halting the process: {}", reason);
        try {
            logger.error("[CLUSTER] Threads at halt (where the stop is stuck):\n{}", stuckThreads());
        } catch (RuntimeException | Error ignored) {
            // the dump is only a diagnosis; nothing may keep the process from halting
        }
        Runtime.getRuntime().halt(HALT_EXIT_CODE);
    }

    /** 最多打印的线程数和每个线程的栈深，免得 halt 前的日志过大。 */
    static final int DUMP_MAX_THREADS = 40;
    static final int DUMP_MAX_FRAMES = 40;

    /**
     * halt 前的诊断：cluster-role 线程（它正在关闭实例）的栈，加上其他正在 DuckDB 或连接池里的线程的栈。
     * 用来回答"关闭实例卡在哪一步、在等哪个查询"。
     */
    static String stuckThreads() {
        StringBuilder out = new StringBuilder();
        int printed = 0;
        for (var e : Thread.getAllStackTraces().entrySet()) {
            Thread t = e.getKey();
            StackTraceElement[] frames = e.getValue();
            boolean role = t.getName().equals("cluster-role");
            boolean busy = false;
            for (StackTraceElement f : frames) {
                String c = f.getClassName();
                if (c.startsWith("org.duckdb.") || c.contains("DBDataSourcePool") || c.contains("DBInstance")) {
                    busy = true;
                    break;
                }
            }
            if (!role && !busy) {
                continue;
            }
            if (printed++ == DUMP_MAX_THREADS) {
                out.append("  ... more threads omitted\n");
                break;
            }
            out.append("  \"").append(t.getName()).append("\" ").append(t.getState()).append('\n');
            for (int i = 0; i < frames.length && i < DUMP_MAX_FRAMES; i++) {
                out.append("      at ").append(frames[i]).append('\n');
            }
        }
        return out.length() == 0 ? "  (no cluster-role or DuckDB thread found)" : out.toString();
    }

    private void runOnRoles(Runnable task) {
        try {
            roles.submit(task).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }

    /** 计划内停机：主节点先交出租约（关闭实例后写入「已交出」），其他节点无需等待超时。 */
    @Override
    public synchronized void close() {
        if (lease == null || shuttingDown) {
            return;
        }
        shuttingDown = true;
        // 先发 BYE：dbproxy 立即摘除本节点，停机期间不再把新连接转过来
        if (advertiser != null) {
            try {
                advertiser.close();
            } catch (Exception e) {
                logger.warn("[CLUSTER] Stopping the advertisement failed: {}", e.getMessage());
            }
            advertiser = null;
        }
        lease.stepDown("shutdown");
        runOnRoles(() -> {
            // stepDown 投递的降级任务已在此之前执行完
            stopMember("shutdown");
            closeStandby();
        });
        if (relay != null) {
            relay.close();
        }
        lease.close();
        ClusterSignals.onFenced(null);
        if (store instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception e) {
                logger.warn("[CLUSTER] Closing the lease store failed: {}", e.getMessage());
            }
        }
        roles.shutdown();
        watchdog.shutdownNow();
        logger.info("[CLUSTER] Node {} stopped.", config.nodeId());
    }
}
