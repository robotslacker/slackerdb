import org.slackerdb.dbmoraine.lease.LeaseRecord;
import org.slackerdb.dbmoraine.lease.S3LeaseStore;
import org.slackerdb.dbmoraine.lease.VersionedLease;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * M4 故障注入与对账。一个程序管全部：三个 dbserver 节点（带「服务管理器」式自动重启）、
 * Toxiproxy 上的网络故障、持续写入的事务客户端、每轮注入的计时、最后的全表对账。
 *
 * <pre>
 *   scenarios &lt;name,...|all&gt; &lt;count&gt;   每类场景注入 count 次
 *   chaos &lt;minutes&gt;                     随机选场景与节点，每 30–60 秒注入一次
 * </pre>
 *
 * 环境变量：AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY；CP（dbserver 运行 classpath）；MORAINE_EXT；
 * WORK（输出目录）；可选 S3_UPSTREAM（默认 127.0.0.1:9000）、S3_BUCKET（默认 m0-probe）、
 * TOXIPROXY（默认 http://127.0.0.1:8474）、PSSUSPEND（Windows 上 PsSuspend 的路径，默认 pssuspend）。
 *
 * 拓扑：节点 x 的 S3 流量（租约、catalog、数据文件）走代理 s3-x（{@code ducklake_path} 前面写的地址）。
 * 客户端直连各节点的 PG 端口。节点的 REST 服务监听 REST_BASE+x（{@code ducklake_meta} 的 {@code rest_port}）。
 *
 * <p>集群只有 REST 方式，节点地址与 REST 地址取自 {@code bind} 与端口，不能再配置成代理的地址。因此代理 fwd-x、
 * rest-x 虽然还在，节点之间的流量却不再经过它们：依赖它们的场景（primary-partition 等切断节点间连接的故障）
 * 不再切断 StandBy 转发与成员到主节点的元数据访问，结果不能与之前的运行比较。只经过 s3-x 的场景不受影响。
 * moraine 扩展从 MORAINE_EXT 复制到 DuckDB 的默认扩展目录（集群模式只加载已有的，不安装）。</p>
 *
 * <p>计数器客户端（每个节点一个，固定连该节点）并发执行 {@code UPDATE c SET v = v + 1}；对账时要求
 * 成功次数 ≤ v ≤ 成功次数 + 结果未知次数，丢更新与幻影更新都会被发现。</p>
 */
public class ChaosRunner {

    static final String[] IDS = {"a", "b", "c"};
    static final int PG_BASE = Integer.parseInt(env("PG_BASE", "15432")), FWD_BASE = 25432, S3_BASE = 19100, PROXY_PORT = 15440;
    /** M5：设置了 PROXY_CP（dbproxy 的 classpath）时启动一个 dbproxy，节点发组播通告，另加两个经 dbproxy 的客户端。 */
    static final boolean PROXY = System.getenv("PROXY_CP") != null && !System.getenv("PROXY_CP").isEmpty();
    static final String MCAST = System.getenv().getOrDefault("MCAST", "239.255.66.77:46677");
    static final boolean WINDOWS = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    /** 集群只有 REST 方式；CLUSTER_MODE 不再起作用。 */
    static final boolean REST = true;
    static final int REST_BASE = 18500, RESTFWD_BASE = 28500;

