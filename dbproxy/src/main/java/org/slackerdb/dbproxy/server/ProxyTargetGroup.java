package org.slackerdb.dbproxy.server;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 一个别名下的一组后端 endpoint，以及连接级轮询用的游标。
 *
 * <h3>为什么把"组"和"游标"放一起</h3>
 * <p>
 * 选路是"每条新连接取下一个 endpoint"。游标必须跟着别名走，而不是跟着某一次公布的
 * 列表快照走——组播每 5 秒就会来一条 HELLO，如果每次续租都新建一个组并重置游标，
 * 轮询永远只会选中排序后的第一台。这里的做法是：列表用不可变快照替换（读侧无锁），
 * 但游标对象在 {@link #withEndpoint}/{@link #withTargets} 之间保持不变。
 * </p>
 *
 * <h3>endpoint 身份</h3>
 * <p>
 * {@code host:port}。同一台机器上可以跑多个同 data 的 dbserver（端口不同），
 * 不同机器也可能用同一个端口，所以两者都必须参与身份判定。
 * </p>
 */
public final class ProxyTargetGroup {

    /** 排序保证轮询下标稳定：同一组快照每次构造出来的顺序一致。 */
    private static final Comparator<PostgresProxyTarget> ENDPOINT_ORDER =
            Comparator.comparing((PostgresProxyTarget target) -> target.host)
                    .thenComparingInt(target -> target.port);

    private final List<PostgresProxyTarget> targets;
    private final AtomicLong cursor;

    private ProxyTargetGroup(List<PostgresProxyTarget> targets, AtomicLong cursor) {
        this.targets = targets;
        this.cursor = cursor;
    }

    public static ProxyTargetGroup empty() {
        return new ProxyTargetGroup(List.of(), new AtomicLong());
    }

    /** 仅供测试/插件直接构造一组固定 endpoint；轮询游标从 0 开始。 */
    public static ProxyTargetGroup of(List<PostgresProxyTarget> targets) {
        return new ProxyTargetGroup(sortCopy(targets), new AtomicLong());
    }

    public List<PostgresProxyTarget> targets() {
        return targets;
    }

    public int size() {
        return targets.size();
    }

    public boolean isEmpty() {
        return targets.isEmpty();
    }

    /**
     * 代表 endpoint：排序后的第一台。
     *
     * <p>只用于状态展示与管理口转发——数据面请用 {@link #next()} 走轮询。</p>
     */
    public PostgresProxyTarget primary() {
        return targets.isEmpty() ? null : targets.get(0);
    }

    /** 取下一条连接要用的 endpoint；组为空时返回 {@code null}。 */
    public PostgresProxyTarget next() {
        List<PostgresProxyTarget> current = targets;
        int size = current.size();
        if (size == 0) {
            return null;
        }
        // floorMod：getAndIncrement 溢出成负数时也不会越界；实际不会走到溢出的那一天。
        int index = (int) Math.floorMod(cursor.getAndIncrement(), (long) size);
        return current.get(index);
    }

    public PostgresProxyTarget find(String host, int port) {
        for (PostgresProxyTarget target : targets) {
            if (sameEndpoint(target, host, port)) {
                return target;
            }
        }
        return null;
    }

    /**
     * 加入或刷新一个 endpoint（按 {@code host:port} 去重）。
     *
     * <p>共享同一个游标：续租不能让轮询重新从第一台开始。</p>
     */
    public ProxyTargetGroup withEndpoint(PostgresProxyTarget endpoint) {
        List<PostgresProxyTarget> copy = new ArrayList<>(targets.size() + 1);
        for (PostgresProxyTarget target : targets) {
            if (!sameEndpoint(target, endpoint.host, endpoint.port)) {
                copy.add(target);
            }
        }
        copy.add(endpoint);
        return new ProxyTargetGroup(sortCopy(copy), cursor);
    }

    /** 用一份新列表替换（用于租约过期与 BYE 摘除），游标保持不变。 */
    public ProxyTargetGroup withTargets(List<PostgresProxyTarget> nextTargets) {
        return new ProxyTargetGroup(sortCopy(nextTargets), cursor);
    }

    private static List<PostgresProxyTarget> sortCopy(List<PostgresProxyTarget> source) {
        List<PostgresProxyTarget> copy = new ArrayList<>(source);
        copy.sort(ENDPOINT_ORDER);
        return List.copyOf(copy);
    }

    private static boolean sameEndpoint(PostgresProxyTarget target, String host, int port) {
        return target.port == port && target.host != null && target.host.equals(host);
    }
}
