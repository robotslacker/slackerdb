package org.slackerdb.cluster.lease;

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
 */
public record LeaseConfig(
        String cluster,
        String nodeId,
        String address,
        Duration ttl,
        Duration renewInterval,
        Duration demoteAfter) {

    public LeaseConfig {
        Objects.requireNonNull(cluster, "cluster");
        Objects.requireNonNull(nodeId, "nodeId");
        Objects.requireNonNull(address, "address");
        Objects.requireNonNull(ttl, "ttl");
        Objects.requireNonNull(renewInterval, "renewInterval");
        Objects.requireNonNull(demoteAfter, "demoteAfter");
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
}
