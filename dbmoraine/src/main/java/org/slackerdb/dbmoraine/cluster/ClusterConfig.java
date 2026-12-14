package org.slackerdb.dbmoraine.cluster;

import org.slackerdb.dbmoraine.lease.LeaseConfig;
import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.dbmoraine.Moraine;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;

/**
 * moraine 集群模式的配置，取自 {@code cluster.*} 参数（配置文件或命令行 {@code --cluster.xxx=...}）。
 * {@code ducklake_meta=moraine:...} 且配置了 {@code cluster.name} 才启用集群模式；元数据不是 moraine 时
 * dbserver 忽略 {@code cluster.*}，每个节点都直接读写（见 dbserver 的 {@code MetadataMode}）。
 *
 * <table>
 *   <caption>参数</caption>
 *   <tr><td>cluster.name</td><td>集群名，必填</td></tr>
 *   <tr><td>cluster.node_id</td><td>节点 ID，集群内唯一；默认 {@code address}</td></tr>
 *   <tr><td>cluster.address</td><td>其他节点与客户端访问本节点的 host:port，必填</td></tr>
 *   <tr><td>cluster.lease</td><td>租约对象，{@code s3://bucket/key}，必填</td></tr>
 *   <tr><td>cluster.s3_endpoint</td><td>S3 兼容存储地址（含协议）；为空时用 AWS</td></tr>
 *   <tr><td>cluster.s3_region</td><td>默认 us-east-1</td></tr>
 *   <tr><td>cluster.moraine_extension</td><td>moraine 扩展文件路径，必填</td></tr>
 *   <tr><td>cluster.attach_timeout_ms</td><td>挂载的基础上限，超时即结束进程；默认 4000。上一任没能完成挂载
 *       （超时被结束、挂载中崩溃）时，本任期的上限是上一任的两倍，直到 {@code attach_timeout_max_ms}；
 *       有一任完成挂载后回到基础值。计数存在租约对象里</td></tr>
 *   <tr><td>cluster.attach_timeout_max_ms</td><td>挂载上限加倍的封顶值；默认 60000</td></tr>
 *   <tr><td>cluster.demote_timeout_ms</td><td>降级（关闭实例）上限，超时即结束进程；默认 5000</td></tr>
 *   <tr><td>cluster.forward_wait_ms</td><td>StandBy 收到新连接而暂无可用主节点时最多等多久，超时回 57P03；默认 10000</td></tr>
 *   <tr><td>cluster.lease_ttl_ms</td><td>租约超时：StandBy 读到的租约这么久没有变化才竞选；默认 5000。
 *       StandBy 实际等待本节点与持有者（写在租约里）两者中较长的一个，各节点配置不同也不会提前竞选</td></tr>
 *   <tr><td>cluster.lease_renew_interval_ms</td><td>续约与观察租约的间隔；默认 1000</td></tr>
 *   <tr><td>cluster.lease_demote_after_ms</td><td>主节点自上次续约成功（的写入发起时刻）起这么久仍未续约成功，就停止写入并降级；
 *       默认 3000。须满足 {@code lease_renew_interval_ms < lease_demote_after_ms < lease_ttl_ms}</td></tr>
 *   <tr><td>cluster.lease_request_timeout_ms</td><td>租约存储单次请求（读、条件写）的超时，不重试；默认 1000，
 *       须短于 {@code lease_demote_after_ms}。对象存储繁忙时小对象请求可能卡住数秒，此时一并调大这四项，
 *       例如 15000 / 60000 / 1000 / 30000（请求超时 / TTL / 续约间隔 / 降级时限）</td></tr>
 *   <tr><td>cluster.lease_unreachable_halt_ms</td><td>租约存储这么久没有任何应答（读写都失败，或租约线程卡住）就结束进程，
 *       由服务管理器重启；默认 300000，0 关闭。在此之前每 30 秒重建一次租约存储的客户端。默认值长于 PoC 的
 *       {@code s3-outage-120s} 场景：S3 真的不可达时，重启也无济于事</td></tr>
 *   <tr><td>cluster.mode</td><td>{@code rest}（默认）：主节点以 DuckLake REST 服务提供 catalog，其他节点经 REST 挂载、
 *       在本机执行 SQL；{@code forward}：StandBy 把整条连接转发到主节点（将被移除）。
 *       见 docs/RESTAPI-POC-PLAN.md</td></tr>
 *   <tr><td>cluster.rest_address</td><td>{@code rest} 模式（默认）下本节点当主节点时 REST 服务的地址（host:port），
 *       其他节点经它挂载，必填。写进租约，其他节点从租约读取；监听的主机为 {@code bind}，端口取这里的端口</td></tr>
 *   <tr><td>cluster.rest_listen_port</td><td>REST 服务实际监听的端口；默认取 {@code rest_address} 的端口。
 *       两者不同只用于地址经过转换的部署（NAT、端口映射、测试用的网络故障代理）</td></tr>
 *   <tr><td>cluster.moraine_store_memory</td><td>moraine 的 {@code moraine_store_memory}：未写成 L0 的数据上限，
 *       一半即 L0 的大小；默认 8MB。新主挂载要回放上次写 L0 以来的全部 WAL，moraine 默认 1GB（64 MiB 才写一次 L0）时
 *       回放量随写入一直增长，换主时挂载会越来越慢。见 docs/CLUSTER-POC-WINDOWS-RESULTS.md 4.3 节</td></tr>
 *   <tr><td>cluster.moraine_cache_memory</td><td>moraine 的 {@code moraine_cache_memory}：进程内块缓存的内存上限，
 *       不设时用 moraine 的默认 640 MiB。缓存会长到这个上限，节点内存紧张时调小。进程内第一次挂载时生效，
 *       之后改不了</td></tr>
 * </table>
 *
 * <p>S3 凭据只从环境变量 {@code AWS_ACCESS_KEY_ID} / {@code AWS_SECRET_ACCESS_KEY} 读取，不进配置文件。
 * REST 服务的 token 同样只从环境变量 {@code SLACKERDB_CLUSTER_REST_TOKEN} 读取，可不设。
 * {@code ducklake_meta} 必须是 {@code moraine:s3://...}：只有 moraine 的写者 fencing 能保证换主时不写错。</p>
 */
