package org.slackerdb.poc.m0;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * M0 moraine 探针：在 S3 兼容存储上测量 moraine 的挂载与提交耗时，验证 fencing，并用
 * Toxiproxy 观察 S3 中断时挂载和提交的行为（是否会无限等待、能否取消、恢复后结果如何）。
 *
 * <p>每个「节点」是一个独立的 DuckDB 内存实例（每次 {@code jdbc:duckdb:} 连接都是新实例），
 * 与集群中每个 SlackerDB 进程各自持有一个 DuckDB 的情况相同。
 *
 * <p>环境变量：MORAINE_EXT（扩展路径，必填）、S3_BUCKET（必填）、S3_ENDPOINT（直连地址，
 * 必须带 http:// 或 https://）、AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY、AWS_REGION、
 * TOXIPROXY_API（默认 http://127.0.0.1:8474）、PROXY_LISTEN（默认 127.0.0.1:19000）、
 * TIMING_ROUNDS（默认 10）、STALL_SECONDS（判定挂起的等待秒数，默认 20）。
 *
 * <p>参数：要运行的场景名，缺省运行全部：timing timing-latency fence outage-commit-refuse
 * outage-commit-blackhole outage-attach-blackhole stale-commit。
 */
public final class MoraineProbe {

    private static final String PROXY = "m0-s3";

