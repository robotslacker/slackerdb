package org.slackerdb.dbproxy.instance;

import java.util.List;

/**
 * 状态列表里的一个后端：内部实例与外部注册在这里被统一成同一张表。
 *
 * <p>刻意做成不引用 {@code PostgresProxyTarget} 的扁平结构：列表/CLI/JSON 只需要这些字段，
 * 也让 instance 包不必反向依赖 server 包。</p>
 *
 * <p>外部后端可能对应<b>一组</b> endpoint（多个同 data 的 dbserver 注册到同一别名，
 * 数据面按连接轮询）。{@code pgPort}/{@code mgmtPort}/{@code target} 这些单值字段保留为
 * “代表 endpoint”（排序第一台），完整列表在 {@link #endpoints()}。</p>
 *
 * @param alias          别名（路由键）
 * @param source         内部 / 外部
 * @param state          观察态；外部后端固定为 RUNNING（组播租约在续，代理无法进一步探活）
 * @param dataName       库名（外部后端取通告里的 name）
 * @param pid            进程号；外部后端为 null
 * @param pgPort         数据端口（代表 endpoint）
 * @param mgmtPort       管理口（代表 endpoint）；未启用为 -1
 * @param health         UP/DOWN/TIMEOUT/UNKNOWN；外部后端为 UNKNOWN
 * @param uptimeSeconds  运行时长；外部后端为 null
 * @param error          无法路由/无法判断时的原因
 * @param dir            内部实例目录；外部后端为 null
 * @param target         外部后端代表 endpoint 的 {@code host:port}；内部实例为 null
 * @param endpoints      外部后端的全部 endpoint；内部实例为空列表
 */
public record BackendView(
        String alias,
        BackendSource source,
        InstanceState state,
        String dataName,
        Integer pid,
        int pgPort,
        int mgmtPort,
        String health,
        Long uptimeSeconds,
        String error,
        String dir,
        String target,
        List<Endpoint> endpoints) {

    /**
     * 一个后端 endpoint。
     *
     * @param leaseRemainingMs 距租约到期的毫秒数；{@code -1} 表示无租约（不参与过期清理）
     */
    public record Endpoint(String host, int port, int portX, String database, long leaseRemainingMs) {
        public String address() {
            return host + ":" + port;
        }
    }

    /** 是否允许生命周期操作（只有内部实例允许）。 */
    public boolean manageable() {
        return source == BackendSource.MANAGEMENT;
    }

    public static BackendView management(ObservedInstance instance) {
        return new BackendView(instance.alias(), BackendSource.MANAGEMENT, instance.state(),
                instance.dataName(), instance.pid(), instance.pgPort(), instance.mgmtPort(),
                instance.health(), instance.uptimeSeconds(), instance.error(),
                instance.dir() == null ? null : instance.dir().toString(), null, List.of());
    }

    /**
     * 外部后端：传入该别名下的全部 endpoint（按 {@code host:port} 排序）。
     *
     * <p>空列表会让代表字段为 null/-1；正常调用方不会传空。</p>
     */
    public static BackendView external(String alias, List<Endpoint> endpoints) {
        List<Endpoint> snapshot = List.copyOf(endpoints);
        Endpoint primary = snapshot.isEmpty() ? null : snapshot.get(0);
        return new BackendView(alias, BackendSource.EXTERNAL, InstanceState.RUNNING,
                primary == null ? null : primary.database(),
                null,
                primary == null ? -1 : primary.port(),
                primary == null ? -1 : primary.portX(),
                InstanceProbe.HEALTH_UNKNOWN, null, null, null,
                primary == null ? null : primary.address(),
                snapshot);
    }

    /** 外部后端是否有多台（即数据面正在轮询）。 */
    public boolean roundRobin() {
        return endpoints.size() > 1;
    }

    public String healthText() {
        return health == null || health.isEmpty() ? "-" : health;
    }

    public String pidText() {
        return pid == null ? "-" : String.valueOf(pid);
    }

    public String uptimeText() {
        if (uptimeSeconds == null || uptimeSeconds < 0) {
            return "-";
        }
        long total = uptimeSeconds;
        long days = total / 86400;
        long hours = (total % 86400) / 3600;
        long minutes = (total % 3600) / 60;
        if (days > 0) {
            return days + "d" + hours + "h";
        }
        if (hours > 0) {
            return hours + "h" + minutes + "m";
        }
        if (minutes > 0) {
            return minutes + "m";
        }
        return total + "s";
    }
}
