package org.slackerdb.dbmoraine.cluster;

import org.slackerdb.dbmoraine.lease.LeaseListener;
import org.slackerdb.dbmoraine.lease.LeaseManager;
import org.slackerdb.dbmoraine.lease.NodeRole;
import org.slackerdb.dbmoraine.lease.S3LeaseStore;
import org.slf4j.Logger;

import java.io.IOException;
import java.time.Duration;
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
    /** 开启组播通告，返回用于停止通告的句柄；不通告时返回 null。 */
    private final Supplier<AutoCloseable> advertise;
    private final Logger logger;
    private final ExecutorService roles = Executors.newSingleThreadExecutor(
            r -> Thread.ofPlatform().daemon().name("cluster-role").unstarted(r));
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(
            r -> Thread.ofPlatform().daemon().name("cluster-watchdog").unstarted(r));

    private S3LeaseStore store;
    private LeaseManager lease;
    /** 以下只在 roles 线程上访问。 */
    private PrimaryInstance instance;
    private StandbyListener standby;
    private AutoCloseable advertiser;
    private volatile boolean shuttingDown;

    /**
     * @param config    集群配置
     * @param bindHost  PG 端口的监听地址（StandBy 期间由 {@link StandbyListener} 占用）
     * @param port      PG 端口，必须固定
     * @param instances 为每个任期新建实例
     * @param advertise 开启组播通告；不通告时返回 null
     * @param logger    日志
     */
    public ClusterNode(ClusterConfig config, String bindHost, int port, PrimaryInstanceFactory instances,
                       Supplier<AutoCloseable> advertise, Logger logger) {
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
        store = new S3LeaseStore(() -> S3LeaseStore.client(
                config.s3Endpoint(), config.s3Region(), config.accessKey(), config.secretKey(),
                Duration.ofSeconds(1)), config.leaseBucket(), config.leaseKey());
        lease = new LeaseManager(config.leaseConfig(), store, this);
        ClusterSignals.onFenced(() -> {
            long term = lease.term();
            if (term > 0) {
                lease.reportFenced(term);
            }
        });
        runOnRoles(this::openStandby);
        advertiser = advertise.get();
        lease.start();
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

    private void openStandby() {
        if (standby != null) {
            return;
        }
        try {
            standby = new StandbyListener(bindHost, port,
                    () -> lease == null ? java.util.Optional.empty() : lease.leader(), config.nodeId(),
                    config.forwardWait(), logger);
        } catch (IOException e) {
            halt("cannot open the standby listener on port " + port + ": " + e.getMessage());
        }
    }

    private void closeStandby() {
        if (standby != null) {
            standby.close();
            standby = null;
        }
    }

    private void halt(String reason) {
        logger.error("[CLUSTER] Halting the process: {}", reason);
        Runtime.getRuntime().halt(HALT_EXIT_CODE);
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
            closeStandby();
        });
        lease.close();
        ClusterSignals.onFenced(null);
        store.close();
        roles.shutdown();
        watchdog.shutdownNow();
        logger.info("[CLUSTER] Node {} stopped.", config.nodeId());
    }
}