    /** 把 MORAINE_EXT 复制到 DuckDB 的默认扩展目录 {@code ~/.duckdb/extensions/<版本>/<平台>/}。 */
    static void installMoraine() throws Exception {
        try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:duckdb:");
             java.sql.Statement st = c.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT version(), (SELECT platform FROM pragma_platform())")) {
            rs.next();
            Path dir = Path.of(System.getProperty("user.home"), ".duckdb", "extensions", rs.getString(1), rs.getString(2));
            Files.createDirectories(dir);
            Files.copy(Path.of(env("MORAINE_EXT", null)), dir.resolve("moraine.duckdb_extension"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            say("moraine extension copied to " + dir);
        }
    }

    static Path work;
    static String prefix;
    static Toxi toxi;
    static Node[] nodes;
    static Proxy proxy;
    static S3LeaseStore lease;
    static Workload workload;
    static PrintWriter events;
    static PrintWriter results;
    static final List<Iteration> done = new ArrayList<>();
    static final Map<String, Scenario> SCENARIOS = new LinkedHashMap<>();
    /** 专项：只在点名时运行，不进 all 与 chaos。 */
    static final Set<String> SPECIAL = Set.of("s3-outage-120s", "slow-machine");

    public static void main(String[] args) throws Exception {
        String ak = env("AWS_ACCESS_KEY_ID", null), sk = env("AWS_SECRET_ACCESS_KEY", null);
        String s3Up = env("S3_UPSTREAM", "127.0.0.1:9000"), bucket = env("S3_BUCKET", "m0-probe");
        prefix = "m4-" + System.currentTimeMillis() / 1000;
        work = Path.of(env("WORK", "target/" + prefix)).toAbsolutePath();
        Files.createDirectories(work);
        events = new PrintWriter(Files.newBufferedWriter(work.resolve("events.log")), true);
        results = new PrintWriter(Files.newBufferedWriter(work.resolve("results.csv")), true);
        results.println("scenario,iteration,t0,primary_before,term_before,term_after,primary_after,"
                + "recovery_ms,client_max_ms,failover_expected,note,proxy_recovery_ms,proxy_client_max_ms");
        say("prefix " + prefix + ", work " + work);

        installMoraine();
        toxi = new Toxi(env("TOXIPROXY", "http://127.0.0.1:8474"));
        toxi.reset();
        nodes = new Node[IDS.length];
        for (int i = 0; i < IDS.length; i++) {
            nodes[i] = new Node(IDS[i], PG_BASE + i, FWD_BASE + i, S3_BASE + i, bucket, ak, sk);
            toxi.proxy("s3-" + IDS[i], "127.0.0.1:" + nodes[i].s3Port, s3Up);
            toxi.proxy("fwd-" + IDS[i], "127.0.0.1:" + nodes[i].fwdPort, "127.0.0.1:" + nodes[i].pgPort);
            if (REST) {
                toxi.proxy("rest-" + IDS[i], "127.0.0.1:" + (RESTFWD_BASE + i), "127.0.0.1:" + (REST_BASE + i));
            }
        }
        lease = new S3LeaseStore(S3LeaseStore.client("http://" + s3Up, "us-east-1", ak, sk, Duration.ofSeconds(2)),
                bucket, prefix + "/lease.json");
        registerScenarios();

        int rc = 2;
        try {
            if (PROXY) {
                proxy = new Proxy();
                proxy.start();
            }
            nodes[0].start();
            waitFor("a to become primary", 60_000, () -> holder().filter("a"::equals).isPresent()
                    && Workload.probe(Workload.node(0)));
            nodes[1].start();
            nodes[2].start();
            if (REST) {
                // 成员加入前后 PG 端口有几十毫秒在换手（StandBy 监听关闭、成员实例绑定），等加入完成再测量
                for (String id : new String[]{IDS[1], IDS[2]}) {
                    waitFor(id + " to join as a member", 60_000, () -> {
                        try {
                            return Files.readString(work.resolve(id + ".log")).contains("serves as a member");
                        } catch (IOException e) {
                            return false;
                        }
                    });
                }
            }
            Workload.setup(Workload.multiHost(0));
            if (PROXY) {
                waitFor("dbproxy to route to the primary", 60_000, () -> Workload.probe(Workload.proxyUrl()));
            }
            if (!waitSteady(90_000)) {
                throw new IllegalStateException("the cluster never became steady");
            }
            workload = new Workload();
            workload.start();
            say("cluster steady; latency direct " + Workload.latency(Workload.node(0), 1000)
                    + ", via standby " + Workload.latency(Workload.node(1), 1000)
                    + (PROXY ? ", via dbproxy " + Workload.latency(Workload.proxyUrl(), 1000) : ""));
            switch (args[0]) {
                case "scenarios" -> {
                    List<String> names = "all".equals(args[1])
                            ? SCENARIOS.keySet().stream().filter(n -> !SPECIAL.contains(n)).toList()
                            : List.of(args[1].split(","));
                    int count = Integer.parseInt(args[2]);
                    for (String name : names) {
                        Scenario s = Objects.requireNonNull(SCENARIOS.get(name), "unknown scenario " + name);
                        for (int i = 1; i <= count; i++) {
                            runIteration(s, i);
                        }
                    }
                }
                case "chaos" -> {
                    long end = System.currentTimeMillis() + Long.parseLong(args[1]) * 60_000;
                    List<Scenario> pool = SCENARIOS.values().stream().filter(x -> !SPECIAL.contains(x.name())).toList();
                    int i = 0;
                    while (System.currentTimeMillis() < end) {
                        Scenario s = pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
                        runIteration(s, ++i);
                        sleep(ThreadLocalRandom.current().nextLong(30_000, 60_001));
                    }
                }
                default -> throw new IllegalArgumentException(args[0]);
            }
        } catch (Exception e) {
            say("aborted: " + e);
            e.printStackTrace();
        } finally {
            if (workload != null) {
                workload.stop();
                toxi.reset();
                waitSteady(90_000);
                try {
                    rc = Reconcile.run(workload);
                } catch (Exception e) {
                    // 对账失败也要停掉节点，不然残留的进程占着端口，下一轮起不来
                    say("reconcile failed: " + e);
                    e.printStackTrace();
                    rc = 3;
                }
            }
            for (Node n : nodes) {
                n.stop();
            }
            if (proxy != null) {
                proxy.stop();
            }
            Summary.write(rc);
            lease.close();
        }
        System.exit(rc);
    }

    // ---------------------------------------------------------------- scenarios

    /** 一类故障：inject 注入并返回「愈合」动作；expectFailover 表示应当换主。 */
    record Scenario(String name, boolean expectFailover, long healAfterMs, Injector inject) {}

    interface Injector {
        Runnable inject(Node primary, List<Node> standbys) throws Exception;
    }

    static void registerScenarios() {
        add(new Scenario("crash", true, 0, (p, s) -> {
            p.kill();
            return () -> {};
        }));
        // 主节点所在机器丢失：杀掉后 30 秒内不重启（其余场景里被杀的节点 1 秒后就以 StandBy 回来）
        add(new Scenario("crash-stay-down", true, 0, (p, s) -> {
            p.holdRestartMs = 30_000;
            p.kill();
            return () -> {};
        }));
        add(new Scenario("pause", true, 9_000, (p, s) -> {
            p.pause();
            return p::resume;
        }));
        // 主节点到 S3：请求照常到达存储，响应全部丢失（最难处理的一种：写入可能已生效）
        add(new Scenario("primary-s3-blackhole", true, 12_000, (p, s) -> {
            toxi.toxic("s3-" + p.id, "bh", "timeout", "downstream", Map.of("timeout", 0));
            return () -> toxi.removeToxic("s3-" + p.id, "bh");
        }));
        // 主节点与其他节点之间断开（StandBy 转发不到它；rest 模式下成员也取不到元数据），各节点仍能访问 S3：不应换主
        add(new Scenario("primary-partition", false, 15_000, (p, s) -> {
            toxi.enable("fwd-" + p.id, false);
            if (REST) {
                toxi.enable("rest-" + p.id, false);
            }
            return () -> {
                toxi.enable("fwd-" + p.id, true);
                if (REST) {
                    toxi.enable("rest-" + p.id, true);
                }
            };
        }));
        add(new Scenario("s3-outage-30s", true, 30_000, (p, s) -> {
            for (String id : IDS) {
                toxi.enable("s3-" + id, false);
            }
            return () -> {
                for (String id : IDS) {
                    toxi.enable("s3-" + id, true);
                }
            };
        }));
        add(new Scenario("s3-outage-120s", true, 120_000, (p, s) -> {
            for (String id : IDS) {
                toxi.enable("s3-" + id, false);
            }
            return () -> {
                for (String id : IDS) {
                    toxi.enable("s3-" + id, true);
                }
            };
        }));
        // 新主在挂载过程中崩溃：杀主节点，等新任期出现，立刻杀新持有者
        add(new Scenario("attach-crash", true, 0, (p, s) -> {
            long term = term();
            p.kill();
            Optional<String> next = waitNewHolder(term, p.id, 20_000);
            next.ifPresent(id -> {
                event("attach-crash: killing " + id + " while it attaches");
                node(id).kill();
            });
            return () -> {};
        }));
        // 接管互相封锁专项：新主的 S3 加 1.5 秒延迟，拖慢它的挂载与续约
        add(new Scenario("slow-attach", true, 0, (p, s) -> {
            long term = term();
            p.kill();
            Optional<String> next = waitNewHolder(term, p.id, 20_000);
            if (next.isEmpty()) {
                return () -> {};
            }
            String id = next.get();
            event("slow-attach: 1500 ms latency on s3-" + id);
            toxi.toxic("s3-" + id, "slow", "latency", "downstream", Map.of("latency", 1500));
            return () -> toxi.removeToxic("s3-" + id, "slow");
        }));
        // 整机变慢专项（不在 all / chaos 里）：所有节点的 S3 都加 SLOW_MACHINE_LATENCY_MS（默认 250）延迟，
        // 每个节点的挂载都超过 4 秒基础上限，再杀掉主节点。挂载上限不加倍时每个节点都在同一处被结束、
        // 一直选不出主；加倍后第二或第三任能挂载完成。延迟持续 60 秒后撤掉
        add(new Scenario("slow-machine", true, 60_000, (p, s) -> {
            int latency = Integer.parseInt(env("SLOW_MACHINE_LATENCY_MS", "250"));
            event("slow-machine: " + latency + " ms latency on every node's S3");
            for (String id : IDS) {
                toxi.toxic("s3-" + id, "slowall", "latency", "downstream", Map.of("latency", latency));
            }
            p.kill();
            return () -> {
                for (String id : IDS) {
                    toxi.removeToxic("s3-" + id, "slowall");
                }
            };
        }));
        add(new Scenario("standby-crash", false, 0, (p, s) -> {
            s.get(ThreadLocalRandom.current().nextInt(s.size())).kill();
            return () -> {};
        }));
        // StandBy 重启并清空本地目录
        add(new Scenario("standby-restart-wiped", false, 0, (p, s) -> {
            Node n = s.get(ThreadLocalRandom.current().nextInt(s.size()));
            n.wipeOnRestart = true;
            n.kill();
            return () -> {};
        }));
    }

    static void add(Scenario s) {
        SCENARIOS.put(s.name(), s);
    }

    record Iteration(String scenario, int n, long t0, String before, long termBefore, long termAfter, String after,
                     long recoveryMs, long clientMaxMs, boolean expectFailover, String note,
                     long proxyRecoveryMs, long proxyClientMaxMs) {}

    static void runIteration(Scenario s, int n) throws Exception {
        sleep(1_000);
        if (!waitSteady(120_000)) {
            event(s.name() + " #" + n + ": cluster not steady after 120 s; skipping");
            record(new Iteration(s.name(), n, System.currentTimeMillis(), "?", -1, -1, "?", -1, -1,
                    s.expectFailover(), "not steady", -1, -1));
            return;
        }
        LeaseRecord before = current().orElseThrow();
        Node primary = node(before.holder());
        List<Node> standbys = Arrays.stream(nodes).filter(x -> x != primary).toList();
        long t0 = System.currentTimeMillis();
        event(s.name() + " #" + n + ": inject on primary " + primary.id + " (term " + before.term() + ")");
        Runnable heal = s.inject().inject(primary, standbys);
        long healAt = t0 + s.healAfterMs();
        boolean healed = false;
        long deadline = t0 + Math.max(60_000, s.healAfterMs() + 45_000);
        long recovery = -1, proxyRecovery = -1;
        while (System.currentTimeMillis() < deadline) {
            if (!healed && System.currentTimeMillis() >= healAt) {
                heal.run();
                healed = true;
                event(s.name() + " #" + n + ": healed");
            }
            recovery = workload.firstOkAfter(t0, Workload.PROBE);
            proxyRecovery = PROXY ? workload.firstOkAfter(t0, Workload.PROXY_PROBE) : -1;
            if (healed && recovery >= 0 && (!PROXY || proxyRecovery >= 0)) {
                break;
            }
            sleep(100);
        }
        if (!healed) {
            heal.run();
        }
        sleep(2_000);
        LeaseRecord after = current().orElse(before);
        long clientMax = workload.maxGapAround(t0, System.currentTimeMillis(), 0, 1, 2);
        long proxyClientMax = PROXY ? workload.maxGapAround(t0, System.currentTimeMillis(), Workload.PROXY_CLIENT) : -1;
        String note = "";
        if (s.expectFailover() && after.term() == before.term()) {
            note = "no failover";
        } else if (!s.expectFailover() && after.term() != before.term()) {
            note = "unexpected failover";
        }
        if (recovery < 0) {
            note = (note.isEmpty() ? "" : note + "; ") + "no write within " + (deadline - t0) / 1000 + " s";
        }
        if (PROXY && proxyRecovery < 0) {
            note = (note.isEmpty() ? "" : note + "; ") + "no write via dbproxy within " + (deadline - t0) / 1000 + " s";
        }
        record(new Iteration(s.name(), n, t0, before.holder(), before.term(), after.term(), after.holder(),
                recovery < 0 ? -1 : recovery - t0, clientMax, s.expectFailover(), note,
                proxyRecovery < 0 ? -1 : proxyRecovery - t0, proxyClientMax));
    }

    static void record(Iteration it) {
        done.add(it);
        results.printf("%s,%d,%d,%s,%d,%d,%s,%d,%d,%s,%s,%d,%d%n", it.scenario(), it.n(), it.t0(), it.before(),
                it.termBefore(), it.termAfter(), it.after(), it.recoveryMs(), it.clientMaxMs(), it.expectFailover(),
                it.note(), it.proxyRecoveryMs(), it.proxyClientMaxMs());
        say(String.format("%s #%d: %s(t%d) -> %s(t%d), writes back after %d ms, client max gap %d ms%s %s",
                it.scenario(), it.n(), it.before(), it.termBefore(), it.after(), it.termAfter(), it.recoveryMs(),
                it.clientMaxMs(), PROXY ? String.format("; via dbproxy: back after %d ms, client max gap %d ms",
                        it.proxyRecoveryMs(), it.proxyClientMaxMs()) : "", it.note()));
    }

    // ---------------------------------------------------------------- cluster state

    static Optional<LeaseRecord> current() {
        try {
            return lease.read().map(VersionedLease::record);
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    static long term() {
        return current().map(LeaseRecord::term).orElse(0L);
    }

    static Optional<String> holder() {
        return current().filter(r -> !r.released()).map(LeaseRecord::holder);
    }

    static Optional<String> waitNewHolder(long term, String not, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Optional<LeaseRecord> r = current();
            if (r.isPresent() && r.get().term() > term && !r.get().holder().equals(not) && !r.get().released()) {
                return Optional.of(r.get().holder());
            }
            sleep(20);
        }
        return Optional.empty();
    }

    static Node node(String id) {
        return Arrays.stream(nodes).filter(n -> n.id.equals(id)).findFirst().orElseThrow();
    }

    /**
     * 稳定：三个进程都在；租约有持有者且在续约；经每个节点（含两次转发）都能执行一条语句；最近 2 秒有成功写入。
     */
    /** 最近一次不稳定的原因，写进事件日志便于排查。 */
    static volatile String unsteady = "";
    static volatile String lastUnsteady = "";

    static boolean waitSteady(long timeoutMs) {
        long started = System.currentTimeMillis();
        long deadline = started + timeoutMs;
        Map<String, Integer> reasons = new TreeMap<>();
        while (System.currentTimeMillis() < deadline) {
            if (steady()) {
                if (System.currentTimeMillis() - started > 10_000) {
                    event("steady after " + (System.currentTimeMillis() - started) + " ms; not steady because " + reasons);
                }
                return true;
            }
            // 数字（毫秒、任期）各次不同：归并时换成 #，免得每次都成一条
            reasons.merge(unsteady.replaceAll("\\d+", "#"), 1, Integer::sum);
            lastUnsteady = unsteady;
            sleep(500);
        }
        event("not steady for " + timeoutMs + " ms because " + reasons + "; last: " + lastUnsteady);
        return false;
    }

    static boolean steady() {
        for (Node n : nodes) {
            if (!n.alive()) {
                unsteady = "node " + n.id + " not running";
                return false;
            }
        }
        Optional<LeaseRecord> first = current();
        long firstAt = System.currentTimeMillis();
        if (first.isEmpty() || first.get().released()) {
            unsteady = "no lease holder";
            return false;
        }
        for (int i = 0; i < nodes.length; i++) {
            String failure = Workload.probeFailure(Workload.node(i));
            if (failure != null) {
                unsteady = "probe via " + IDS[i] + ": " + failure;
                return false;
            }
        }
        if (PROXY) {
            String failure = Workload.probeFailure(Workload.proxyUrl());
            if (failure != null) {
                unsteady = "probe via dbproxy: " + failure;
                return false;
            }
        }
        // 续约间隔 1 秒：两次读取至少隔 1.2 秒，才能确认租约在续
        long wait = 1_200 - (System.currentTimeMillis() - firstAt);
        if (wait > 0) {
            sleep(wait);
        }
        Optional<LeaseRecord> second = current();
        if (second.isEmpty() || second.get().term() != first.get().term()
                || second.get().renewCount() <= first.get().renewCount()) {
            unsteady = "lease not renewing";
            return false;
        }
        if (workload != null && workload.running && workload.lastOkAgeMs() >= 2_000) {
            unsteady = "no successful write for 2 s";
            return false;
        }
        return true;
    }

    static void waitFor(String what, long timeoutMs, Supplier<Boolean> condition) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (!condition.get()) {
            if (System.currentTimeMillis() > deadline) {
                throw new IllegalStateException("timed out waiting for " + what);
            }
            sleep(200);
        }
    }

    // ---------------------------------------------------------------- nodes

    /**
     * Windows 上暂停/恢复节点进程。
     *
     * <p>原方案是 Sysinternals PsSuspend，但本机 Windows 11 26100 上 PsSuspend 1.09 对任何进程都报
     * 「Process does not exist」；并且由 ChaosRunner 启动的外部工具打不开同级的节点进程（受限令牌下
     * 返回 access denied）。改用 FFM 直接调用 ntdll：ChaosRunner 是节点的父进程，可以 OpenProcess。
     * 需要以 {@code --enable-preview --source 21} 启动（Java 21 的 FFM 仍是 preview）。
     */
    static final class Suspend {
        static final MethodHandle OPEN, CLOSE, SUS, RES;

        static {
            try {
                Linker linker = Linker.nativeLinker();
                SymbolLookup k32 = SymbolLookup.libraryLookup("kernel32.dll", Arena.global());
                OPEN = linker.downcallHandle(k32.find("OpenProcess").orElseThrow(),
                        FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT,
                                ValueLayout.JAVA_BOOLEAN, ValueLayout.JAVA_INT));
                CLOSE = linker.downcallHandle(k32.find("CloseHandle").orElseThrow(),
                        FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.JAVA_LONG));
                SymbolLookup nt = SymbolLookup.libraryLookup("ntdll.dll", Arena.global());
                SUS = linker.downcallHandle(nt.find("NtSuspendProcess").orElseThrow(),
                        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
                RES = linker.downcallHandle(nt.find("NtResumeProcess").orElseThrow(),
                        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
            } catch (Throwable t) {
                throw new ExceptionInInitializerError(t);
            }
        }

        static void apply(long pid, boolean resume) throws IOException {
            try {
                long h = (long) OPEN.invoke(0x800, false, (int) pid);
                if (h == 0) {
                    throw new IOException((resume ? "resume" : "suspend") + " pid " + pid + ": OpenProcess failed");
                }
                try {
                    int rc = (int) (resume ? RES : SUS).invoke(h);
                    if (rc != 0) {
                        throw new IOException((resume ? "resume" : "suspend") + " pid " + pid
                                + ": ntstatus 0x" + Integer.toHexString(rc));
                    }
                } finally {
                    CLOSE.invoke(h);
                }
            } catch (IOException e) {
                throw e;
            } catch (Throwable t) {
                throw new IOException(t);
            }
        }
    }

    /** 一个 dbserver 进程，由「服务管理器」线程看护：进程退出后 1 秒重启。 */
    static final class Node {
        final String id;
        final int pgPort, fwdPort, s3Port;
        final Path conf, home, out;
        final Map<String, String> env;
        volatile Process process;
        volatile boolean supervised;
        volatile boolean wipeOnRestart;
        /** 下次重启前额外等待的毫秒数（模拟整台机器丢失），用一次即清零。 */
        volatile long holdRestartMs;
        volatile long startedAt;
        Thread supervisor;

        Node(String id, int pgPort, int fwdPort, int s3Port, String bucket, String ak, String sk) throws IOException {
            this.id = id;
            this.pgPort = pgPort;
            this.fwdPort = fwdPort;
            this.s3Port = s3Port;
            this.home = work.resolve("home-" + id);
            this.out = work.resolve(id + ".out");
            this.conf = work.resolve(id + ".conf");
            this.env = Map.of("AWS_ACCESS_KEY_ID", ak, "AWS_SECRET_ACCESS_KEY", sk);
            Files.writeString(conf, String.join("\n",
                    "data=lake",
                    "data_dir=:ducklake:",
                    "ducklake_meta=moraine:s3://" + bucket + "/" + prefix + "/lake?rest_port="
                            + (REST_BASE + Arrays.asList(IDS).indexOf(id)),
                    "ducklake_path=us-east-1:http://127.0.0.1:" + s3Port + "/" + bucket + "/" + prefix + "/data/",
                    // dbproxy 以组播报文的源地址为后端地址（Mac 上即使从 lo0 发出，源地址也是网卡地址），
                    // 所以 dbproxy 模式下节点要监听全部地址
                    "bind=" + (PROXY ? "0.0.0.0" : "127.0.0.1"),
                    "port=" + pgPort,
                    "log=" + slashPath(work.resolve(id + ".log")),
                    "log_level=INFO",
                    "pid=",
                    "cluster.lease=s3://" + bucket + "/" + prefix + "/lease.json",
                    // 自动维护默认关闭，闸口 3 的基线与之前的运行可比；LAKE_MAINTENANCE=true 时开启（验证维护中换主）
                    "lake.moraine.maintenance=" + env("LAKE_MAINTENANCE", "false"),
                    // DuckDB 线程数；不设时按 dbserver 默认（与内存有关）。设为 ≥ 2 可验证显式 COMMIT 不再栈溢出（moraine #579）
                    env("THREADS", "").isEmpty() ? "" : "threads=" + env("THREADS", ""),
                    // 挂载上限加倍的封顶值；设为 4000 即关闭加倍（旧行为），用于 slow-machine 对照
                    env("ATTACH_TIMEOUT_MAX_MS", "").isEmpty() ? "" : "cluster.attach_timeout_max_ms=" + env("ATTACH_TIMEOUT_MAX_MS", ""),
                    PROXY ? "advertise_address=" + MCAST : "",
                    ""));
        }

        void start() {
            supervised = true;
            supervisor = Thread.ofPlatform().daemon().name("supervise-" + id).start(() -> {
                while (supervised) {
                    try {
                        if (wipeOnRestart) {
                            wipe(home);
                            wipeOnRestart = false;
                            event("node " + id + ": local directory wiped");
                        }
                        Files.createDirectories(home);
                        String java = ProcessHandle.current().info().command().orElse("java");
                        ProcessBuilder pb = new ProcessBuilder(java, "-cp", env("CP", null),
                                "org.slackerdb.dbserver.Main", "start", "--conf", conf.toString())
                                .directory(home.toFile())
                                .redirectErrorStream(true)
                                .redirectOutput(ProcessBuilder.Redirect.appendTo(out.toFile()));
                        pb.environment().putAll(env);
                        process = pb.start();
                        startedAt = System.currentTimeMillis();
                        event("node " + id + ": started pid " + process.pid());
                        int code = process.waitFor();
                        event("node " + id + ": exited with " + code);
                    } catch (IOException e) {
                        event("node " + id + ": cannot start: " + e.getMessage());
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (supervised) {
                        sleep(1_000);
                        long hold = holdRestartMs;
                        if (hold > 0) {
                            holdRestartMs = 0;
                            event("node " + id + ": held down for " + hold + " ms");
                            sleep(hold);
                        }
                    }
                }
            });
        }

        boolean alive() {
            Process p = process;
            return p != null && p.isAlive();
        }

        void kill() {
            Process p = process;
            event("node " + id + ": kill -9 pid " + p.pid());
            p.destroyForcibly();
        }

        void pause() throws IOException, InterruptedException {
            event("node " + id + ": pause");
            if (WINDOWS) {
                Suspend.apply(process.pid(), false);
            } else {
                exec(List.of("kill", "-STOP", String.valueOf(process.pid())));
            }
        }

        void resume() {
            event("node " + id + ": resume");
            try {
                if (WINDOWS) {
                    Suspend.apply(process.pid(), true);
                } else {
                    exec(List.of("kill", "-CONT", String.valueOf(process.pid())));
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        void stop() {
            supervised = false;
            Process p = process;
            if (p != null) {
                p.destroy();
                try {
                    if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                        p.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /** M5：一个 dbproxy 进程，只从组播发现后端；本身不注入故障，退出后同样 1 秒重启。 */
    static final class Proxy {
        final Path conf = work.resolve("proxy.conf"), out = work.resolve("proxy.out");
        volatile Process process;
        volatile boolean supervised;

        Proxy() throws IOException {
            Files.writeString(conf, String.join("\n",
                    "bind=127.0.0.1",
                    "port=" + PROXY_PORT,
                    "log=" + slashPath(work.resolve("proxy.log")),
                    "log_level=INFO",
                    "pid=",
                    "listener_address=" + MCAST,
                    ""));
        }

        void start() {
            supervised = true;
            Thread.ofPlatform().daemon().name("supervise-proxy").start(() -> {
                while (supervised) {
                    try {
                        String java = ProcessHandle.current().info().command().orElse("java");
                        process = new ProcessBuilder(java, "-cp", env("PROXY_CP", null),
                                "org.slackerdb.dbproxy.Main", "start", "--conf", conf.toString())
                                .directory(work.toFile())
                                .redirectErrorStream(true)
                                .redirectOutput(ProcessBuilder.Redirect.appendTo(out.toFile()))
                                .start();
                        event("dbproxy: started pid " + process.pid());
                        event("dbproxy: exited with " + process.waitFor());
                    } catch (IOException e) {
                        event("dbproxy: cannot start: " + e.getMessage());
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (supervised) {
                        sleep(1_000);
                    }
                }
            });
        }

        void stop() {
            supervised = false;
            Process p = process;
            if (p != null) {
                p.destroy();
                try {
                    if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                        p.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    static void exec(List<String> cmd) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes());
        if (p.waitFor() != 0) {
            throw new IOException(cmd + " failed: " + output);
        }
    }

    static void wipe(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }

    // ---------------------------------------------------------------- toxiproxy

    static final class Toxi {
        final String base;
        final HttpClient http = HttpClient.newHttpClient();

        Toxi(String base) {
            this.base = base;
        }

        String call(String method, String path, String body) {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(5));
                b = body == null ? b.method(method, HttpRequest.BodyPublishers.noBody())
                        : b.method(method, HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", "application/json");
                HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() >= 300 && r.statusCode() != 409 && !("DELETE".equals(method) && r.statusCode() == 404)) {
                    throw new IllegalStateException(method + " " + path + " -> " + r.statusCode() + " " + r.body());
                }
                return r.body();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }

        void reset() {
            call("POST", "/reset", null);
        }

        void proxy(String name, String listen, String upstream) {
            call("DELETE", "/proxies/" + name, null);
            call("POST", "/proxies", "{\"name\":\"" + name + "\",\"listen\":\"" + listen + "\",\"upstream\":\""
                    + upstream + "\",\"enabled\":true}");
        }

        void enable(String name, boolean enabled) {
            event("toxiproxy: " + name + (enabled ? " enabled" : " disabled"));
            call("POST", "/proxies/" + name, "{\"enabled\":" + enabled + "}");
        }

        void toxic(String proxy, String name, String type, String stream, Map<String, Integer> attributes) {
            event("toxiproxy: " + proxy + " +" + type + " " + attributes);
            String attrs = attributes.entrySet().stream().map(e -> "\"" + e.getKey() + "\":" + e.getValue())
                    .collect(Collectors.joining(","));
            call("POST", "/proxies/" + proxy + "/toxics", "{\"name\":\"" + name + "\",\"type\":\"" + type
                    + "\",\"stream\":\"" + stream + "\",\"attributes\":{" + attrs + "}}");
        }

        void removeToxic(String proxy, String name) {
            event("toxiproxy: " + proxy + " -" + name);
            call("DELETE", "/proxies/" + proxy + "/toxics/" + name, null);
        }
    }

    // ---------------------------------------------------------------- workload

    enum Outcome { OK, FAIL, UNKNOWN }

    /** 一个事务：client 的第 txn 个事务，写入 seq 从 firstSeq 起的 rows 行。 */
    record Txn(int client, long txn, long firstSeq, int rows, long start, long end, long commitMs,
               Outcome outcome, String stage, String sqlState, String message) {}

    static final class Workload {
        static final int ROWS = 5;
        static final String OPTS = "connectTimeout=2&socketTimeout=15&loginTimeout=15";
        /**
         * 客户端：0–2 用多主机串（起点不同），3 固定连 b、4 固定连 c；5 是探针：每个事务新开一条连接（多主机串，起点轮换），
         * 用它测「集群恢复时间」——已有连接卡在暂停的主节点上时，0–2 要等连接断开才会重连，测到的是客户端感知时间。
         */
        static final int PROBE = 5;
        /** M5：6 经 dbproxy 的长连接客户端，7 经 dbproxy 的探针（每个事务新开连接）。 */
        static final int PROXY_CLIENT = 6, PROXY_PROBE = 7;
        static final int CLIENTS = PROXY ? 8 : 6;
        final ConcurrentLinkedQueue<Txn> txns = new ConcurrentLinkedQueue<>();
        final List<Thread> threads = new ArrayList<>();
        final PrintWriter log;
        volatile boolean running;
        volatile long lastOk;

        Workload() throws IOException {
            log = new PrintWriter(Files.newBufferedWriter(work.resolve("txns.log")), true);
        }

        static String node(int i) {
            return "jdbc:postgresql://127.0.0.1:" + (PG_BASE + i) + "/lake?" + OPTS;
        }

        static String multiHost(int first) {
            StringBuilder hosts = new StringBuilder();
            for (int k = 0; k < IDS.length; k++) {
                hosts.append(k == 0 ? "" : ",").append("127.0.0.1:").append(PG_BASE + (first + k) % IDS.length);
            }
            return "jdbc:postgresql://" + hosts + "/lake?" + OPTS;
        }

        /**
         * 对账要把整表读回 Java；15 秒 socketTimeout 在 Windows 上不够（A 轮 68 万行超时），只给对账连接放宽。
         * 直接连当前主节点：REST 模式下快照列表在主节点本地读，不经成员的 REST 中继（Windows 第五轮 C 轮
         * 经成员列 39 万个快照超过 10 分钟）。读不到租约时退回多主机串。
         */
        static String reconcileUrl() {
            String url = multiHost(0);
            Optional<String> primary = holder();
            for (int i = 0; i < IDS.length; i++) {
                if (primary.isPresent() && primary.get().equals(IDS[i])) {
                    url = node(i);
                }
            }
            return url.replace("socketTimeout=15", "socketTimeout=600");
        }

        static String proxyUrl() {
            return "jdbc:postgresql://127.0.0.1:" + PROXY_PORT + "/lake?" + OPTS;
        }

        static String url(int client) {
            if (client == PROXY_CLIENT || client == PROXY_PROBE) {
                return proxyUrl();
            }
            return client < 3 || client == PROBE ? multiHost(client % 3) : node(client - 2);
        }

        static boolean multiHostClient(int client) {
            return client < 3;
        }

        static void setup(String url) throws SQLException {
            try (Connection c = DriverManager.getConnection(url, "u", "p"); Statement s = c.createStatement()) {
                s.execute("CREATE TABLE IF NOT EXISTS t(client INTEGER, seq BIGINT, txn BIGINT, ts BIGINT)");
                s.execute("CREATE TABLE IF NOT EXISTS c(k INTEGER, v BIGINT)");
                s.execute("INSERT INTO c SELECT 1, 0 WHERE NOT EXISTS (SELECT 1 FROM c)");
            }
        }

        static boolean probe(String url) {
            return probeFailure(url) == null;
        }

        /** 经 url 执行一条语句；成功返回 null，失败返回 SQLSTATE 与消息。 */
        static String probeFailure(String url) {
            // 超过 StandBy 等主节点的 forward_wait（10 秒）：转发不了时能收到 57P03 及其原因，而不是自己先超时
            try (Connection c = DriverManager.getConnection(url.replace("loginTimeout=15", "loginTimeout=12")
                    .replace("socketTimeout=15", "socketTimeout=12"), "u", "p");
                 Statement s = c.createStatement()) {
                s.execute("SELECT 1");
                return null;
            } catch (SQLException e) {
                String m = String.valueOf(e.getMessage());
                return e.getSQLState() + " " + (m.length() > 300 ? m.substring(0, 300) : m);
            }
        }

        static String latency(String url, int n) throws SQLException {
            long[] us = new long[n];
            try (Connection c = DriverManager.getConnection(url, "u", "p"); Statement s = c.createStatement()) {
                for (int i = 0; i < 50; i++) {
                    s.execute("SELECT 1");
                }
                for (int i = 0; i < n; i++) {
                    long t0 = System.nanoTime();
                    s.execute("SELECT 1");
                    us[i] = (System.nanoTime() - t0) / 1000;
                }
            }
            Arrays.sort(us);
            return "p50 " + us[n / 2] + " us, p99 " + us[n * 99 / 100] + " us";
        }

        /** 确定没有提交的 SQLSTATE：闸门拒绝、被 fence、提交冲突。 */
        static boolean definiteFailure(String state) {
            return "57P03".equals(state) || "25006".equals(state) || "40001".equals(state);
        }

        /** 计数器客户端的结果：成功、确定失败、结果未知。 */
        final java.util.concurrent.atomic.AtomicLong counterOk = new java.util.concurrent.atomic.AtomicLong(),
                counterFail = new java.util.concurrent.atomic.AtomicLong(),
                counterConflict = new java.util.concurrent.atomic.AtomicLong(),
                counterUnknown = new java.util.concurrent.atomic.AtomicLong();

        void start() {
            running = true;
            for (int i = 0; i < CLIENTS; i++) {
                int client = i;
                threads.add(Thread.ofPlatform().name("client-" + i).start(() -> loop(client)));
            }
            for (int i = 0; i < IDS.length; i++) {
                int n = i;
                threads.add(Thread.ofPlatform().name("counter-" + IDS[i]).start(() -> counterLoop(n)));
            }
        }

        void stop() throws InterruptedException {
            running = false;
            for (Thread t : threads) {
                t.join(30_000);
            }
        }

        /** 固定连节点 n，自动提交执行 UPDATE c SET v = v + 1，约每 100 ms 一次。 */
        private void counterLoop(int n) {
            Connection c = null;
            String url = node(n);
            while (running) {
                long start = System.currentTimeMillis();
                boolean executing = false;
                try {
                    if (c == null) {
                        c = DriverManager.getConnection(url, "u", "p");
                    }
                    try (Statement s = c.createStatement()) {
                        executing = true;
                        s.executeUpdate("UPDATE c SET v = v + 1 WHERE k = 1");
                    }
                    counterOk.incrementAndGet();
                } catch (SQLException e) {
                    String state = String.valueOf(e.getSQLState());
                    if ("40001".equals(state)) {
                        counterConflict.incrementAndGet();
                    } else if (!executing || definiteFailure(state)) {
                        counterFail.incrementAndGet();
                    } else {
                        counterUnknown.incrementAndGet();
                    }
                    if (!"40001".equals(state) && c != null) {
                        try {
                            c.close();
                        } catch (SQLException ignored) {
                        }
                        c = null;
                    }
                }
                long left = 100 - (System.currentTimeMillis() - start);
                if (left > 0) {
                    sleep(left);
                }
            }
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException ignored) {
                }
            }
        }

        long lastOkAgeMs() {
            return System.currentTimeMillis() - lastOk;
        }

        /** 第一个在 t0 之后开始、并且成功提交的探针事务的结束时间；没有则 -1。 */
        long firstOkAfter(long t0, int probe) {
            return txns.stream().filter(x -> x.client() == probe && x.outcome() == Outcome.OK && x.start() > t0)
                    .mapToLong(Txn::end).min().orElse(-1);
        }

        /** 给定客户端在 [t0, t1] 内相邻两次成功提交（以结束时间计）之间的最大间隔，按客户端取最大。 */
        long maxGapAround(long t0, long t1, int... clients) {
            long worst = 0;
            for (int client : clients) {
                int c = client;
                List<Long> ends = txns.stream().filter(x -> x.client() == c && x.outcome() == Outcome.OK)
                        .map(Txn::end).sorted().toList();
                long prev = -1;
                for (long e : ends) {
                    if (prev >= 0 && e >= t0 && prev <= t1) {
                        worst = Math.max(worst, e - prev);
                    }
                    prev = e;
                }
            }
            return worst;
        }

        private void loop(int client) {
            Connection c = null;
            long seq = 0, txn = 0;
            String url = url(client);
            while (running) {
                long start = System.currentTimeMillis();
                txn++;
                long firstSeq = seq + 1;
                String stage = "connect";
                Outcome outcome;
                String state = "", message = "";
                long commitMs = -1;
                try {
                    if (c == null) {
                        c = DriverManager.getConnection(url, "u", "p");
                        c.setAutoCommit(false);
                    }
                    stage = "insert";
                    StringBuilder sql = new StringBuilder("INSERT INTO t VALUES ");
                    for (int r = 0; r < ROWS; r++) {
                        sql.append(r == 0 ? "" : ",").append('(').append(client).append(',').append(firstSeq + r)
                                .append(',').append(txn).append(',').append(start).append(')');
                    }
                    try (Statement s = c.createStatement()) {
                        s.executeUpdate(sql.toString());
                    }
                    stage = "commit";
                    long cs = System.nanoTime();
                    c.commit();
                    commitMs = (System.nanoTime() - cs) / 1_000_000;
                    outcome = Outcome.OK;
                } catch (SQLException e) {
                    state = String.valueOf(e.getSQLState());
                    message = String.valueOf(e.getMessage()).replace('\n', ' ');
                    // COMMIT 之前的任何失败：事务没有提交请求，不可能生效。
                    // COMMIT 时：闸门在执行前拒绝（57P03）、被 fence（25006）、提交冲突（40001）为确定失败；
                    // 其余一律按结果未知。
                    if (!"commit".equals(stage) || definiteFailure(state)) {
                        outcome = Outcome.FAIL;
                    } else {
                        outcome = Outcome.UNKNOWN;
                    }
                    if (c != null) {
                        try {
                            c.close();
                        } catch (SQLException ignored) {
                        }
                    }
                    c = null;
                }
                long end = System.currentTimeMillis();
                seq += ROWS;
                Txn t = new Txn(client, txn, firstSeq, ROWS, start, end, commitMs, outcome, stage, state, message);
                txns.add(t);
                if (outcome == Outcome.OK) {
                    lastOk = end;
                }
                log.printf("%d %d %d %d %d %d %s %s %s %s%n", client, txn, firstSeq, start, end, commitMs, outcome,
                        stage, state, message);
                if ((client == PROBE || client == PROXY_PROBE) && c != null) {
                    try {
                        c.close();
                    } catch (SQLException ignored) {
                    }
                    c = null;
                    url = client == PROBE ? multiHost((int) (txn % 3)) : proxyUrl();
                }
                long left = 100 - (System.currentTimeMillis() - start);
                if (left > 0) {
                    sleep(left);
                }
            }
            if (c != null) {
                try {
                    c.close();
                } catch (SQLException ignored) {
                }
            }
        }
    }

    // ---------------------------------------------------------------- reconcile

    static final class Reconcile {
        /** 连接层面的失败（08xxx，或 I/O 错误没有 SQLState）：换个连接重读能好。 */
        static boolean connectionLost(SQLException e) {
            String state = e.getSQLState();
            return state == null || state.startsWith("08");
        }

        /** 返回 0 表示零写错。 */
        static int run(Workload w) throws Exception {
            Map<Integer, Map<Long, Integer>> rows = new HashMap<>();
            Map<Integer, Map<Long, Long>> rowTxn = new HashMap<>();
            int duplicates = 0;
            long total = 0;
            List<Long> snapshots = new ArrayList<>();
            String snapshotNote = "";
            long counter = -1;
            // 对账连接可能撞上换角色的节点（例如刚加入的成员）：连接断了就等集群稳定、从头再读，最多 5 次
            for (int attempt = 1; ; attempt++) {
                rows.clear(); rowTxn.clear(); duplicates = 0; total = 0; snapshots.clear(); snapshotNote = ""; counter = -1;
                try {
                    try (Connection c = DriverManager.getConnection(Workload.reconcileUrl(), "u", "p");
                         Statement s = c.createStatement()) {
                        try (ResultSet r = s.executeQuery("SELECT client, seq, txn FROM t")) {
                            while (r.next()) {
                                total++;
                                int client = r.getInt(1);
                                long seq = r.getLong(2);
                                int count = rows.computeIfAbsent(client, k -> new HashMap<>()).merge(seq, 1, Integer::sum);
                                if (count > 1) {
                                    duplicates++;
                                }
                                rowTxn.computeIfAbsent(client, k -> new HashMap<>()).put(seq, r.getLong(3));
                            }
                        }
                        try (ResultSet r = s.executeQuery("SELECT v FROM c WHERE k = 1")) {
                            if (r.next()) {
                                counter = r.getLong(1);
                            }
                        }
                        try (ResultSet r = s.executeQuery("SELECT snapshot_id FROM ducklake_snapshots('lake') ORDER BY snapshot_id")) {
                            while (r.next()) {
                                snapshots.add(r.getLong(1));
                            }
                        } catch (SQLException e) {
                            if (connectionLost(e) && attempt < 5) {
                                throw e;
                            }
                            snapshotNote = "snapshot list unavailable: " + e.getMessage();
                        }
                    }
                    break;
                } catch (SQLException e) {
                    if (attempt >= 5 || !connectionLost(e)) {
                        throw e;
                    }
                    event("reconcile attempt " + attempt + " lost its connection (" + e.getMessage() + "); retrying once steady");
                    waitSteady(90_000);
                }
            }
            int lost = 0, phantom = 0, torn = 0, unknownPresent = 0;
            Map<Outcome, Integer> counts = new EnumMap<>(Outcome.class);
            List<String> problems = new ArrayList<>();
            for (Txn t : w.txns) {
                counts.merge(t.outcome(), 1, Integer::sum);
                Map<Long, Integer> mine = rows.getOrDefault(t.client(), Map.of());
                int present = 0;
                for (long q = t.firstSeq(); q < t.firstSeq() + t.rows(); q++) {
                    if (mine.containsKey(q)) {
                        present++;
                    }
                }
                switch (t.outcome()) {
                    case OK -> {
                        if (present != t.rows()) {
                            lost++;
                            problems.add("LOST acknowledged " + t);
                        }
                    }
                    case FAIL -> {
                        if (present != 0) {
                            phantom++;
                            problems.add("PHANTOM definite failure " + t);
                        }
                    }
                    case UNKNOWN -> {
                        if (present != 0 && present != t.rows()) {
                            torn++;
                            problems.add("TORN unknown-outcome " + t);
                        } else if (present == t.rows()) {
                            unknownPresent++;
                        }
                    }
                }
            }
            // 每一行都必须属于某个记录在案的事务
            Set<String> known = w.txns.stream().flatMap(t -> {
                List<String> keys = new ArrayList<>();
                for (long q = t.firstSeq(); q < t.firstSeq() + t.rows(); q++) {
                    keys.add(t.client() + ":" + q);
                }
                return keys.stream();
            }).collect(Collectors.toSet());
            int stray = 0;
            for (var e : rows.entrySet()) {
                for (long q : e.getValue().keySet()) {
                    if (!known.contains(e.getKey() + ":" + q)) {
                        stray++;
                        if (stray <= 5) {
                            problems.add("STRAY row client " + e.getKey() + " seq " + q);
                        }
                    }
                }
            }
            int snapshotGaps = 0;
            boolean snapshotsIncreasing = true;
            for (int i = 1; i < snapshots.size(); i++) {
                long d = snapshots.get(i) - snapshots.get(i - 1);
                if (d <= 0) {
                    snapshotsIncreasing = false;
                } else if (d > 1) {
                    snapshotGaps++;
                }
            }
            long cOk = w.counterOk.get(), cUnknown = w.counterUnknown.get();
            boolean counterOk = counter >= cOk && counter <= cOk + cUnknown;
            if (!counterOk) {
                problems.add("COUNTER v=" + counter + " outside [" + cOk + ", " + (cOk + cUnknown) + "]"
                        + (counter < cOk ? ": acknowledged updates were lost" : ": updates landed that were not sent"));
            }
            String counterText = String.format("counter v=%d ok=%d conflict=%d fail=%d unknown=%d %s", counter, cOk,
                    w.counterConflict.get(), w.counterFail.get(), cUnknown, counterOk ? "consistent" : "INCONSISTENT");
            int errors = lost + phantom + torn + duplicates + stray + (snapshotsIncreasing ? 0 : 1) + (counterOk ? 0 : 1);
            String text = String.format("reconcile: txns ok=%d fail=%d unknown=%d (present %d); rows=%d; "
                            + "lost=%d phantom=%d torn=%d duplicate=%d stray=%d; snapshots=%d increasing=%s gaps=%d %s; "
                            + "%s; ERRORS=%d",
                    counts.getOrDefault(Outcome.OK, 0), counts.getOrDefault(Outcome.FAIL, 0),
                    counts.getOrDefault(Outcome.UNKNOWN, 0), unknownPresent, total, lost, phantom, torn, duplicates,
                    stray, snapshots.size(), snapshotsIncreasing, snapshotGaps, snapshotNote, counterText, errors);
            say(text);
            Files.writeString(work.resolve("reconcile.txt"), text + "\n" + String.join("\n", problems) + "\n");
            return errors == 0 ? 0 : 1;
        }
    }

    // ---------------------------------------------------------------- summary

    static final class Summary {
        static void write(int rc) throws IOException {
            StringBuilder md = new StringBuilder("# M4 run " + prefix + "\n\n");
            md.append("| 场景 | 次数 | 应换主 | 换主次数 | 写入恢复 p50 / p99 / max (ms) | 多主机客户端最大间隔 max (ms) | "
                    + (PROXY ? "经 dbproxy 写入恢复 p50 / p99 / max (ms) | 经 dbproxy 客户端最大间隔 max (ms) | " : "")
                    + "备注 |\n");
            md.append("| --- | --- | --- | --- | --- | --- | " + (PROXY ? "--- | --- | " : "") + "--- |\n");
            Map<String, List<Iteration>> by = done.stream().collect(Collectors.groupingBy(Iteration::scenario,
                    LinkedHashMap::new, Collectors.toList()));
            for (var e : by.entrySet()) {
                List<Iteration> its = e.getValue();
                long[] rec = its.stream().mapToLong(Iteration::recoveryMs).filter(x -> x >= 0).sorted().toArray();
                long failovers = its.stream().filter(i -> i.termAfter() > i.termBefore()).count();
                long clientMax = its.stream().mapToLong(Iteration::clientMaxMs).max().orElse(-1);
                Map<String, Long> notes = its.stream().filter(i -> !i.note().isEmpty())
                        .collect(Collectors.groupingBy(Iteration::note, TreeMap::new, Collectors.counting()));
                md.append("| ").append(e.getKey()).append(" | ").append(its.size()).append(" | ")
                        .append(its.get(0).expectFailover() ? "是" : "否").append(" | ").append(failovers).append(" | ")
                        .append(rec.length == 0 ? "-" : pct(rec, 50) + " / " + pct(rec, 99) + " / " + rec[rec.length - 1])
                        .append(" | ").append(clientMax).append(" | ");
                if (PROXY) {
                    long[] prec = its.stream().mapToLong(Iteration::proxyRecoveryMs).filter(x -> x >= 0).sorted().toArray();
                    md.append(prec.length == 0 ? "-" : pct(prec, 50) + " / " + pct(prec, 99) + " / " + prec[prec.length - 1])
                            .append(" | ").append(its.stream().mapToLong(Iteration::proxyClientMaxMs).max().orElse(-1))
                            .append(" | ");
                }
                md.append(notes.isEmpty() ? "" : notes.toString()).append(" |\n");
            }
            long[] commits = workload == null ? new long[0] : workload.txns.stream()
                    .filter(t -> t.outcome() == Outcome.OK).mapToLong(Txn::commitMs).sorted().toArray();
            if (commits.length > 0) {
                md.append("\n提交延迟：p50 ").append(pct(commits, 50)).append(" ms，p99 ").append(pct(commits, 99))
                        .append(" ms，max ").append(commits[commits.length - 1]).append(" ms（").append(commits.length)
                        .append(" 个成功事务）\n");
            }
            List<Long> attaches = new ArrayList<>();
            Map<String, Integer> halts = new TreeMap<>();
            Pattern attach = Pattern.compile("is primary for term \\d+ \\(attach (\\d+) ms\\)");
            for (String id : IDS) {
                Path log = work.resolve(id + ".log");
                if (Files.exists(log)) {
                    for (String line : Files.readAllLines(log)) {
                        Matcher m = attach.matcher(line);
                        if (m.find()) {
                            attaches.add(Long.parseLong(m.group(1)));
                        }
                        if (line.contains("Halting the process")) {
                            halts.merge(line.replaceAll(".*Halting the process: ", "").replaceAll("\\d+", "N"), 1,
                                    Integer::sum);
                        }
                    }
                }
            }
            if (!attaches.isEmpty()) {
                long[] a = attaches.stream().mapToLong(Long::longValue).sorted().toArray();
                md.append("\n挂载耗时：p50 ").append(pct(a, 50)).append(" ms，p99 ").append(pct(a, 99))
                        .append(" ms，max ").append(a[a.length - 1]).append(" ms（").append(a.length).append(" 次）\n");
            }
            md.append("\n看门狗结束进程：").append(halts.isEmpty() ? "无" : halts.toString()).append("\n");
            Path reconcile = work.resolve("reconcile.txt");
            md.append("\n").append(Files.exists(reconcile) ? Files.readString(reconcile).lines().findFirst().orElse("") : "未对账")
                    .append("\n\n结果：").append(rc == 0 ? "**零写错**" : "**有写错，见 reconcile.txt**").append("\n");
            Files.writeString(work.resolve("summary.md"), md.toString());
            say("summary written to " + work.resolve("summary.md"));
        }

        static long pct(long[] sorted, int p) {
            return sorted[Math.min(sorted.length - 1, (int) Math.ceil(sorted.length * p / 100.0) - 1)];
        }
    }

    // ---------------------------------------------------------------- util

    /** Windows 上配置文件按 Properties 解析，反斜杠会被当作转义符；写进配置的路径统一用 / 。 */
    static String slashPath(Path p) {
        return p.toString().replace('\\', '/');
    }

    static String env(String name, String fallback) {
        String v = System.getenv(name);
        if (v == null || v.isEmpty()) {
            if (fallback == null) {
                throw new IllegalStateException(name + " must be set");
            }
            return fallback;
        }
        return v;
    }

    static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static synchronized void event(String text) {
        events.println(System.currentTimeMillis() + " " + LocalTime.now() + " " + text);
    }

    static void say(String text) {
        event(text);
        System.out.println("[" + LocalTime.now().withNano(0) + "] " + text);
    }
}