public record ClusterConfig(
        String name,
        String nodeId,
        String address,
        String leaseBucket,
        String leaseKey,
        String s3Endpoint,
        String s3Region,
        String accessKey,
        String secretKey,
        String moraineExtension,
        Duration attachTimeout,
        Duration attachTimeoutMax,
        Duration demoteTimeout,
        Duration forwardWait,
        Duration leaseUnreachableHalt,
        Duration leaseTtl,
        Duration leaseRenewInterval,
        Duration leaseDemoteAfter,
        Duration leaseRequestTimeout,
        String moraineStoreMemory,
        String moraineCacheMemory,
        Mode mode,
        String restAddress,
        int restListenPort,
        String restToken) {

    public static final String PREFIX = "cluster";

    /** 非主节点怎么服务客户端。 */
    public enum Mode {
        /** StandBy 把整条连接转发到主节点。 */
        FORWARD,
        /** 非主节点经 DuckLake REST 挂载主节点提供的 catalog，在本机执行 SQL。 */
        REST
    }

    /** 默认的 {@code moraine_store_memory}：L0 每 4 MiB 写一次，新主挂载最多回放约 4 MiB 的 WAL。 */
    static final String DEFAULT_MORAINE_STORE_MEMORY = "8MB";

    private static final java.util.regex.Pattern MEMORY_SIZE =
            java.util.regex.Pattern.compile("(?i)\\d+(\\.\\d+)?\\s*(B|KB|MB|GB|KIB|MIB|GIB)");

    /**
     * 是否配置了 {@code cluster.name}。
     *
     * @param p {@code cluster.*} 参数（不含前缀）
     */
    public static boolean isConfigured(Map<String, String> p) {
        String name = p.get("name");
        return name != null && !name.isBlank();
    }

    /**
     * @param p               {@code cluster.*} 参数（不含前缀）
     * @param ducklakeEnabled {@code data_dir} 是否为 {@code :ducklake:}
     * @param ducklakeMeta    {@code ducklake_meta}
     * @param accessMode      {@code access_mode}
     * @param env             环境变量，取 S3 凭据
     */
    public static ClusterConfig from(Map<String, String> p, boolean ducklakeEnabled, String ducklakeMeta,
                                     String accessMode, Map<String, String> env) {
        String name = require(p, "name");
        String address = require(p, "address");
        String nodeId = p.getOrDefault("node_id", address).trim();
        URI lease = URI.create(require(p, "lease"));
        if (!"s3".equalsIgnoreCase(lease.getScheme()) || lease.getHost() == null
                || lease.getPath() == null || lease.getPath().length() <= 1) {
            throw new ServerException("cluster.lease must look like s3://bucket/key, got " + lease);
        }
        String accessKey = env.get("AWS_ACCESS_KEY_ID");
        String secretKey = env.get("AWS_SECRET_ACCESS_KEY");
        if (accessKey == null || accessKey.isEmpty() || secretKey == null || secretKey.isEmpty()) {
            throw new ServerException("cluster mode needs AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY in the environment");
        }
        if (!ducklakeEnabled) {
            throw new ServerException("cluster mode needs data_dir=:ducklake:");
        }
        String meta = ducklakeMeta == null ? "" : ducklakeMeta.trim();
        if (!Moraine.isMoraine(meta) || !Moraine.stripDucklakePrefix(meta).toLowerCase(Locale.ROOT).startsWith("moraine:s3://")) {
            throw new ServerException("cluster mode needs ducklake_meta=moraine:s3://..., got " + meta);
        }
        if (!"READ_WRITE".equalsIgnoreCase(accessMode)) {
            throw new ServerException("cluster mode needs access_mode=READ_WRITE");
        }
        ClusterConfig c = new ClusterConfig(
                name.trim(),
                nodeId,
                address.trim(),
                lease.getHost(),
                lease.getPath().substring(1),
                p.getOrDefault("s3_endpoint", "").trim(),
                p.getOrDefault("s3_region", "us-east-1").trim(),
                accessKey,
                secretKey,
                require(p, "moraine_extension"),
                Duration.ofMillis(Long.parseLong(p.getOrDefault("attach_timeout_ms", "4000").trim())),
                Duration.ofMillis(Long.parseLong(p.getOrDefault("attach_timeout_max_ms", "60000").trim())),
                Duration.ofMillis(Long.parseLong(p.getOrDefault("demote_timeout_ms", "5000").trim())),
                Duration.ofMillis(Long.parseLong(p.getOrDefault("forward_wait_ms", "10000").trim())),
                Duration.ofMillis(Long.parseLong(p.getOrDefault("lease_unreachable_halt_ms", "300000").trim())),
                millis(p, "lease_ttl_ms", DEFAULT_LEASE.ttl()),
                millis(p, "lease_renew_interval_ms", DEFAULT_LEASE.renewInterval()),
                millis(p, "lease_demote_after_ms", DEFAULT_LEASE.demoteAfter()),
                millis(p, "lease_request_timeout_ms", DEFAULT_LEASE_REQUEST_TIMEOUT),
                p.getOrDefault("moraine_store_memory", DEFAULT_MORAINE_STORE_MEMORY).trim(),
                p.getOrDefault("moraine_cache_memory", "").trim(),
                parseMode(p.getOrDefault("mode", "rest")),
                p.getOrDefault("rest_address", "").trim(),
                Integer.parseInt(p.getOrDefault("rest_listen_port", String.valueOf(
                        portOf(p.getOrDefault("rest_address", "").trim()))).trim()),
                env.getOrDefault("SLACKERDB_CLUSTER_REST_TOKEN", ""));
        if (c.mode() == Mode.REST && portOf(c.restAddress()) <= 0) {
            throw new ServerException("cluster.mode=rest (the default) needs cluster.rest_address as host:port, got '"
                    + c.restAddress() + "'; set it, or set cluster.mode=forward");
        }
        if (c.mode() == Mode.REST && (c.restListenPort() <= 0 || c.restListenPort() > 65535)) {
            throw new ServerException("cluster.rest_listen_port must be a port, got " + c.restListenPort());
        }
        if (!MEMORY_SIZE.matcher(c.moraineStoreMemory()).matches()) {
            throw new ServerException("cluster.moraine_store_memory must be a size such as 8MB, got "
                    + c.moraineStoreMemory());
        }
        if (!c.moraineCacheMemory().isEmpty() && !MEMORY_SIZE.matcher(c.moraineCacheMemory()).matches()) {
            throw new ServerException("cluster.moraine_cache_memory must be a size such as 256MB, got "
                    + c.moraineCacheMemory());
        }
        // 挂载期间租约照常续约、确认时复读租约，所以挂载上限不必短于租约 TTL
        if (c.attachTimeout().isNegative() || c.attachTimeout().isZero()) {
            throw new ServerException("cluster.attach_timeout_ms must be positive");
        }
        if (c.leaseUnreachableHalt().isNegative()) {
            throw new ServerException("cluster.lease_unreachable_halt_ms must not be negative");
        }
        if (c.attachTimeoutMax().compareTo(c.attachTimeout()) < 0) {
            throw new ServerException("cluster.attach_timeout_max_ms must not be shorter than cluster.attach_timeout_ms");
        }
        validateLease(c);
        return c;
    }

    /** 租约时序的默认值（{@link LeaseConfig#defaults}）：TTL 5 秒、每秒续约、3 秒未续约成功即降级。 */
    private static final LeaseConfig DEFAULT_LEASE = LeaseConfig.defaults("-", "-", "-");

    /** 租约存储单次请求超时的默认值。 */
    static final Duration DEFAULT_LEASE_REQUEST_TIMEOUT = Duration.ofSeconds(1);

    private static Duration millis(Map<String, String> p, String key, Duration defaultValue) {
        String v = p.get(key);
        if (v == null || v.isBlank()) {
            return defaultValue;
        }
        try {
            return Duration.ofMillis(Long.parseLong(v.trim()));
        } catch (NumberFormatException e) {
            throw new ServerException("cluster." + key + " must be a number of milliseconds, got " + v);
        }
    }

    /**
     * 租约时序的安全条件（与 {@link LeaseConfig} 相同，报错时用配置项的名字）：
     * {@code 0 < renew_interval < demote_after < ttl}，单次请求超时为正且短于 {@code demote_after}，
     * 否则一次卡住的续约就会让主节点降级，续约间隔没有意义。
     */
    private static void validateLease(ClusterConfig c) {
        if (!c.leaseRenewInterval().isPositive()) {
            throw new ServerException("cluster.lease_renew_interval_ms must be positive");
        }
        if (!c.leaseRequestTimeout().isPositive()) {
            throw new ServerException("cluster.lease_request_timeout_ms must be positive");
        }
        if (c.leaseRenewInterval().compareTo(c.leaseDemoteAfter()) >= 0) {
            throw new ServerException("cluster.lease_renew_interval_ms (" + c.leaseRenewInterval().toMillis()
                    + ") must be shorter than cluster.lease_demote_after_ms (" + c.leaseDemoteAfter().toMillis() + ")");
        }
        if (c.leaseDemoteAfter().compareTo(c.leaseTtl()) >= 0) {
            throw new ServerException("cluster.lease_demote_after_ms (" + c.leaseDemoteAfter().toMillis()
                    + ") must be shorter than cluster.lease_ttl_ms (" + c.leaseTtl().toMillis() + ")");
        }
        if (c.leaseRequestTimeout().compareTo(c.leaseDemoteAfter()) >= 0) {
            throw new ServerException("cluster.lease_request_timeout_ms (" + c.leaseRequestTimeout().toMillis()
                    + ") must be shorter than cluster.lease_demote_after_ms (" + c.leaseDemoteAfter().toMillis() + ")");
        }
    }

    private static Mode parseMode(String value) {
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "forward" -> Mode.FORWARD;
            case "rest" -> Mode.REST;
            default -> throw new ServerException("cluster.mode must be forward or rest, got " + value);
        };
    }

    /** 主节点 REST 服务的主机：租约里主节点 {@code address}（host:port）的 host 部分。 */
    public static String hostOf(String address) {
        String a = address.trim();
        if (a.startsWith("[")) {
            int end = a.indexOf(']');
            return end > 0 ? a.substring(1, end) : a;
        }
        int colon = a.lastIndexOf(':');
        return colon > 0 ? a.substring(0, colon) : a;
    }

    /** {@code host:port} 的端口；格式不对时返回 -1。 */
    public static int portOf(String address) {
        int colon = address.lastIndexOf(':');
        if (colon <= 0 || colon == address.length() - 1) {
            return -1;
        }
        try {
            int port = Integer.parseInt(address.substring(colon + 1));
            return port > 0 && port <= 65535 ? port : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }


    public LeaseConfig leaseConfig() {
        return new LeaseConfig(name, nodeId, address, leaseTtl, leaseRenewInterval, leaseDemoteAfter)
                .withAttachLimits(attachTimeout, attachTimeoutMax)
                .withRestAddress(mode == Mode.REST ? restAddress : "")
                .withBuild(mode == Mode.REST ? buildId() : "");
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, String> BUILD_IDS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * 本节点的构建标识：DuckDB JDBC 的版本，加 moraine 扩展文件的 SHA-256 前 16 位，如
     * {@code duckdb=2.0.1;moraine=3f9c0a1e5b7d2c48}。
     *
     * <p>{@code cluster.mode=rest} 下主节点把它写进租约，成员与它不一致时不加入：REST 协议、元数据格式都随
     * DuckLake 与 moraine 的版本变化，版本不一致时应当明确拒绝，而不是在某个 REST 请求上出错。扩展文件的摘要
     * 同时覆盖 moraine、它打包的 DuckLake，以及它编译时所针对的 DuckDB。</p>
     */
    public String buildId() {
        return BUILD_IDS.computeIfAbsent(moraineExtension, path -> "duckdb=" + duckdbVersion() + ";moraine=" + fileDigest(path));
    }

    private static String duckdbVersion() {
        try {
            Class<?> driver = Class.forName("org.duckdb.DuckDBDriver");
            String version = driver.getPackage() == null ? null : driver.getPackage().getImplementationVersion();
            if (version != null && !version.isBlank()) {
                return version;
            }
            java.security.CodeSource source = driver.getProtectionDomain().getCodeSource();
            if (source != null && source.getLocation() != null) {
                String jar = source.getLocation().getPath();
                jar = jar.substring(jar.lastIndexOf('/') + 1);
                // duckdb_jdbc-2.0.1.0.jar -> 2.0.1.0
                if (jar.startsWith("duckdb_jdbc-") && jar.endsWith(".jar")) {
                    return jar.substring("duckdb_jdbc-".length(), jar.length() - ".jar".length());
                }
                return jar;
            }
        } catch (ClassNotFoundException | SecurityException ignored) {
            // 取不到时只比较扩展文件
        }
        return "unknown";
    }

    private static String fileDigest(String path) {
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(java.nio.file.Path.of(path))) {
            java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[1 << 16];
            int n;
            while ((n = in.read(buffer)) > 0) {
                sha.update(buffer, 0, n);
            }
            return java.util.HexFormat.of().formatHex(sha.digest()).substring(0, 16);
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException e) {
            return "unreadable";
        }
    }

    /**
     * 挂载 catalog 之前执行的语句：加载 moraine 与 httpfs，设置 moraine 的未写成 L0 的数据上限，创建 S3 secret。
     * 上限用 {@code SET GLOBAL}：DuckLake 在自己的内部连接上挂载 moraine，看不到本连接的会话设置；
     * moraine 在本进程第一次挂载时读取它，之后不再变。
     * 含凭据，调用方不得记录到日志。
     */
    public java.util.List<String> preAttachSql() {
        StringBuilder secret = new StringBuilder("CREATE OR REPLACE SECRET slackerdb_cluster_s3 (TYPE s3")
                .append(", KEY_ID '").append(literal(accessKey)).append("'")
                .append(", SECRET '").append(literal(secretKey)).append("'")
                .append(", REGION '").append(literal(s3Region)).append("'");
        if (!s3Endpoint.isEmpty()) {
            URI endpoint = URI.create(s3Endpoint);
            String hostPort = endpoint.getAuthority();
            secret.append(", ENDPOINT '").append(literal(hostPort)).append("'")
                    .append(", URL_STYLE 'path'")
                    .append(", USE_SSL ").append("https".equalsIgnoreCase(endpoint.getScheme()));
        }
        secret.append(")");
        java.util.List<String> sql = new java.util.ArrayList<>(java.util.List.of(
                "LOAD httpfs",
                "LOAD '" + literal(moraineExtension) + "'",
                "SET GLOBAL moraine_store_memory = '" + literal(moraineStoreMemory) + "'"));
        if (!moraineCacheMemory.isEmpty()) {
            sql.add("SET GLOBAL moraine_cache_memory = '" + literal(moraineCacheMemory) + "'");
        }
        sql.add(secret.toString());
        return java.util.List.copyOf(sql);
    }

    private static String require(Map<String, String> p, String key) {
        String v = p.get(key);
        if (v == null || v.isBlank()) {
            throw new ServerException("cluster." + key + " must be specified in cluster mode");
        }
        return v.trim();
    }

    private static String literal(String s) {
        return s.replace("'", "''");
    }

    @Override
    public String toString() {
        // 不输出凭据
        return "ClusterConfig[name=" + name + ", nodeId=" + nodeId + ", address=" + address
                + ", lease=s3://" + leaseBucket + "/" + leaseKey + ", s3Endpoint=" + s3Endpoint
                + ", attachTimeout=" + attachTimeout + ", attachTimeoutMax=" + attachTimeoutMax
                + ", demoteTimeout=" + demoteTimeout + ", leaseUnreachableHalt=" + leaseUnreachableHalt
                + ", leaseTtl=" + leaseTtl + ", leaseRenewInterval=" + leaseRenewInterval
                + ", leaseDemoteAfter=" + leaseDemoteAfter + ", leaseRequestTimeout=" + leaseRequestTimeout
                + ", mode=" + mode + (mode == Mode.REST ? ", restAddress=" + restAddress
                + ", restToken=" + (restToken.isEmpty() ? "none" : "set") : "") + "]";
    }
}
