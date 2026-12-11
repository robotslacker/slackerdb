package org.slackerdb.dbmoraine.lease;

import java.time.Duration;
import java.util.Objects;

/**
 * 租约参数。
 *
 * <p>安全条件：{@code demoteAfter < ttl}。主节点自上次续约成功的写入<b>发起</b>时刻起，
 * 超过 {@code demoteAfter} 仍未续约成功就停止写入；StandBy 要在<b>读到</b>同一版本后
 * 持续 {@code ttl} 没有变化才竞选。新版本只可能在其写入发起之后被读到，所以只要两台机器的
 * 单调时钟速率相近，旧主一定先于新主产生之前停止写入。两者之差就是容忍时钟速率偏差和
 * 调度抖动的余量。即使这条假设被打破（例如进程挂起），也只是可用性问题：
 * 写入正确性由 moraine 的写者 fencing 保证。
 *
 * @param cluster        集群名
 * @param nodeId         本节点 ID，集群内唯一
 * @param address        本节点的 PG 地址（host:port）
 * @param ttl            租约超时
 * @param renewInterval  续约与轮询间隔
 * @param demoteAfter    主节点自我降级的时限
 * @param attachLimit    挂载的基础上限：上一任确认成为主节点时，本任期按它挂载
 * @param attachLimitMax 挂载上限加倍的封顶值：上一任没能确认（挂载超时被结束、挂载中崩溃）时，
 *                       本任期的上限是上一任的两倍，但不超过它
 * @param restAddress    本节点 REST 服务地址（host:port），写进租约；空串表示不提供
 * @param build          本节点的构建标识，写进租约；空串表示不写
 */
public record LeaseConfig(
        String cluster,
        String nodeId,
        String address,
        Duration ttl,
        Duration renewInterval,
        Duration demoteAfter,
        Duration attachLimit,
        Duration attachLimitMax,
        String restAddress,
        String build) {

    /** 挂载上限的 PoC 默认值：基础 4 秒，加倍封顶 60 秒。 */
    public static final Duration DEFAULT_ATTACH_LIMIT = Duration.ofSeconds(4);
    public static final Duration DEFAULT_ATTACH_LIMIT_MAX = Duration.ofSeconds(60);

    public LeaseConfig(String cluster, String nodeId, String address,
                       Duration ttl, Duration renewInterval, Duration demoteAfter) {
        this(cluster, nodeId, address, ttl, renewInterval, demoteAfter,
                DEFAULT_ATTACH_LIMIT, DEFAULT_ATTACH_LIMIT_MAX, "", "");
    }

    public LeaseConfig(String cluster, String nodeId, String address, Duration ttl, Duration renewInterval,
                       Duration demoteAfter, Duration attachLimit, Duration attachLimitMax) {
        this(cluster, nodeId, address, ttl, renewInterval, demoteAfter, attachLimit, attachLimitMax, "", "");
    }

    public LeaseConfig {
        Objects.requireNonNull(cluster, "cluster");
        Objects.requireNonNull(nodeId, "nodeId");
        Objects.requireNonNull(address, "address");
        Objects.requireNonNull(ttl, "ttl");
        Objects.requireNonNull(renewInterval, "renewInterval");
        Objects.requireNonNull(demoteAfter, "demoteAfter");
        Objects.requireNonNull(attachLimit, "attachLimit");
        Objects.requireNonNull(attachLimitMax, "attachLimitMax");
        Objects.requireNonNull(restAddress, "restAddress");
        Objects.requireNonNull(build, "build");
        if (attachLimit.isNegative() || attachLimit.isZero()) {
            throw new IllegalArgumentException("attachLimit must be positive");
        }
        if (attachLimitMax.compareTo(attachLimit) < 0) {
            throw new IllegalArgumentException("attachLimitMax (" + attachLimitMax + ") must not be shorter than attachLimit (" + attachLimit + ")");
        }
        if (renewInterval.isNegative() || renewInterval.isZero()) {
            throw new IllegalArgumentException("renewInterval must be positive");
        }
        if (demoteAfter.compareTo(ttl) >= 0) {
            throw new IllegalArgumentException("demoteAfter (" + demoteAfter + ") must be shorter than ttl (" + ttl + ")");
        }
        if (renewInterval.compareTo(demoteAfter) >= 0) {
            throw new IllegalArgumentException("renewInterval (" + renewInterval + ") must be shorter than demoteAfter (" + demoteAfter + ")");
        }
    }

    /** PoC 默认值：租约 5 秒，每秒续约，3 秒未续约成功即自我降级。 */
    public static LeaseConfig defaults(String cluster, String nodeId, String address) {
        return new LeaseConfig(cluster, nodeId, address,
                Duration.ofSeconds(5), Duration.ofSeconds(1), Duration.ofSeconds(3));
    }

    /** 换成给定的挂载上限（基础值与封顶值）。 */
    public LeaseConfig withAttachLimits(Duration limit, Duration max) {
        return new LeaseConfig(cluster, nodeId, address, ttl, renewInterval, demoteAfter, limit, max, restAddress, build);
    }

    /** 换成给定的 REST 服务地址。 */
    public LeaseConfig withRestAddress(String rest) {
        return new LeaseConfig(cluster, nodeId, address, ttl, renewInterval, demoteAfter, attachLimit, attachLimitMax, rest, build);
    }

    /** 换成给定的构建标识。 */
    public LeaseConfig withBuild(String id) {
        return new LeaseConfig(cluster, nodeId, address, ttl, renewInterval, demoteAfter, attachLimit, attachLimitMax, restAddress, id);
    }
}