    private final String ext = requireEnv("MORAINE_EXT");
    private final String bucket = requireEnv("S3_BUCKET");
    private final String direct = env("S3_ENDPOINT", "http://127.0.0.1:9000");
    private final String keyId = env("AWS_ACCESS_KEY_ID", "");
    private final String secret = env("AWS_SECRET_ACCESS_KEY", "");
    private final String region = env("AWS_REGION", "us-east-1");
    private final String toxiApi = env("TOXIPROXY_API", "http://127.0.0.1:8474");
    private final String proxyListen = env("PROXY_LISTEN", "127.0.0.1:19000");
    private final int timingRounds = Integer.parseInt(env("TIMING_ROUNDS", "10"));
    private final int stallSeconds = Integer.parseInt(env("STALL_SECONDS", "20"));
    private final String run = "m0-moraine/" + UUID.randomUUID().toString().substring(0, 8);
    private final HttpClient http = HttpClient.newHttpClient();
    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r);
        t.setDaemon(true);
        return t;
    });

    public static void main(String[] args) throws Exception {
        MoraineProbe p = new MoraineProbe();
        List<String> scenarios = args.length > 0 ? Arrays.asList(args) : List.of(
                "timing", "timing-latency", "fence", "outage-commit-refuse",
                "outage-commit-blackhole", "outage-attach-blackhole", "stale-commit");
        System.out.println("# moraine probe");
        System.out.println();
        System.out.println("- direct endpoint: " + p.direct + ", proxy: http://" + p.proxyListen + ", run prefix: s3://" + p.bucket + "/" + p.run);
        System.out.println();
        for (String s : scenarios) {
            p.resetProxy();
            switch (s) {
                case "timing" -> p.timing("timing", false);
                case "timing-latency" -> p.timing("timing-latency", true);
                case "fence" -> p.fence();
                case "outage-commit-refuse" -> p.outageCommit("outage-commit-refuse", false);
                case "outage-commit-blackhole" -> p.outageCommit("outage-commit-blackhole", true);
                case "outage-attach-blackhole" -> p.outageAttach();
                case "stale-commit" -> p.staleCommit();
                default -> System.out.println("unknown scenario " + s);
            }
        }
        p.resetProxy();
        System.exit(0);
    }

    /** 挂载、首次提交、单行提交和批量写入的耗时；withLatency 时经代理加每方向 15 毫秒延迟。 */
    private void timing(String name, boolean withLatency) throws Exception {
        section(name, withLatency
                ? "经 Toxiproxy 每方向加 15 ms 延迟（往返约 30 ms，近似同区域 AWS S3）"
                : "直连存储");
        String endpoint = withLatency ? proxied() : direct;
        if (withLatency) {
            toxic("latency_down", "latency", "downstream", "{\"latency\":15}");
            toxic("latency_up", "latency", "upstream", "{\"latency\":15}");
        }
        String lake = lake(name);
        long[] attach = new long[timingRounds];
        long[] firstCommit = new long[timingRounds];
        List<Long> commits = new ArrayList<>();
        long genesis;
        try (Connection c = open(endpoint)) {
            long t0 = System.nanoTime();
            attach(c, lake);
            exec(c, "CREATE TABLE lake.t(id BIGINT, node VARCHAR)");
            genesis = ms(t0);
        }
        long bulk = -1;
        for (int i = 0; i < timingRounds; i++) {
            try (Connection c = open(endpoint)) {
                long t0 = System.nanoTime();
                attach(c, lake);
                attach[i] = ms(t0);
                t0 = System.nanoTime();
                exec(c, "INSERT INTO lake.t VALUES (" + (i * 1000) + ", 'n" + i + "')");
                firstCommit[i] = ms(t0);
                for (int j = 1; j <= 20; j++) {
                    t0 = System.nanoTime();
                    exec(c, "INSERT INTO lake.t VALUES (" + (i * 1000 + j) + ", 'n" + i + "')");
                    commits.add(ms(t0));
                }
                if (i == timingRounds - 1) {
                    t0 = System.nanoTime();
                    exec(c, "INSERT INTO lake.t SELECT 1000000 + range, 'bulk' FROM range(200000)");
                    bulk = ms(t0);
                }
            }
        }
        long[] cm = commits.stream().mapToLong(Long::longValue).toArray();
        System.out.println("| 指标 | 结果 |");
        System.out.println("| --- | --- |");
        System.out.println("| 新建 catalog（挂载 + 建表） | " + genesis + " ms |");
        System.out.println("| 挂载已有 catalog（" + timingRounds + " 次，每次新实例，含 fencing 上一写者） | " + stats(attach) + " |");
        System.out.println("| 挂载后第一次提交 | " + stats(firstCommit) + " |");
        System.out.println("| 单行提交（" + cm.length + " 次） | " + stats(cm) + " |");
        System.out.println("| 20 万行批量写入（Parquet 写到 S3） | " + bulk + " ms |");
        System.out.println();
    }

    /** 两个实例先后读写挂载同一 catalog，旧实例的提交必须失败且数据保持一致。 */
    private void fence() throws Exception {
        section("fence", "A 挂载并写入；B 挂载；A 再提交必须失败");
        String lake = lake("fence");
        try (Connection a = open(direct)) {
            attach(a, lake);
            exec(a, "CREATE TABLE lake.t(id BIGINT)");
            exec(a, "INSERT INTO lake.t VALUES (1)");
            try (Connection b = open(direct)) {
                attach(b, lake);
                exec(b, "INSERT INTO lake.t VALUES (2)");
                String stale = tryExec(a, "INSERT INTO lake.t VALUES (99)");
                String after = tryExec(a, "INSERT INTO lake.t VALUES (100)");
                exec(b, "INSERT INTO lake.t VALUES (3)");
                String rows = query(b, "SELECT string_agg(id::VARCHAR, ',' ORDER BY id) FROM lake.t");
                System.out.println("| 步骤 | 结果 |");
                System.out.println("| --- | --- |");
                System.out.println("| A 被封后提交 | " + stale + " |");
                System.out.println("| A 再次提交 | " + after + " |");
                System.out.println("| B 看到的数据 | " + rows + "（期望 1,2,3） |");
            }
        }
        System.out.println();
    }

    /** 已挂载的写者在 S3 中断时提交：是否返回、能否取消、恢复后结果如何。 */
    private void outageCommit(String name, boolean blackhole) throws Exception {
        section(name, blackhole
                ? "提交前把到存储的连接变成黑洞（不回应、不断开）"
                : "提交前关闭代理（连接被拒绝）");
        String lake = lake(name);
        System.out.println("| 观察点 | 结果 |");
        System.out.println("| --- | --- |");
        try (Connection c = open(proxied())) {
            attach(c, lake);
            exec(c, "CREATE TABLE lake.t(id BIGINT)");
            exec(c, "INSERT INTO lake.t VALUES (1)");
            fault(blackhole);
            Statement st = c.createStatement();
            long t0 = System.nanoTime();
            Future<String> f = pool.submit(() -> tryExec(st, "INSERT INTO lake.t VALUES (2)"));
            String r = await(f, stallSeconds);
            System.out.println("| 中断期间提交，等待 " + stallSeconds + " 秒 | " + r + " |");
            if (r.startsWith("仍未返回")) {
                long tc = System.nanoTime();
                st.cancel();
                String rc = await(f, 5);
                System.out.println("| 调用 Statement.cancel() 后 5 秒 | " + rc + (rc.startsWith("仍未返回") ? "" : "（取消后 " + ms(tc) + " ms 返回）") + " |");
            }
            heal();
            String rh = await(f, 60);
            System.out.println("| 恢复存储后 60 秒内 | " + rh + "（自发起起 " + ms(t0) + " ms） |");
            String next = f.isDone() ? tryExec(c, "INSERT INTO lake.t VALUES (3)") : "（上一语句未结束，跳过）";
            System.out.println("| 同一实例继续提交 | " + next + " |");
        }
        try (Connection v = open(direct)) {
            attach(v, lake);
            System.out.println("| 新实例读到的数据 | " + query(v, "SELECT string_agg(id::VARCHAR, ',' ORDER BY id) FROM lake.t") + " |");
        }
        System.out.println();
    }

    /** S3 不回应时挂载：是否返回；恢复后是否完成。 */
    private void outageAttach() throws Exception {
        section("outage-attach-blackhole", "挂载前把到存储的连接变成黑洞");
        String lake = lake("outage-attach");
        try (Connection c = open(direct)) {
            attach(c, lake);
            exec(c, "CREATE TABLE lake.t(id BIGINT)");
            exec(c, "INSERT INTO lake.t VALUES (1)");
        }
        System.out.println("| 观察点 | 结果 |");
        System.out.println("| --- | --- |");
        Connection c = open(proxied());
        fault(true);
        long t0 = System.nanoTime();
        Future<String> f = pool.submit(() -> {
            attach(c, lake);
            return "挂载成功";
        });
        String r = await(f, stallSeconds);
        System.out.println("| 中断期间挂载，等待 " + stallSeconds + " 秒 | " + r + " |");
        if (r.startsWith("仍未返回")) {
            try {
                c.createStatement().cancel();
            } catch (SQLException e) {
                System.out.println("| cancel | " + first(e) + " |");
            }
            String rc = await(f, 5);
            System.out.println("| 调用 cancel() 后 5 秒 | " + rc + " |");
        }
        heal();
        String rh = await(f, 60);
        System.out.println("| 恢复存储后 60 秒内 | " + rh + "（自发起起 " + ms(t0) + " ms） |");
        if (f.isDone()) {
            System.out.println("| 挂载后读取 | " + tryQuery(c, "SELECT count(*) FROM lake.t") + " |");
            c.close();
        }
        System.out.println();
    }

    /**
     * 旧主在提交途中与存储断开（黑洞），期间新主挂载并写入；随后旧主的网络恢复。
     * 旧主那次提交必须失败或整体生效，绝不能覆盖新主的写入。
     */
    private void staleCommit() throws Exception {
        section("stale-commit", "旧主提交途中断网 → 新主接管并写入 → 旧主网络恢复");
        String lake = lake("stale-commit");
        System.out.println("| 观察点 | 结果 |");
        System.out.println("| --- | --- |");
        try (Connection old = open(proxied())) {
            attach(old, lake);
            exec(old, "CREATE TABLE lake.t(id BIGINT, writer VARCHAR)");
            exec(old, "INSERT INTO lake.t VALUES (1, 'old')");
            fault(true);
            Statement st = old.createStatement();
            Future<String> f = pool.submit(() -> tryExec(st, "INSERT INTO lake.t VALUES (2, 'old-stale')"));
            String r = await(f, 3);
            System.out.println("| 旧主断网时的提交（3 秒） | " + r + " |");
            try (Connection fresh = open(direct)) {
                long t0 = System.nanoTime();
                attach(fresh, lake);
                System.out.println("| 新主挂载耗时 | " + ms(t0) + " ms |");
                exec(fresh, "INSERT INTO lake.t VALUES (10, 'new')");
                heal();
                String rh = await(f, 60);
                System.out.println("| 旧主网络恢复后，那次提交的结果 | " + rh + " |");
                System.out.println("| 旧主再次提交 | " + tryExec(old, "INSERT INTO lake.t VALUES (3, 'old-after')") + " |");
                exec(fresh, "INSERT INTO lake.t VALUES (11, 'new')");
                System.out.println("| 新主看到的数据 | " + query(fresh, "SELECT string_agg(id::VARCHAR || ':' || writer, ',' ORDER BY id) FROM lake.t") + " |");
            }
        }
        try (Connection v = open(direct)) {
            attach(v, lake);
            System.out.println("| 第三个实例看到的数据 | " + query(v, "SELECT string_agg(id::VARCHAR || ':' || writer, ',' ORDER BY id) FROM lake.t") + " |");
        }
        System.out.println();
    }

    private Connection open(String endpoint) throws SQLException {
        Properties p = new Properties();
        p.setProperty("allow_unsigned_extensions", "true");
        Connection c = DriverManager.getConnection("jdbc:duckdb:", p);
        exec(c, "LOAD httpfs");
        exec(c, "LOAD '" + ext.replace("'", "''") + "'");
        exec(c, "CREATE SECRET s3 (TYPE s3, KEY_ID '" + keyId + "', SECRET '" + secret + "', REGION '" + region
                + "', ENDPOINT '" + endpoint + "', URL_STYLE 'path', USE_SSL " + endpoint.startsWith("https") + ")");
        return c;
    }

    private void attach(Connection c, String lake) throws SQLException {
        exec(c, "ATTACH 'ducklake:moraine:" + lake + "' AS lake (DATA_PATH '" + lake + "-data/')");
    }

    private String lake(String name) {
        return "s3://" + bucket + "/" + run + "/" + name;
    }

    private String proxied() {
        return "http://" + proxyListen;
    }

    private void resetProxy() throws Exception {
        toxiproxy("DELETE", "/proxies/" + PROXY, null);
        toxiproxy("POST", "/proxies", "{\"name\":\"" + PROXY + "\",\"listen\":\"" + proxyListen
                + "\",\"upstream\":\"" + URI.create(direct).getAuthority() + "\",\"enabled\":true}");
    }

    private void fault(boolean blackhole) throws Exception {
        if (blackhole) {
            toxic("blackhole_up", "timeout", "upstream", "{\"timeout\":0}");
            toxic("blackhole_down", "timeout", "downstream", "{\"timeout\":0}");
        } else {
            toxiproxy("POST", "/proxies/" + PROXY, "{\"enabled\":false}");
        }
    }

    private void heal() throws Exception {
        toxiproxy("DELETE", "/proxies/" + PROXY + "/toxics/blackhole_up", null);
        toxiproxy("DELETE", "/proxies/" + PROXY + "/toxics/blackhole_down", null);
        toxiproxy("POST", "/proxies/" + PROXY, "{\"enabled\":true}");
    }

    private void toxic(String name, String type, String stream, String attributes) throws Exception {
        toxiproxy("POST", "/proxies/" + PROXY + "/toxics", "{\"name\":\"" + name + "\",\"type\":\"" + type
                + "\",\"stream\":\"" + stream + "\",\"toxicity\":1.0,\"attributes\":" + attributes + "}");
    }

    private void toxiproxy(String method, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(toxiApi + path));
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        http.send(b.build(), HttpResponse.BodyHandlers.discarding());
    }

    private String await(Future<String> f, int seconds) {
        try {
            return f.get(seconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            return "仍未返回";
        } catch (Exception e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return "异常：" + first(cause);
        }
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static String tryExec(Connection c, String sql) {
        try (Statement s = c.createStatement()) {
            return tryExec(s, sql);
        } catch (SQLException e) {
            return "失败：" + first(e);
        }
    }

    private static String tryExec(Statement s, String sql) {
        long t0 = System.nanoTime();
        try {
            s.execute(sql);
            return "成功（" + ms(t0) + " ms）";
        } catch (SQLException e) {
            return "失败（" + ms(t0) + " ms）：" + first(e);
        }
    }

    private static String query(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "(无结果)";
        }
    }

    private static String tryQuery(Connection c, String sql) {
        try {
            return query(c, sql);
        } catch (SQLException e) {
            return "失败：" + first(e);
        }
    }

    private static String first(Throwable e) {
        String m = String.valueOf(e.getMessage()).replace('|', '/');
        int nl = m.indexOf('\n');
        m = nl > 0 ? m.substring(0, nl) : m;
        return m.length() > 220 ? m.substring(0, 220) + "…" : m;
    }

    private static long ms(long t0) {
        return (System.nanoTime() - t0) / 1_000_000;
    }

    private static String stats(long[] values) {
        long[] v = values.clone();
        Arrays.sort(v);
        return String.format("p50=%d ms, p99=%d ms, max=%d ms", v[v.length / 2],
                v[Math.min(v.length - 1, (int) Math.ceil(v.length * 0.99) - 1)], v[v.length - 1]);
    }

    private static void section(String name, String description) {
        System.out.println("## " + name);
        System.out.println();
        System.out.println(description);
        System.out.println();
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static String requireEnv(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("missing environment variable " + name);
        }
        return v;
    }
}
