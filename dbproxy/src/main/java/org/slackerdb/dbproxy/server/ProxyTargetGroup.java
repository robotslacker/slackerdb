package org.slackerdb.dbproxy.server;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 一个别名下的一组后端 endpoint，以及三套轮询游标：数据面 PG 连接、管理 HTTP 请求、
 * 管理 WebSocket 握手。
 *
 * <h3>为什么把"组"和"游标"放一起</h3>
 * <p>
 * 选路是"每条新连接/每个管理请求取下一个 endpoint"。游标必须跟着别名走，而不是跟着某一次公布的
 * 列表快照走——组播每 5 秒就会来一条 HELLO，如果每次续租都新建一个组并重置游标，
 * 轮询永远只会选中排序后的第一台。这里的做法是：列表用不可变快照替换（读侧无锁），
 * 但三套游标在 {@link #withEndpoint}/{@link #withTargets} 之间保持不变。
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
    // 数据面 PG 连接轮询用的游标
    private final AtomicLong cursor;
    // 管理 HTTP 按请求轮询用的游标
    private final AtomicLong managementCursor;
    // 管理 WebSocket 按握手轮询用的游标
    private final AtomicLong webSocketCursor;

    private ProxyTargetGroup(List<PostgresProxyTarget> targets, AtomicLong cursor,
                             AtomicLong managementCursor, AtomicLong webSocketCursor) {
        this.targets = targets;
        this.cursor = cursor;
        this.managementCursor = managementCursor;
        this.webSocketCursor = webSocketCursor;
    }

    public static ProxyTargetGroup empty() {
        return new ProxyTargetGroup(List.of(), new AtomicLong(), new AtomicLong(), new AtomicLong());
    }

    /** 仅供测试/插件直接构造一组固定 endpoint；三个轮询游标都从 0 开始。 */
    public static ProxyTargetGroup of(List<PostgresProxyTarget> targets) {
        return new ProxyTargetGroup(sortCopy(targets), new AtomicLong(), new AtomicLong(),
                new AtomicLong());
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
     * <p>只用于状态展示与需要"看一台"的调用方；数据面请用 {@link #next()}，管理 HTTP 请用
     * {@link #nextManagement()}，管理 WebSocket 请用 {@link #nextWebSocketManagement()}。</p>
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

    /**
     * 本次连接的候选顺序：从轮询游标指向的那台开始，依次是组内其余各台。
     *
     * <p>每次调用推进一次游标（与 {@link #next()} 相同），所以第一台仍是连接级轮询；
     * 其余各台用于第一台连不上或拒绝服务时依次重试。组为空时返回空列表。</p>
     */
    public List<PostgresProxyTarget> rotation() {
        List<PostgresProxyTarget> current = targets;
        int size = current.size();
        if (size == 0) {
            return List.of();
        }
        int start = (int) Math.floorMod(cursor.getAndIncrement(), (long) size);
        List<PostgresProxyTarget> order = new ArrayList<>(size);
        for (int k = 0; k < size; k++) {
            order.add(current.get((start + k) % size));
        }
        return order;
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
     * 取下一台“管理口可用”的 endpoint（{@code portX > 0}），用于管理 HTTP 每个请求的轮询。
     *
     * <p>使用独立游标，管理面流量不会推进数据面 PG 连接的轮询。</p>
     *
     * @return 组内没有启用管理口的 endpoint 时返回 {@code null}
     */
    public PostgresProxyTarget nextManagement() {
        return nextWithPortX(managementCursor);
    }

    /**
     * 本次管理 HTTP 请求的候选顺序：只含启用了管理口（{@code portX > 0}）的 endpoint，从管理面游标指向的那台开始，
     * 依次是其余各台。每次调用推进一次游标（与 {@link #nextManagement()} 相同），所以第一台仍是按请求轮询；
     * 其余各台用于第一台连不上时依次重试。没有启用管理口的 endpoint 时返回空列表。
     */
    public List<PostgresProxyTarget> managementRotation() {
        return rotationWithPortX(managementCursor);
    }

    /**
     * 本次 WebSocket 握手的候选顺序：与 {@link #managementRotation()} 相同，但推进的是 WebSocket 游标
     * （与 {@link #nextWebSocketManagement()} 相同），第一台仍是按握手轮询。
     */
    public List<PostgresProxyTarget> webSocketManagementRotation() {
        return rotationWithPortX(webSocketCursor);
    }

    private List<PostgresProxyTarget> rotationWithPortX(AtomicLong rotation) {
        List<PostgresProxyTarget> eligible = new ArrayList<>();
        for (PostgresProxyTarget target : targets) {
            if (target.portX > 0) {
                eligible.add(target);
            }
        }
        int size = eligible.size();
        if (size == 0) {
            return List.of();
        }
        int start = (int) Math.floorMod(rotation.getAndIncrement(), (long) size);
        List<PostgresProxyTarget> order = new ArrayList<>(size);
        for (int k = 0; k < size; k++) {
            order.add(eligible.get((start + k) % size));
        }
        return order;
    }

    /**
     * 取下一台“管理口可用”的 endpoint（{@code portX > 0}），用于 WebSocket 握手轮询。
     *
     * <p>与 HTTP 使用不同的游标：HTTP 请求量不会改变 WebSocket 的轮询顺序。握手后由调用方
     * 把上游地址钉在该连接上。</p>
     *
     * @return 组内没有启用管理口的 endpoint 时返回 {@code null}
     */
    public PostgresProxyTarget nextWebSocketManagement() {
        return nextWithPortX(webSocketCursor);
    }

    private PostgresProxyTarget nextWithPortX(AtomicLong rotation) {
        List<PostgresProxyTarget> current = targets;
        int eligible = 0;
        for (PostgresProxyTarget target : current) {
            if (target.portX > 0) {
                eligible++;
            }
        }
        if (eligible == 0) {
            return null;
        }
        int index = (int) Math.floorMod(rotation.getAndIncrement(), (long) eligible);
        for (PostgresProxyTarget target : current) {
            if (target.portX > 0) {
                if (index == 0) {
                    return target;
                }
                index--;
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
        return new ProxyTargetGroup(sortCopy(copy), cursor, managementCursor, webSocketCursor);
    }

    /** 用一份新列表替换（用于租约过期与 BYE 摘除），三个游标都保持不变。 */
    public ProxyTargetGroup withTargets(List<PostgresProxyTarget> nextTargets) {
        return new ProxyTargetGroup(sortCopy(nextTargets), cursor, managementCursor, webSocketCursor);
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
