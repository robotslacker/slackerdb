import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * E24 多机负载分担测试的数据准备与压测客户端，由 e24.sh 调用（见 tools/cluster-poc/e24/README.md）。
 *
 * <pre>
 * load  &lt;host:port&gt; &lt;rows&gt; &lt;batch&gt;
 *       建 dim（1000 行）与 facts（rows 行，按 id 递增分批写入，每批一个或几个 Parquet 文件）。
 * run   &lt;seconds&gt; &lt;threadsPerNode&gt; &lt;mix&gt; &lt;out.json&gt; &lt;startAtEpochMs&gt; &lt;host:port&gt;...
 *       每个节点开 threadsPerNode 个连接，闭环执行查询，startAtEpochMs 时刻（0 表示立即）开始计时，
 *       结果写成 JSON。mix 形如 full:1,range:3,join:2,point:4（权重）。
 *       环境变量 WRITE_RATE（每秒插入次数，默认 0）与 WRITE_NODE（host:port）可同时加一个写入流。
 *
 * 诊断（e24.sh diag 调用）：
 * probe &lt;host:port&gt; &lt;iters&gt; &lt;out.json&gt;
 *       单线程依次测各类短查询的延迟（含 SELECT 1、事务内点查），并记下每类的起止时刻，供抓包按时间段归属 REST 请求。
 * full  &lt;host:port&gt; &lt;concurrency&gt; &lt;rounds&gt; &lt;out.json&gt;
 *       concurrency 个连接同时跑全表聚合，每个跑 rounds 次。
 * sql   &lt;host:port&gt; &lt;out.txt&gt; &lt;statement&gt;...
 *       执行语句，结果按行写成文本（EXPLAIN ANALYZE 只写计划文本）。语句可以是 full / point，表示对应的测试查询。
 * files &lt;host:port&gt; &lt;out.txt&gt;
 *       facts 的数据文件列表。
 * local &lt;files.txt&gt; &lt;threads&gt; &lt;memory_limit&gt; &lt;runs&gt; &lt;out.json&gt; [dir]
 *       不经 dbserver、DuckLake，直接用 DuckDB 对同一批 Parquet 跑全表聚合；给了 dir 就读本地副本，否则从 S3 读
 *       （凭据取 AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY，端点取 S3_ENDPOINT）。
 * </pre>
 */
public class E24Load {
    static final int GROUPS = 1000;

    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "load" -> load(a[1], Long.parseLong(a[2]), Long.parseLong(a[3]));
            case "run" -> run(Integer.parseInt(a[1]), Integer.parseInt(a[2]), a[3], Path.of(a[4]), Long.parseLong(a[5]),
                    Arrays.asList(a).subList(6, a.length));
            case "probe" -> probe(a[1], Integer.parseInt(a[2]), Path.of(a[3]));
            case "full" -> full(a[1], Integer.parseInt(a[2]), Integer.parseInt(a[3]), Path.of(a[4]));
            case "sql" -> sql(a[1], Path.of(a[2]), Arrays.asList(a).subList(3, a.length));
            case "files" -> files(a[1], Path.of(a[2]));
            case "local" -> local(Path.of(a[1]), Integer.parseInt(a[2]), a[3], Integer.parseInt(a[4]), Path.of(a[5]),
                    a.length > 6 ? a[6] : null);
            default -> throw new IllegalArgumentException(a[0]);
        }
    }

    static Connection connect(String node) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://" + node + "/lake?connectTimeout=5&loginTimeout=30&socketTimeout=600",
                "e24", "e24");
    }

    static void load(String node, long rows, long batch) throws SQLException {
        try (Connection c = connect(node); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE IF NOT EXISTS dim AS SELECT range AS g, 'region-' || (range % 20) AS region, "
                    + "'segment-' || (range % 7) AS segment FROM range(" + GROUPS + ")");
            s.execute("CREATE TABLE IF NOT EXISTS facts (id BIGINT, g INTEGER, d DATE, cat VARCHAR, x BIGINT, y DOUBLE)");
            long have;
            try (ResultSet r = s.executeQuery("SELECT coalesce(max(id) + 1, 0) FROM facts")) {
                r.next();
                have = r.getLong(1);
            }
            for (long from = have; from < rows; from += batch) {
                long to = Math.min(rows, from + batch);
                long t = System.nanoTime();
                // id 递增，d 随 id 递增：每批文件的 id、d 范围互不重叠，范围查询与点查能按文件裁剪
                s.execute("INSERT INTO facts SELECT range AS id, (hash(range) % " + GROUPS + ")::INTEGER AS g, "
                        + "DATE '2020-01-01' + (range * 2000 // " + rows + ")::INTEGER AS d, "
                        + "'c' || (hash(range * 7) % 50) AS cat, (hash(range * 3) % 100000)::BIGINT AS x, "
                        + "(hash(range * 5) % 1000000) / 1000.0 AS y FROM range(" + from + ", " + to + ")");
                System.out.printf("loaded %d / %d rows (%d ms)%n", to, rows, (System.nanoTime() - t) / 1_000_000);
            }
            try (ResultSet r = s.executeQuery("SELECT count(*), count(DISTINCT g), min(d), max(d) FROM facts")) {
                r.next();
                System.out.printf("facts: %d rows, %d groups, %s .. %s%n", r.getLong(1), r.getLong(2), r.getString(3), r.getString(4));
            }
            try (ResultSet r = s.executeQuery("SELECT table_name, file_count, file_size_bytes FROM ducklake_table_info('lake') ORDER BY 1")) {
                while (r.next()) {
                    System.out.printf("%s: %d files, %.2f GB of Parquet (this must stay well below memory_limit)%n",
                            r.getString(1), r.getLong(2), r.getLong(3) / 1073741824.0);
                }
            }
        }
    }

    record Kind(String name, int weight) {}

    static String sql(String kind, long maxId, ThreadLocalRandom rnd) {
        return switch (kind) {
            // 全表聚合：CPU 密集，读全部文件
            case "full" -> "SELECT g % 100 AS k, count(*), sum(x), avg(y) FROM facts GROUP BY k ORDER BY k";
            // 一周的范围查询：按文件裁剪，读少量文件
            case "range" -> {
                int day = rnd.nextInt(0, 1993);
                yield "SELECT cat, count(*), sum(x) FROM facts WHERE d BETWEEN DATE '2020-01-01' + " + day
                        + " AND DATE '2020-01-01' + " + (day + 6) + " GROUP BY cat ORDER BY cat";
            }
            // 与小维表连接，一个月的数据
            case "join" -> {
                int day = rnd.nextInt(0, 1970);
                yield "SELECT dim.region, dim.segment, count(*), avg(f.y) FROM facts f JOIN dim USING (g) WHERE f.d BETWEEN "
                        + "DATE '2020-01-01' + " + day + " AND DATE '2020-01-01' + " + (day + 30) + " GROUP BY ALL ORDER BY ALL";
            }
            // 点查：主要是取快照、取文件列表的开销
            case "point" -> "SELECT * FROM facts WHERE id = " + rnd.nextLong(0, maxId);
            default -> throw new IllegalArgumentException("unknown query kind " + kind);
        };
    }

    static void run(int seconds, int perNode, String mixSpec, Path out, long startAt, List<String> nodes) throws Exception {
        List<Kind> mix = new ArrayList<>();
        for (String part : mixSpec.split(",")) {
            String[] kv = part.split(":");
            mix.add(new Kind(kv[0], Integer.parseInt(kv[1])));
        }
        int total = mix.stream().mapToInt(Kind::weight).sum();
        long maxId;
        try (Connection c = connect(nodes.get(0)); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT max(id) FROM facts")) {
            r.next();
            maxId = Math.max(1, r.getLong(1));
        }
        if (startAt > 0) {
            long wait = startAt - System.currentTimeMillis();
            if (wait > 0) {
                Thread.sleep(wait);
            }
        }
        long begin = System.currentTimeMillis();
        long end = begin + seconds * 1000L;
        Map<String, List<Long>> lat = new ConcurrentHashMap<>();
        Map<String, AtomicLong> perNodeDone = new ConcurrentHashMap<>(), errors = new ConcurrentHashMap<>();
        Map<String, String> lastError = new ConcurrentHashMap<>();
        for (Kind k : mix) {
            lat.put(k.name(), Collections.synchronizedList(new ArrayList<>()));
        }
        List<Thread> threads = new ArrayList<>();
        for (String node : nodes) {
            perNodeDone.put(node, new AtomicLong());
            errors.put(node, new AtomicLong());
            for (int i = 0; i < perNode; i++) {
                threads.add(Thread.ofPlatform().start(() -> {
                    ThreadLocalRandom rnd = ThreadLocalRandom.current();
                    Connection c = null;
                    while (System.currentTimeMillis() < end) {
                        try {
                            if (c == null) {
                                c = connect(node);
                            }
                            int pick = rnd.nextInt(total);
                            Kind kind = mix.get(0);
                            for (Kind k : mix) {
                                if (pick < k.weight()) {
                                    kind = k;
                                    break;
                                }
                                pick -= k.weight();
                            }
                            long t = System.nanoTime();
                            try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql(kind.name(), maxId, rnd))) {
                                while (r.next()) {
                                    // 读完结果
                                }
                            }
                            if (System.currentTimeMillis() <= end) {
                                lat.get(kind.name()).add((System.nanoTime() - t) / 1000);
                                perNodeDone.get(node).incrementAndGet();
                            }
                        } catch (SQLException e) {
                            errors.get(node).incrementAndGet();
                            lastError.put(node, e.getSQLState() + " " + String.valueOf(e.getMessage()).split("\n")[0]);
                            if (c != null) {
                                try { c.close(); } catch (SQLException ignored) { }
                                c = null;
                            }
                            try { Thread.sleep(200); } catch (InterruptedException ie) { return; }
                        }
                    }
                    if (c != null) {
                        try { c.close(); } catch (SQLException ignored) { }
                    }
                }));
            }
        }
        Thread writer = null;
        double writeRate = Double.parseDouble(System.getenv().getOrDefault("WRITE_RATE", "0"));
        AtomicLong writes = new AtomicLong(), writeErrors = new AtomicLong();
        if (writeRate > 0) {
            String wnode = System.getenv().getOrDefault("WRITE_NODE", nodes.get(0));
            writer = Thread.ofPlatform().start(() -> {
                long next = System.nanoTime();
                try (Connection c = connect(wnode); Statement s = c.createStatement()) {
                    s.execute("CREATE TABLE IF NOT EXISTS writes (t TIMESTAMP, v BIGINT)");
                    while (System.currentTimeMillis() < end) {
                        try {
                            s.execute("INSERT INTO writes VALUES (now(), " + writes.get() + ")");
                            writes.incrementAndGet();
                        } catch (SQLException e) {
                            writeErrors.incrementAndGet();
                        }
                        next += (long) (1e9 / writeRate);
                        long sleep = (next - System.nanoTime()) / 1_000_000;
                        if (sleep > 0) {
                            Thread.sleep(sleep);
                        }
                    }
                } catch (Exception e) {
                    writeErrors.incrementAndGet();
                }
            });
        }
        for (Thread t : threads) {
            t.join();
        }
        if (writer != null) {
            writer.join();
        }
        double secs = (System.currentTimeMillis() - begin) / 1000.0;
        StringBuilder j = new StringBuilder("{\n");
        j.append("  \"seconds\": ").append(String.format(Locale.ROOT, "%.1f", secs)).append(",\n");
        j.append("  \"threads_per_node\": ").append(perNode).append(",\n");
        j.append("  \"mix\": \"").append(mixSpec).append("\",\n");
        long all = 0;
        j.append("  \"kinds\": {");
        boolean first = true;
        for (Kind k : mix) {
            List<Long> l = new ArrayList<>(lat.get(k.name()));
            Collections.sort(l);
            all += l.size();
            j.append(first ? "\n" : ",\n").append("    \"").append(k.name()).append("\": {\"count\": ").append(l.size())
                    .append(", \"qps\": ").append(String.format(Locale.ROOT, "%.2f", l.size() / secs))
                    .append(", \"p50_ms\": ").append(pct(l, 50)).append(", \"p95_ms\": ").append(pct(l, 95))
                    .append(", \"p99_ms\": ").append(pct(l, 99)).append(", \"max_ms\": ").append(pct(l, 100)).append("}");
            first = false;
        }
        j.append("\n  },\n  \"nodes\": {");
        first = true;
        for (String node : nodes) {
            j.append(first ? "\n" : ",\n").append("    \"").append(node).append("\": {\"count\": ").append(perNodeDone.get(node).get())
                    .append(", \"errors\": ").append(errors.get(node).get()).append(", \"last_error\": \"")
                    .append(lastError.getOrDefault(node, "").replace("\\", "\\\\").replace("\"", "'")).append("\"}");
            first = false;
        }
        j.append("\n  },\n  \"queries\": ").append(all).append(",\n");
        j.append("  \"qps\": ").append(String.format(Locale.ROOT, "%.2f", all / secs)).append(",\n");
        j.append("  \"writes\": ").append(writes.get()).append(",\n  \"write_errors\": ").append(writeErrors.get()).append("\n}\n");
        Files.writeString(out, j.toString());
        System.out.print(j);
        System.exit(0);
    }

    // ------------------------------------------------------------ 诊断

    static final String FULL = "SELECT g % 100 AS k, count(*), sum(x), avg(y) FROM facts GROUP BY k ORDER BY k";

    static long maxId(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT max(id) FROM facts")) {
            r.next();
            return Math.max(1, r.getLong(1));
        }
    }

    static long timed(Statement s, String q) throws SQLException {
        long t = System.nanoTime();
        try (ResultSet r = s.executeQuery(q)) {
            while (r.next()) {
                // 读完结果
            }
        }
        return (System.nanoTime() - t) / 1000;
    }

    static String stats(List<Long> us) {
        List<Long> l = new ArrayList<>(us);
        Collections.sort(l);
        double mean = l.stream().mapToLong(Long::longValue).average().orElse(0) / 1000.0;
        return "\"count\": " + l.size() + ", \"mean_ms\": " + String.format(Locale.ROOT, "%.2f", mean)
                + ", \"p50_ms\": " + pct(l, 50) + ", \"p95_ms\": " + pct(l, 95) + ", \"max_ms\": " + pct(l, 100);
    }

    /** 单线程测各类短查询；每类先跑 5 次不计，再计 iters 次（range、join 计 iters/4 次）。 */
    static void probe(String node, int iters, Path out) throws Exception {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        StringBuilder j = new StringBuilder("{\n  \"node\": \"" + node + "\",\n  \"cases\": {");
        try (Connection c = connect(node); Statement s = c.createStatement()) {
            long maxId = maxId(c);
            String[] cases = {"select1", "dim", "point", "point_txn", "range", "join"};
            boolean first = true;
            for (String cs : cases) {
                int n = cs.equals("range") || cs.equals("join") ? Math.max(5, iters / 4) : iters;
                List<Long> us = new ArrayList<>();
                if (cs.equals("point_txn")) {
                    c.setAutoCommit(false);
                }
                long from = 0;
                for (int i = -5; i < n; i++) {
                    if (i == 0) {
                        from = System.currentTimeMillis();
                    }
                    String q = switch (cs) {
                        case "select1" -> "SELECT 1";
                        case "dim" -> "SELECT * FROM dim WHERE g = " + rnd.nextInt(GROUPS);
                        case "point", "point_txn" -> sql("point", maxId, rnd);
                        default -> sql(cs, maxId, rnd);
                    };
                    long t = timed(s, q);
                    if (i >= 0) {
                        us.add(t);
                    }
                }
                long to = System.currentTimeMillis();
                if (cs.equals("point_txn")) {
                    c.commit();
                    c.setAutoCommit(true);
                }
                j.append(first ? "\n" : ",\n").append("    \"").append(cs).append("\": {").append(stats(us))
                        .append(", \"from_ms\": ").append(from).append(", \"to_ms\": ").append(to).append("}");
                first = false;
                System.out.printf("%s %s: %s%n", node, cs, stats(us));
                Thread.sleep(1000); // 两类之间留空，抓包按时间段归属时不串
            }
        }
        j.append("\n  }\n}\n");
        Files.writeString(out, j.toString());
    }

    static void full(String node, int conc, int rounds, Path out) throws Exception {
        List<Long> us = Collections.synchronizedList(new ArrayList<>());
        AtomicLong errors = new AtomicLong();
        long begin = System.nanoTime();
        List<Thread> ts = new ArrayList<>();
        for (int i = 0; i < conc; i++) {
            ts.add(Thread.ofPlatform().start(() -> {
                try (Connection c = connect(node); Statement s = c.createStatement()) {
                    for (int r = 0; r < rounds; r++) {
                        us.add(timed(s, FULL));
                    }
                } catch (SQLException e) {
                    errors.incrementAndGet();
                    System.out.println("error: " + e.getMessage().split("\n")[0]);
                }
            }));
        }
        for (Thread t : ts) {
            t.join();
        }
        double wall = (System.nanoTime() - begin) / 1e9;
        String j = String.format(Locale.ROOT, "{\"node\": \"%s\", \"concurrency\": %d, \"rounds\": %d, \"wall_s\": %.1f, "
                + "\"queries_per_s\": %.3f, \"errors\": %d, %s}%n", node, conc, rounds, wall, us.size() / wall, errors.get(), stats(us));
        Files.writeString(out, j);
        System.out.print(j);
    }

    static void sql(String node, Path out, List<String> statements) throws Exception {
        StringBuilder b = new StringBuilder();
        try (Connection c = connect(node); Statement s = c.createStatement()) {
            long maxId = maxId(c);
            for (String q : statements) {
                q = switch (q) {
                    case "full" -> FULL;
                    case "point" -> sql("point", maxId, ThreadLocalRandom.current());
                    case "explain-full" -> "EXPLAIN ANALYZE " + FULL;
                    case "explain-point" -> "EXPLAIN ANALYZE " + sql("point", maxId, ThreadLocalRandom.current());
                    default -> q;
                };
                b.append("-- ").append(q).append('\n');
                long t = System.nanoTime();
                try (ResultSet r = s.executeQuery(q)) {
                    ResultSetMetaData m = r.getMetaData();
                    boolean explain = q.startsWith("EXPLAIN");
                    while (r.next()) {
                        if (explain) {
                            b.append(r.getString(m.getColumnCount())).append('\n');
                            continue;
                        }
                        for (int i = 1; i <= m.getColumnCount(); i++) {
                            b.append(i > 1 ? "\t" : "").append(r.getString(i));
                        }
                        b.append('\n');
                    }
                } catch (SQLException e) {
                    b.append("error: ").append(e.getMessage().split("\n")[0]).append('\n');
                }
                b.append("-- ").append((System.nanoTime() - t) / 1_000_000).append(" ms\n\n");
            }
        }
        Files.writeString(out, b.toString());
    }

    static void files(String node, Path out) throws Exception {
        StringBuilder b = new StringBuilder();
        try (Connection c = connect(node); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT data_file FROM ducklake_list_files('lake', 'facts') ORDER BY 1")) {
            while (r.next()) {
                b.append(r.getString(1)).append('\n');
            }
        }
        Files.writeString(out, b.toString());
    }

    static void local(Path list, int threads, String memoryLimit, int runs, Path out, String dir) throws Exception {
        List<String> files = new ArrayList<>();
        for (String f : Files.readAllLines(list)) {
            if (!f.isBlank()) {
                files.add(dir == null ? f.trim() : dir + "/" + f.trim().substring(f.trim().lastIndexOf('/') + 1));
            }
        }
        String arr = "[" + String.join(", ", files.stream().map(f -> "'" + f.replace("'", "''") + "'").toList()) + "]";
        List<Long> us = new ArrayList<>();
        try (Connection c = DriverManager.getConnection("jdbc:duckdb:"); Statement s = c.createStatement()) {
            s.execute("SET threads = " + threads);
            s.execute("SET memory_limit = '" + memoryLimit + "'");
            if (dir == null) {
                String ep = System.getenv("S3_ENDPOINT").replaceFirst("^https?://", "");
                s.execute("LOAD httpfs");
                s.execute("CREATE SECRET (TYPE s3, KEY_ID '" + System.getenv("AWS_ACCESS_KEY_ID") + "', SECRET '"
                        + System.getenv("AWS_SECRET_ACCESS_KEY") + "', REGION 'us-east-1', ENDPOINT '" + ep
                        + "', URL_STYLE 'path', USE_SSL " + System.getenv("S3_ENDPOINT").startsWith("https") + ")");
            }
            String q = FULL.replace("FROM facts", "FROM read_parquet(" + arr + ")");
            for (int i = 0; i < runs; i++) {
                long t = timed(s, q);
                us.add(t);
                System.out.printf("local %s threads=%d run %d: %.1f ms%n", dir == null ? "s3" : "disk", threads, i + 1, t / 1000.0);
            }
        }
        String j = String.format(Locale.ROOT, "{\"source\": \"%s\", \"threads\": %d, \"files\": %d, \"runs_ms\": %s}%n",
                dir == null ? "s3" : "disk", threads, files.size(),
                us.stream().map(u -> String.format(Locale.ROOT, "%.1f", u / 1000.0)).toList());
        Files.writeString(out, j);
    }

    static String pct(List<Long> sorted, int p) {
        if (sorted.isEmpty()) {
            return "null";
        }
        int i = (int) Math.min(sorted.size() - 1, Math.max(0, Math.ceil(sorted.size() * p / 100.0) - 1));
        return String.format(Locale.ROOT, "%.1f", sorted.get(i) / 1000.0);
    }
}
