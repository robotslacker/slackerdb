import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * dbsharding P0: TPC-H queries split by hand into stage SQL and run on the nodes of a SlackerDB REST cluster, against
 * the same query run whole on one node. See README.md in this directory.
 *
 * <pre>
 * ShardTpch load &lt;node&gt; &lt;sf&gt;
 * ShardTpch run &lt;results dir&gt; &lt;shuffle prefix&gt; &lt;node,node,...&gt;
 *     -Dqueries=Q1,Q6,Q5,Q3,Q9,Q18,QD -Dworkers=1,2,4,6 -Dreps=3 -Dbaseline=true
 *     -Dconcurrency=0 -Dprobe=500
 * </pre>
 *
 * -Dconcurrency=K caps the workers that run a stage at the same time (0: all of them), the cap on sharding's share of
 * the shared object store (DBSHARDING-DESIGN.md §5.7). -Dprobe=MS writes and reads back one small object every MS
 * milliseconds while each query runs and records the latency (0: off): that is the kind of request the cluster lease
 * makes, so it shows whether a run would stall the lease.
 *
 * Every stage runs on the workers through their PG port: a worker reads its share of a table with
 * ducklake_scan_task, and hands rows on to the next stage by writing Parquet under the shuffle prefix, partitioned by
 * hash(key) % workers (COPY ... PARTITION_BY (__p)). The first node is the coordinator: it plans the scans and runs
 * the final step.
 */
public class ShardTpch {
    static final String CAT = System.getProperty("catalog", "lake");
    static final List<String> TABLES = List.of("lineitem", "orders", "partsupp", "part", "customer", "supplier", "nation", "region");

    public static void main(String[] a) throws Exception {
        switch (a.length == 0 ? "" : a[0]) {
            case "load" -> load(a[1], Double.parseDouble(a[2]));
            case "run" -> run(Path.of(a[1]), stripSlash(a[2]), a[3].split(","));
            default -> {
                System.err.println("usage: ShardTpch load <node> <sf> | run <results dir> <shuffle prefix> <node,node,...>");
                System.exit(2);
            }
        }
    }

    static Connection connect(String node) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://" + node + "/" + CAT
                + "?connectTimeout=10&loginTimeout=60&socketTimeout=0&tcpKeepAlive=true", "tpch", "tpch");
    }

    static void log(String s) {
        System.out.println(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + " " + s);
        System.out.flush();
    }

    static String stripSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    // ------------------------------------------------------------------ load

    /**
     * Generates TPC-H in children of about half a scale factor each (dbgen children/step) and inserts each child into
     * the lake in one transaction, so every table gets files of a few million rows. Resumes after the last child
     * committed, which tpch_load records.
     */
    static void load(String node, double sf) throws SQLException {
        int children = Math.max(1, (int) Math.round(sf * 2));
        try (Connection c = connect(node); Statement s = c.createStatement()) {
            s.execute("LOAD tpch");
            s.execute("CREATE SCHEMA IF NOT EXISTS memory.tpchgen");
            s.execute("CREATE TABLE IF NOT EXISTS " + CAT + ".main.tpch_load (sf DOUBLE, children INTEGER, step INTEGER, rows BIGINT)");
            int next = 0;
            try (ResultSet rs = s.executeQuery("SELECT max(step), any_value(sf), any_value(children) FROM " + CAT + ".main.tpch_load")) {
                rs.next();
                if (rs.getObject(1) != null) {
                    if (rs.getDouble(2) != sf || rs.getInt(3) != children) {
                        throw new IllegalStateException("the lake already holds a load of sf " + rs.getDouble(2)
                                + "; use a new PREFIX for another scale factor");
                    }
                    next = rs.getInt(1) + 1;
                }
            }
            log("load sf " + sf + " in " + children + " children, from child " + next);
            for (int step = next; step < children; step++) {
                long t0 = System.nanoTime();
                for (String t : TABLES) {
                    s.execute("DROP TABLE IF EXISTS memory.tpchgen." + t);
                }
                s.execute("CALL dbgen(sf=" + sf + ", catalog='memory', schema='tpchgen'"
                        + (children > 1 ? ", children=" + children + ", step=" + step : "") + ")");
                for (String t : TABLES) {
                    s.execute("CREATE TABLE IF NOT EXISTS " + CAT + ".main." + t + " AS SELECT * FROM memory.tpchgen." + t + " LIMIT 0");
                }
                long rows;
                try (ResultSet rs = s.executeQuery("SELECT count(*) FROM memory.tpchgen.lineitem")) {
                    rs.next();
                    rows = rs.getLong(1);
                }
                c.setAutoCommit(false);
                for (String t : TABLES) {
                    s.execute("INSERT INTO " + CAT + ".main." + t + " SELECT * FROM memory.tpchgen." + t);
                }
                s.execute("INSERT INTO " + CAT + ".main.tpch_load VALUES (" + sf + ", " + children + ", " + step + ", " + rows + ")");
                c.commit();
                c.setAutoCommit(true);
                log("child " + (step + 1) + "/" + children + ": " + rows + " lineitem rows, " + (System.nanoTime() - t0) / 1_000_000 + " ms");
            }
            for (String t : TABLES) {
                s.execute("DROP TABLE IF EXISTS memory.tpchgen." + t);
            }
            for (String t : TABLES) {
                try (ResultSet rs = s.executeQuery("SELECT count(*), (SELECT count(*) FROM ducklake_list_files('" + CAT + "', '" + t
                        + "')) FROM " + CAT + ".main." + t)) {
                    rs.next();
                    log(String.format("%-9s %,15d rows %6d files", t, rs.getLong(1), rs.getLong(2)));
                }
            }
        }
    }

    // ------------------------------------------------------------------ storage probe

    /**
     * Writes and reads back one small object on the shared object store every -Dprobe ms while a query runs, from the
     * driver, with the S3 client the cluster lease uses (S3LeaseStore.client): a lease renewal is exactly such a
     * request, so the latencies show whether the run would have stalled the lease. It runs on its own thread outside
     * every node, so a busy DuckDB on a node does not slow it down; what it measures is the object store.
     *
     * <p>Each request may take up to -Dprobe.timeout ms (default 60000) so that a stall is measured rather than cut
     * short; a request still running when the query ends counts with the time it has taken so far. Needs
     * AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY in the environment and -Ds3.endpoint (tpch.sh passes both).</p>
     */
    static final class Probe {
        /** n, p50, p99, max (ms) and errors of the requests of one query run; all empty when the probe is off. */
        record Stats(Object n, Object p50, Object p99, Object max, Object errors) {
            List<Object> fields() {
                return List.of(n, p50, p99, max, errors);
            }
        }

        static final Stats OFF = new Stats("", "", "", "", "");
        private static software.amazon.awssdk.services.s3.S3Client client;

        private final String bucket;
        private final String key;
        private final Path csv;
        private final String tag;
        private final List<Long> samples = new ArrayList<>();
        private volatile boolean stopped;
        private volatile long inFlightSince;
        private volatile String inFlightOp = "";
        private int errors;
        private Thread thread;

        private Probe(String bucket, String key, Path csv, String tag) {
            this.bucket = bucket;
            this.key = key;
            this.csv = csv;
            this.tag = tag;
        }

        static Probe start(String object, Path csv, String tag) {
            if (PROBE_MS <= 0) {
                return null;
            }
            String rest = object.substring("s3://".length());
            Probe p = new Probe(rest.substring(0, rest.indexOf('/')), rest.substring(rest.indexOf('/') + 1), csv, tag);
            System.setProperty("probe.bucket", p.bucket);
            p.thread = new Thread(p::loop, "storage-probe");
            p.thread.setDaemon(true);
            p.thread.start();
            return p;
        }

        private static synchronized software.amazon.awssdk.services.s3.S3Client client() {
            if (client == null) {
                String endpoint = System.getProperty("s3.endpoint", "");
                if (endpoint.isEmpty()) {
                    throw new IllegalStateException("the storage probe needs -Ds3.endpoint (or -Dprobe=0)");
                }
                client = org.slackerdb.dbmoraine.lease.S3LeaseStore.client(endpoint, System.getProperty("s3.region", "us-east-1"),
                        System.getenv("AWS_ACCESS_KEY_ID"), System.getenv("AWS_SECRET_ACCESS_KEY"),
                        java.time.Duration.ofMillis(Long.getLong("probe.timeout", 60000)));
                // one untimed request first: opening the connection must not count as the latency of the first query
                try {
                    client.headBucket(b -> b.bucket(System.getProperty("probe.bucket")));
                } catch (RuntimeException e) {
                    log("storage probe: " + oneLine(String.valueOf(e.getMessage())));
                }
            }
            return client;
        }

        private void loop() {
            long seq = 0;
            while (!stopped) {
                long round = System.nanoTime();
                String body = tag + " " + (++seq);
                software.amazon.awssdk.services.s3.S3Client s3;
                try {
                    s3 = client();
                } catch (RuntimeException e) {
                    log("storage probe off: " + oneLine(String.valueOf(e.getMessage())));
                    return;
                }
                String error = time("put", () -> s3.putObject(b -> b.bucket(bucket).key(key),
                        software.amazon.awssdk.core.sync.RequestBody.fromString(body)));
                if (!stopped) {
                    String[] read = new String[1];
                    String readError = time("get", () -> read[0] = s3.getObjectAsBytes(b -> b.bucket(bucket).key(key)).asUtf8String());
                    if (readError == null && !body.equals(read[0])) {
                        record("get", 0, "read back a different object: " + read[0]);
                    }
                    error = error == null ? readError : error;
                }
                long rest = PROBE_MS - (System.nanoTime() - round) / 1_000_000;
                if (rest > 0 && !stopped) {
                    try {
                        Thread.sleep(rest);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }

        /** Runs one request and records its latency; returns its error, or null. */
        private String time(String op, Runnable request) {
            inFlightOp = op;
            inFlightSince = System.nanoTime();
            String error = null;
            try {
                request.run();
            } catch (RuntimeException e) {
                error = oneLine(String.valueOf(e.getMessage()));
            }
            long ms = (System.nanoTime() - inFlightSince) / 1_000_000;
            inFlightSince = 0;
            if (!stopped) {
                record(op, ms, error);
            }
            return error;
        }

        private synchronized void record(String op, long ms, String error) {
            samples.add(ms);
            if (error != null) {
                errors++;
            }
            try {
                line(csv, LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")), tag.split(",")[0],
                        tag.split(",")[1], tag.split(",")[2], tag.split(",")[3], op, ms, error == null ? "" : error);
            } catch (IOException e) {
                // the summary still has the numbers
            }
        }

        /** Stops the probe and returns the statistics of the run; null-safe for a probe that is off. */
        Stats stop() {
            stopped = true;
            long since = inFlightSince;
            synchronized (this) {
                if (since != 0) {
                    // still waiting for the object store: count what it has taken so far
                    record(inFlightOp, (System.nanoTime() - since) / 1_000_000, "unfinished when the query ended");
                }
                if (samples.isEmpty()) {
                    return new Stats(0, "", "", "", errors);
                }
                List<Long> sorted = new ArrayList<>(samples);
                sorted.sort(null);
                return new Stats(sorted.size(), percentile(sorted, 0.50), percentile(sorted, 0.99), sorted.get(sorted.size() - 1), errors);
            }
        }

        static Stats stop(Probe p) {
            return p == null ? OFF : p.stop();
        }

        private static long percentile(List<Long> sorted, double q) {
            return sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(q * sorted.size()) - 1));
        }

        static String describe(Stats st) {
            if (st == OFF || "".equals(st.max())) {
                return "-";
            }
            return "p50 " + st.p50() + " ms / max " + st.max() + " ms" + (Integer.valueOf(0).equals(st.errors()) ? "" : " (" + st.errors() + " errors)");
        }
    }

    // ------------------------------------------------------------------ run

    interface Query {
        /** The whole query, with $table for each table. */
        String baseline();

        List<String> sharded(Ctx c) throws Exception;
    }

    static final Map<String, Query> QUERIES = new LinkedHashMap<>();

    /** Most workers running a stage at once; 0 or more than the workers means all of them. */
    static final int CONCURRENCY = Integer.getInteger("concurrency", 0);
    /** Interval of the storage latency probe in ms; 0 turns it off. */
    static final int PROBE_MS = Integer.getInteger("probe", 500);

    static void run(Path out, String shuffle, String[] nodes) throws Exception {
        List<String> queries = Arrays.asList(System.getProperty("queries", "Q1,Q6,Q5,Q3,Q9,Q18,QD").split(","));
        int[] workers = Arrays.stream(System.getProperty("workers", "1,2,4,6").split(",")).mapToInt(Integer::parseInt).toArray();
        int reps = Integer.parseInt(System.getProperty("reps", "3"));
        boolean baseline = Boolean.parseBoolean(System.getProperty("baseline", "true"));
        int maxW = Arrays.stream(workers).max().orElse(1);
        if (maxW > nodes.length) {
            throw new IllegalArgumentException(maxW + " workers but only " + nodes.length + " nodes");
        }
        for (String q : queries) {
            if (!QUERIES.containsKey(q)) {
                throw new IllegalArgumentException("unknown query " + q + "; known: " + QUERIES.keySet());
            }
        }
        Files.createDirectories(out);
        String runId = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        Path csv = out.resolve("tpch-" + runId + ".csv");
        Files.writeString(csv, "run,query,mode,workers,rep,ms,stages_ms,shuffle_files,shuffle_rows,shuffle_bytes,scan_bytes,rows,correct,error,"
                + "concurrency,probe_n,probe_p50_ms,probe_p99_ms,probe_max_ms,probe_errors\n");
        Path probeCsv = out.resolve("tpch-" + runId + ".probe.csv");
        Files.writeString(probeCsv, "time,query,mode,workers,rep,op,ms,error\n");
        String probeObject = shuffle + "/" + runId + "/probe.txt";

        Connection coord = connect(nodes[0]);
        Connection[] wc = new Connection[maxW];
        for (int i = 0; i < maxW; i++) {
            wc[i] = connect(nodes[i]);
        }
        long snap = queryLong(coord, "SELECT max(snapshot_id) FROM ducklake_snapshots('" + CAT + "')");
        try (PrintWriter env = new PrintWriter(Files.newBufferedWriter(out.resolve("tpch-" + runId + ".env.txt")))) {
            env.println("nodes=" + String.join(",", nodes));
            env.println("snapshot=" + snap);
            env.println("queries=" + queries + " workers=" + Arrays.toString(workers) + " reps=" + reps);
            env.println("concurrency=" + (CONCURRENCY > 0 ? CONCURRENCY : "all") + " probe=" + (PROBE_MS > 0 ? PROBE_MS + " ms" : "off"));
            env.println("shuffle=" + shuffle + "/" + runId);
            for (String t : TABLES) {
                env.println(t + " " + queryText(coord, "SELECT count(*) || ' rows, ' || (SELECT count(*) || ' files, ' || coalesce(sum(data_file_size_bytes), 0) || ' bytes' FROM ducklake_list_files('"
                        + CAT + "', '" + t + "')) FROM " + CAT + ".main." + t));
            }
            env.println("version " + queryText(coord, "SELECT library_version || ' ' || source_id FROM pragma_version()"));
            env.println("threads " + queryText(coord, "SELECT current_setting('threads')") + ", memory_limit "
                    + queryText(coord, "SELECT current_setting('memory_limit')"));
        }
        log("run " + runId + " on snapshot " + snap + "; results in " + csv);

        Map<String, List<String>> expected = new LinkedHashMap<>();
        for (String q : queries) {
            Query def = QUERIES.get(q);
            if (baseline) {
                for (int rep = 1; rep <= reps; rep++) {
                    Probe probe = Probe.start(probeObject, probeCsv, q + ",baseline,1," + rep);
                    long t0 = System.nanoTime();
                    String error = "";
                    List<String> rows = null;
                    try {
                        rows = fetch(coord, tables(def.baseline(), snap));
                    } catch (SQLException e) {
                        error = oneLine(e.getMessage());
                    }
                    long ms = (System.nanoTime() - t0) / 1_000_000;
                    Probe.Stats probeStats = Probe.stop(probe);
                    String correct = "";
                    if (rows != null) {
                        List<String> prev = expected.putIfAbsent(q, rows);
                        correct = prev == null ? "ref" : String.valueOf(prev.equals(rows));
                    }
                    line(csv, runId, q, "baseline", 1, rep, ms, "", 0, 0, 0, 0, rows == null ? -1 : rows.size(), correct, error,
                            "", probeStats);
                    log(String.format("%-4s baseline      rep %d %8d ms %s", q, rep, ms, error.isEmpty() ? "" : "ERROR " + error));
                }
            }
            for (int w : workers) {
                for (int rep = 1; rep <= reps; rep++) {
                    Ctx c = new Ctx(coord, wc, w, snap, shuffle + "/" + runId + "/" + q.toLowerCase() + "/w" + w + "-r" + rep);
                    Probe probe = Probe.start(probeObject, probeCsv, q + ",sharded," + w + "," + rep);
                    long t0 = System.nanoTime();
                    String error = "";
                    List<String> rows = null;
                    try {
                        rows = def.sharded(c);
                    } catch (Exception e) {
                        error = oneLine(String.valueOf(e.getMessage()));
                    }
                    long ms = (System.nanoTime() - t0) / 1_000_000;
                    Probe.Stats probeStats = Probe.stop(probe);
                    if (rows != null) {
                        try {
                            c.measureShuffle();
                        } catch (SQLException e) {
                            error = "measure: " + oneLine(e.getMessage());
                        }
                    }
                    clean(c.dir);
                    String correct = rows == null ? "" : expected.containsKey(q) ? String.valueOf(expected.get(q).equals(rows)) : "no-baseline";
                    if (rows != null && "false".equals(correct)) {
                        Path diff = out.resolve("tpch-" + runId + "-" + q + "-w" + w + "-r" + rep + ".diff.txt");
                        Files.writeString(diff, "baseline:\n" + String.join("\n", expected.get(q)) + "\n\nsharded:\n" + String.join("\n", rows) + "\n");
                    }
                    StringBuilder stages = new StringBuilder();
                    c.stageMs.forEach((k, v) -> stages.append(stages.isEmpty() ? "" : " ").append(k).append(':').append(v));
                    line(csv, runId, q, "sharded", w, rep, ms, stages.toString(), c.files, c.rowsWritten, c.bytesWritten, c.scanBytes,
                            rows == null ? -1 : rows.size(), correct, error, c.concurrency(), probeStats);
                    log(String.format("%-4s sharded w=%-2d rep %d %8d ms  %s  shuffle %s in %d files  correct=%s  storage %s %s", q, w, rep, ms,
                            stages, human(c.bytesWritten), c.files, correct, Probe.describe(probeStats), error.isEmpty() ? "" : "ERROR " + error));
                }
            }
        }
        coord.close();
        for (Connection c : wc) {
            c.close();
        }
        Path summary = out.resolve("tpch-" + runId + ".md");
        Files.writeString(summary, summarize(csv, workers));
        System.out.println();
        System.out.print(Files.readString(summary));
        log("summary in " + summary);
    }

    /**
     * Deletes what a run wrote under the shuffle prefix, so a whole test does not fill the object store: with
     * -Dcleaner=tpch.sh it runs "tpch.sh clean" for the directory of the run. -Dkeep=true keeps everything.
     */
    static void clean(String dir) throws IOException, InterruptedException {
        String cleaner = System.getProperty("cleaner", "");
        if (cleaner.isEmpty() || Boolean.parseBoolean(System.getProperty("keep", "false"))) {
            return;
        }
        ProcessBuilder pb = new ProcessBuilder("bash", cleaner, "clean").redirectErrorStream(true);
        pb.environment().put("SHUFFLE", dir);
        Process p = pb.start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (p.waitFor() != 0) {
            log("cleaning " + dir + " failed: " + output);
        }
    }

    static String oneLine(String s) {
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > 300 ? t.substring(0, 300) : t;
    }

    static void line(Path csv, Object... v) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (Object o : v) {
            if (o instanceof Probe.Stats st) {
                for (Object f : st.fields()) {
                    sb.append(',').append(f);
                }
                continue;
            }
            String s = String.valueOf(o);
            if (!sb.isEmpty()) {
                sb.append(',');
            }
            sb.append(s.contains(",") || s.contains("\"") ? "\"" + s.replace("\"", "\"\"") + "\"" : s);
        }
        Files.writeString(csv, sb.append('\n').toString(), StandardOpenOption.APPEND);
    }

    static String human(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        String[] u = {"KB", "MB", "GB", "TB"};
        double v = bytes;
        int i = -1;
        while (v >= 1024 && i < u.length - 1) {
            v /= 1024;
            i++;
        }
        return String.format("%.1f %s", v, u[i]);
    }

    /** Fastest repetition of each query and mode; the speedup is the fastest baseline over the fastest sharded run. */
    static String summarize(Path csv, int[] workers) throws Exception {
        try (Connection d = DriverManager.getConnection("jdbc:duckdb:"); Statement s = d.createStatement()) {
            s.execute("CREATE TABLE r AS SELECT * FROM read_csv('" + csv.toAbsolutePath().toString().replace("'", "''")
                    + "', header=true, all_varchar=false, types={'correct': 'VARCHAR', 'error': 'VARCHAR', 'stages_ms': 'VARCHAR', "
                    + "'concurrency': 'VARCHAR', 'probe_n': 'BIGINT', 'probe_p50_ms': 'BIGINT', 'probe_p99_ms': 'BIGINT', "
                    + "'probe_max_ms': 'BIGINT', 'probe_errors': 'BIGINT'})");
            StringBuilder sb = new StringBuilder("| query | baseline ms |");
            StringBuilder sep = new StringBuilder("|---|---:|");
            for (int w : workers) {
                sb.append(" ").append(w).append(" workers ms |");
                sep.append("---:|");
            }
            sb.append(" speedup at ").append(workers[workers.length - 1]).append(" | shuffle at ").append(workers[workers.length - 1])
                    .append(" | scanned | correct |\n").append(sep).append("---:|---:|---:|---|\n");
            List<String> qs = new ArrayList<>();
            try (ResultSet rs = s.executeQuery("SELECT DISTINCT query, min(rowid) FROM r GROUP BY query ORDER BY 2")) {
                while (rs.next()) {
                    qs.add(rs.getString(1));
                }
            }
            for (String q : qs) {
                Long base = best(s, q, "baseline", 1);
                sb.append("| ").append(q).append(" | ").append(cell(s, q, "baseline", 1)).append(" |");
                Long last = null;
                for (int w : workers) {
                    sb.append(" ").append(cell(s, q, "sharded", w)).append(" |");
                    last = best(s, q, "sharded", w);
                }
                int wl = workers[workers.length - 1];
                sb.append(" ").append(base != null && last != null && last > 0 ? String.format("%.2fx", (double) base / last) : "-").append(" |");
                try (ResultSet rs = s.executeQuery("SELECT max(shuffle_bytes), max(scan_bytes) FROM r WHERE query = '" + q
                        + "' AND mode = 'sharded' AND workers = " + wl + " AND error IS NULL")) {
                    rs.next();
                    sb.append(" ").append(rs.getObject(1) == null ? "-" : human(rs.getLong(1))).append(" | ")
                            .append(rs.getObject(2) == null ? "-" : human(rs.getLong(2))).append(" |");
                }
                try (ResultSet rs = s.executeQuery("SELECT count(*) FILTER (correct = 'true'), count(*) FILTER (correct = 'false'), "
                        + "count(*) FILTER (error IS NOT NULL) FROM r WHERE query = '" + q + "' AND mode = 'sharded'")) {
                    rs.next();
                    sb.append(" ").append(rs.getLong(1)).append(" ok").append(rs.getLong(2) > 0 ? ", " + rs.getLong(2) + " WRONG" : "")
                            .append(rs.getLong(3) > 0 ? ", " + rs.getLong(3) + " failed" : "").append(" |\n");
                }
            }
            sb.append("\nEach cell is the fastest repetition (the first, cold one in parentheses). ")
                    .append("Shuffle is the Parquet written under the shuffle prefix; scanned is the data the scan tasks covered.\n");
            if (PROBE_MS > 0) {
                sb.append("\nStorage latency while the query ran: one small PUT and GET every ").append(PROBE_MS)
                        .append(" ms with the lease's S3 client (ms; worst of all repetitions). ")
                        .append("A lease request times out after cluster.lease_request_timeout_ms (default 1000) and the primary ")
                        .append("demotes after cluster.lease_demote_after_ms (default 3000) without a renewal.\n\n")
                        .append("| query | mode | workers | concurrency | p50 | p99 | max | errors |\n|---|---|---:|---:|---:|---:|---:|---:|\n");
                try (ResultSet rs = s.executeQuery("SELECT query, mode, workers, coalesce(any_value(concurrency), ''), max(probe_p50_ms), "
                        + "max(probe_p99_ms), max(probe_max_ms), sum(probe_errors) FROM r WHERE probe_n > 0 "
                        + "GROUP BY query, mode, workers ORDER BY min(rowid)")) {
                    while (rs.next()) {
                        sb.append("| ").append(rs.getString(1)).append(" | ").append(rs.getString(2)).append(" | ").append(rs.getInt(3))
                                .append(" | ").append(rs.getString(4).isEmpty() ? "-" : rs.getString(4))
                                .append(" | ").append(rs.getLong(5)).append(" | ").append(rs.getLong(6)).append(" | ").append(rs.getLong(7))
                                .append(" | ").append(rs.getLong(8)).append(" |\n");
                    }
                }
            }
            return sb.toString();
        }
    }

    static Long best(Statement s, String q, String mode, int w) throws SQLException {
        try (ResultSet rs = s.executeQuery("SELECT min(ms) FROM r WHERE query = '" + q + "' AND mode = '" + mode + "' AND workers = " + w
                + " AND error IS NULL")) {
            rs.next();
            return rs.getObject(1) == null ? null : rs.getLong(1);
        }
    }

    static String cell(Statement s, String q, String mode, int w) throws SQLException {
        try (ResultSet rs = s.executeQuery("SELECT min(ms) FILTER (error IS NULL), arg_min(CASE WHEN error IS NULL THEN ms::VARCHAR ELSE 'failed' END, rep), "
                + "count(*) FILTER (error IS NOT NULL) FROM r WHERE query = '" + q + "' AND mode = '" + mode + "' AND workers = " + w)) {
            if (!rs.next() || rs.getString(2) == null) {
                return "-";
            }
            String b = rs.getObject(1) == null ? "failed" : String.valueOf(rs.getLong(1));
            return b + " (" + rs.getString(2) + ")";
        }
    }

    static final Pattern TABLE_REF = Pattern.compile("\\$([a-z]+)(?::([a-z]+))?");

    /** $table, or $table:alias, becomes the table at the snapshot of the run (DuckDB wants the alias before AT). */
    static String tables(String sql, long snap) {
        Matcher m = TABLE_REF.matcher(sql);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            if (!TABLES.contains(m.group(1))) {
                throw new IllegalArgumentException("unknown table $" + m.group(1));
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(CAT + ".main." + m.group(1) + (m.group(2) == null ? "" : " " + m.group(2))
                    + " AT (VERSION => " + snap + ")"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    static List<String> fetch(Connection c, String sql) throws SQLException {
        List<String> rows = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            while (rs.next()) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    sb.append(i > 1 ? "|" : "").append(rs.getString(i));
                }
                rows.add(sb.toString());
            }
        }
        return rows;
    }

    static long queryLong(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    static String queryText(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            rs.next();
            return rs.getString(1);
        }
    }

    /** One sharded execution of a query on the first w workers. */
    static final class Ctx {
        final Connection coord;
        final Connection[] workers;
        final int w;
        final long snap;
        final String dir;
        final Map<String, Long> stageMs = new LinkedHashMap<>();
        /** Per table, per worker: the data file ids it scans, and whether it also reads the inlined rows. */
        final Map<String, List<List<String>>> fileIds = new LinkedHashMap<>();
        final Map<String, Integer> inlinedWorker = new LinkedHashMap<>();
        final Map<String, String[]> taskHead = new LinkedHashMap<>();
        long files;
        long rowsWritten;
        long bytesWritten;
        long scanBytes;

        Ctx(Connection coord, Connection[] workers, int w, long snap, String dir) {
            this.coord = coord;
            this.workers = workers;
            this.w = w;
            this.snap = snap;
            this.dir = dir;
        }

        /**
         * Plans the scans of the tables on the coordinator and spreads the tasks over the workers, largest first to the
         * least loaded. The data tasks of one worker are merged into one task: a data task is a list of file ids.
         */
        void plan(String... tables) throws SQLException {
            long t0 = System.nanoTime();
            for (String t : tables) {
                List<List<String>> ids = new ArrayList<>();
                long[] load = new long[w];
                for (int i = 0; i < w; i++) {
                    ids.add(new ArrayList<>());
                }
                try (Statement s = coord.createStatement(); ResultSet rs = s.executeQuery(
                        "SELECT task.snapshot_id, task.table_id, task.max_file_id, task.kind, array_to_string(task.data_file_ids, ','), task_bytes "
                                + "FROM ducklake_plan_scan('" + CAT + "', '" + t + "', snapshot_version => " + snap + ") ORDER BY task_bytes DESC")) {
                    while (rs.next()) {
                        taskHead.put(t, new String[] {rs.getString(1), rs.getString(2), rs.getString(3)});
                        int least = 0;
                        for (int i = 1; i < w; i++) {
                            if (load[i] < load[least]) {
                                least = i;
                            }
                        }
                        long bytes = rs.getLong(6);
                        load[least] += Math.max(bytes, 1);
                        scanBytes += bytes;
                        if ("inlined".equals(rs.getString(4))) {
                            inlinedWorker.put(t, least);
                        } else if (!rs.getString(5).isEmpty()) {
                            ids.get(least).addAll(Arrays.asList(rs.getString(5).split(",")));
                        }
                    }
                }
                fileIds.put(t, ids);
            }
            stageMs.merge("plan", (System.nanoTime() - t0) / 1_000_000, Long::sum);
        }

        String task(String t, String kind, String ids) {
            String[] h = taskHead.get(t);
            return "ducklake_scan_task('" + CAT + "', '" + t + "', struct_pack(snapshot_id := " + h[0] + "::UBIGINT, table_id := " + h[1]
                    + "::UBIGINT, max_file_id := " + h[2] + "::BIGINT, kind := '" + kind + "', data_file_ids := [" + ids + "]::UBIGINT[]))";
        }

        /** The rows of table t that worker i scans, as a subquery. */
        String scan(String t, int i) {
            List<String> parts = new ArrayList<>();
            List<String> ids = fileIds.get(t).get(i);
            if (!ids.isEmpty()) {
                parts.add("SELECT * FROM " + task(t, "data", String.join(",", ids)));
            }
            if (Integer.valueOf(i).equals(inlinedWorker.get(t))) {
                parts.add("SELECT * FROM " + task(t, "inlined", ""));
            }
            if (parts.isEmpty()) {
                parts.add("SELECT * FROM " + CAT + ".main." + t + " AT (VERSION => " + snap + ") LIMIT 0");
            }
            return "(" + String.join(" UNION ALL ", parts) + ")";
        }

        String sql(String s) {
            return tables(s, snap).replace("%P", String.valueOf(w));
        }

        /** Writes the rows to one file of worker i. */
        String copy(String select, String name, int i) {
            return "COPY (" + sql(select) + ") TO '" + dir + "/" + name + "/w" + i + ".parquet' (FORMAT parquet)";
        }

        /** Writes the rows partitioned by their __p column, the partition that reads them in the next stage. */
        String copyPart(String select, String name, int i) {
            return "COPY (" + sql(select) + ") TO '" + dir + "/" + name + "/w" + i + "' (FORMAT parquet, PARTITION_BY (__p))";
        }

        /** Partition k of what the workers wrote with copyPart. */
        String part(String name, int k) {
            return "read_parquet('" + dir + "/" + name + "/*/__p=" + k + "/*.parquet', hive_partitioning = false)";
        }

        /** Everything the workers wrote with copy. */
        String all(String name) {
            return "read_parquet('" + dir + "/" + name + "/*.parquet')";
        }

        /** Most workers that run a stage at the same time: -Dconcurrency, at most all w of them. */
        int concurrency() {
            return CONCURRENCY > 0 ? Math.min(CONCURRENCY, w) : w;
        }

        /**
         * Runs one stage: each worker runs its statements in order, at most concurrency() workers at a time; the others
         * wait for a free slot, in worker order.
         */
        void stage(String name, IntFunction<List<String>> statements) throws Exception {
            long t0 = System.nanoTime();
            ExecutorService pool = Executors.newFixedThreadPool(concurrency());
            try {
                List<Future<Void>> fs = new ArrayList<>();
                for (int i = 0; i < w; i++) {
                    List<String> sqls = statements.apply(i);
                    Connection c = workers[i];
                    fs.add(pool.submit(() -> {
                        try (Statement s = c.createStatement()) {
                            for (String q : sqls) {
                                s.execute(q);
                            }
                        }
                        return null;
                    }));
                }
                Exception failure = null;
                for (int i = 0; i < fs.size(); i++) {
                    try {
                        fs.get(i).get();
                    } catch (java.util.concurrent.ExecutionException e) {
                        if (failure == null) {
                            failure = new Exception(name + " on worker " + i + ": " + e.getCause().getMessage(), e.getCause());
                        }
                    }
                }
                if (failure != null) {
                    throw failure;
                }
            } finally {
                pool.shutdown();
                stageMs.put(name, (System.nanoTime() - t0) / 1_000_000);
            }
        }

        /**
         * What the stages wrote, from the Parquet footers, after the run and outside its time. (COPY ... RETURN_STATS
         * would give it directly, but over the PG port its rows arrive without a row description.)
         */
        void measureShuffle() throws SQLException {
            try (Statement s = coord.createStatement(); ResultSet rs = s.executeQuery(
                    "SELECT count(*), coalesce(sum(num_rows), 0), coalesce(sum(file_size_bytes), 0) FROM parquet_file_metadata('" + dir + "/**/*.parquet')")) {
                rs.next();
                files = rs.getLong(1);
                rowsWritten = rs.getLong(2);
                bytesWritten = rs.getLong(3);
            }
        }

        /** The final step, on the coordinator. */
        List<String> fin(String select) throws SQLException {
            long t0 = System.nanoTime();
            try {
                return fetch(coord, sql(select));
            } finally {
                stageMs.put("final", (System.nanoTime() - t0) / 1_000_000);
            }
        }
    }

    static List<String> list(String... s) {
        return List.of(s);
    }

    // ------------------------------------------------------------------ queries
    // The sharded results must equal the baseline text exactly: sums of DECIMAL are exact in any order, and averages
    // are computed in both as sum / count.

    static {
        QUERIES.put("Q1", new Query() {
            public String baseline() {
                return """
                        SELECT l_returnflag, l_linestatus, sum(l_quantity), sum(l_extendedprice), sum(l_extendedprice * (1 - l_discount)),
                               sum(l_extendedprice * (1 - l_discount) * (1 + l_tax)), round((sum(l_quantity) / count(*))::DOUBLE, 4),
                               round((sum(l_extendedprice) / count(*))::DOUBLE, 4), round((sum(l_discount) / count(*))::DOUBLE, 6), count(*)
                        FROM $lineitem WHERE l_shipdate <= DATE '1998-12-01' - INTERVAL 90 DAY
                        GROUP BY l_returnflag, l_linestatus ORDER BY l_returnflag, l_linestatus""";
            }

            public List<String> sharded(Ctx c) throws Exception {
                c.plan("lineitem");
                c.stage("scan", i -> list(c.copy("""
                        SELECT l_returnflag, l_linestatus, sum(l_quantity) AS sq, sum(l_extendedprice) AS sbp,
                               sum(l_extendedprice * (1 - l_discount)) AS sdp, sum(l_extendedprice * (1 - l_discount) * (1 + l_tax)) AS sc,
                               sum(l_discount) AS sd, count(*) AS n
                        FROM %s WHERE l_shipdate <= DATE '1998-12-01' - INTERVAL 90 DAY GROUP BY l_returnflag, l_linestatus"""
                        .formatted(c.scan("lineitem", i)), "s1", i)));
                return c.fin("""
                        SELECT l_returnflag, l_linestatus, sum(sq), sum(sbp), sum(sdp), sum(sc), round((sum(sq) / sum(n))::DOUBLE, 4),
                               round((sum(sbp) / sum(n))::DOUBLE, 4), round((sum(sd) / sum(n))::DOUBLE, 6), sum(n)::BIGINT
                        FROM %s GROUP BY l_returnflag, l_linestatus ORDER BY l_returnflag, l_linestatus""".formatted(c.all("s1")));
            }
        });

        QUERIES.put("Q6", new Query() {
            static final String WHERE = "l_shipdate >= DATE '1994-01-01' AND l_shipdate < DATE '1995-01-01' "
                    + "AND l_discount BETWEEN 0.05 AND 0.07 AND l_quantity < 24";

            public String baseline() {
                return "SELECT sum(l_extendedprice * l_discount) FROM $lineitem WHERE " + WHERE;
            }

            public List<String> sharded(Ctx c) throws Exception {
                c.plan("lineitem");
                c.stage("scan", i -> list(c.copy("SELECT sum(l_extendedprice * l_discount) AS rev FROM " + c.scan("lineitem", i)
                        + " WHERE " + WHERE, "s1", i)));
                return c.fin("SELECT sum(rev) FROM " + c.all("s1"));
            }
        });

        // broadcast join: the qualifying orders (one year, customers in ASIA) are small; every worker reads all of them
        QUERIES.put("Q5", new Query() {
            public String baseline() {
                return """
                        SELECT n_name, sum(l_extendedprice * (1 - l_discount)) AS revenue
                        FROM $customer, $orders, $lineitem, $supplier, $nation, $region
                        WHERE c_custkey = o_custkey AND l_orderkey = o_orderkey AND l_suppkey = s_suppkey AND c_nationkey = s_nationkey
                          AND s_nationkey = n_nationkey AND n_regionkey = r_regionkey AND r_name = 'ASIA'
                          AND o_orderdate >= DATE '1994-01-01' AND o_orderdate < DATE '1995-01-01'
                        GROUP BY n_name ORDER BY revenue DESC, n_name""";
            }

            public List<String> sharded(Ctx c) throws Exception {
                c.plan("orders", "lineitem");
                c.stage("orders", i -> list(c.copy("""
                        SELECT o.o_orderkey, c.c_nationkey FROM %s o
                        JOIN $customer:c ON c.c_custkey = o.o_custkey JOIN $nation:n ON n.n_nationkey = c.c_nationkey
                        JOIN $region:r ON r.r_regionkey = n.n_regionkey
                        WHERE r.r_name = 'ASIA' AND o.o_orderdate >= DATE '1994-01-01' AND o.o_orderdate < DATE '1995-01-01'"""
                        .formatted(c.scan("orders", i)), "bo", i)));
                c.stage("lineitem", i -> list(c.copy("""
                        SELECT n.n_name, sum(l.l_extendedprice * (1 - l.l_discount)) AS revenue FROM %s l
                        JOIN %s o ON o.o_orderkey = l.l_orderkey
                        JOIN $supplier:s ON s.s_suppkey = l.l_suppkey AND s.s_nationkey = o.c_nationkey
                        JOIN $nation:n ON n.n_nationkey = s.s_nationkey GROUP BY n.n_name"""
                        .formatted(c.scan("lineitem", i), c.all("bo")), "s2", i)));
                return c.fin("SELECT n_name, sum(revenue) AS revenue FROM " + c.all("s2") + " GROUP BY n_name ORDER BY revenue DESC, n_name");
            }
        });

        // shuffle join: orders and lineitem both partitioned by order key
        QUERIES.put("Q3", new Query() {
            public String baseline() {
                return """
                        SELECT l_orderkey, sum(l_extendedprice * (1 - l_discount)) AS revenue, o_orderdate, o_shippriority
                        FROM $customer, $orders, $lineitem
                        WHERE c_mktsegment = 'BUILDING' AND c_custkey = o_custkey AND l_orderkey = o_orderkey
                          AND o_orderdate < DATE '1995-03-15' AND l_shipdate > DATE '1995-03-15'
                        GROUP BY l_orderkey, o_orderdate, o_shippriority ORDER BY revenue DESC, o_orderdate, l_orderkey LIMIT 10""";
            }

            public List<String> sharded(Ctx c) throws Exception {
                c.plan("orders", "lineitem");
                c.stage("scan", i -> list(
                        c.copyPart("""
                                SELECT o.o_orderkey, o.o_orderdate, o.o_shippriority, hash(o.o_orderkey) %% %%P AS __p FROM %s o
                                JOIN $customer:c ON c.c_custkey = o.o_custkey
                                WHERE c.c_mktsegment = 'BUILDING' AND o.o_orderdate < DATE '1995-03-15'""".formatted(c.scan("orders", i)), "o", i),
                        c.copyPart("SELECT l_orderkey, l_extendedprice * (1 - l_discount) AS rev, hash(l_orderkey) % %P AS __p FROM "
                                + c.scan("lineitem", i) + " WHERE l_shipdate > DATE '1995-03-15'", "l", i)));
                c.stage("join", k -> list(c.copy("""
                        SELECT l.l_orderkey, sum(l.rev) AS revenue, o.o_orderdate, o.o_shippriority FROM %s l JOIN %s o ON o.o_orderkey = l.l_orderkey
                        GROUP BY l.l_orderkey, o.o_orderdate, o.o_shippriority ORDER BY revenue DESC, o.o_orderdate, l.l_orderkey LIMIT 10"""
                        .formatted(c.part("l", k), c.part("o", k)), "s2", k)));
                return c.fin("SELECT l_orderkey, revenue, o_orderdate, o_shippriority FROM " + c.all("s2")
                        + " ORDER BY revenue DESC, o_orderdate, l_orderkey LIMIT 10");
            }
        });

        // two shuffles: lineitem with partsupp by (partkey, suppkey), then the result with orders by order key
        QUERIES.put("Q9", new Query() {
            static final String GREEN = "(SELECT p_partkey FROM $part WHERE p_name LIKE '%green%')";

            public String baseline() {
                return """
                        SELECT nation, o_year, sum(amount) AS sum_profit FROM (
                          SELECT n_name AS nation, extract(year FROM o_orderdate) AS o_year,
                                 l_extendedprice * (1 - l_discount) - ps_supplycost * l_quantity AS amount
                          FROM $part, $supplier, $lineitem, $partsupp, $orders, $nation
                          WHERE s_suppkey = l_suppkey AND ps_suppkey = l_suppkey AND ps_partkey = l_partkey AND p_partkey = l_partkey
                            AND o_orderkey = l_orderkey AND s_nationkey = n_nationkey AND p_name LIKE '%green%')
                        GROUP BY nation, o_year ORDER BY nation, o_year DESC""";
            }

            public List<String> sharded(Ctx c) throws Exception {
                c.plan("partsupp", "lineitem", "orders");
                c.stage("scan", i -> list(
                        c.copyPart("SELECT ps_partkey, ps_suppkey, ps_supplycost, hash(ps_partkey, ps_suppkey) % %P AS __p FROM "
                                + c.scan("partsupp", i) + " WHERE ps_partkey IN " + GREEN, "ps", i),
                        c.copyPart("SELECT l_orderkey, l_partkey, l_suppkey, l_extendedprice * (1 - l_discount) AS rev, l_quantity, "
                                + "hash(l_partkey, l_suppkey) % %P AS __p FROM " + c.scan("lineitem", i) + " WHERE l_partkey IN " + GREEN, "l", i),
                        c.copyPart("SELECT o_orderkey, extract(year FROM o_orderdate) AS o_year, hash(o_orderkey) % %P AS __p FROM "
                                + c.scan("orders", i), "o", i)));
                c.stage("join1", k -> list(c.copyPart("""
                        SELECT l.l_orderkey, n.n_name AS nation, l.rev - ps.ps_supplycost * l.l_quantity AS amount, hash(l.l_orderkey) %% %%P AS __p
                        FROM %s l JOIN %s ps ON ps.ps_partkey = l.l_partkey AND ps.ps_suppkey = l.l_suppkey
                        JOIN $supplier:s ON s.s_suppkey = l.l_suppkey JOIN $nation:n ON n.n_nationkey = s.s_nationkey"""
                        .formatted(c.part("l", k), c.part("ps", k)), "x", k)));
                c.stage("join2", k -> list(c.copy("""
                        SELECT x.nation, o.o_year, sum(x.amount) AS sum_profit FROM %s x JOIN %s o ON o.o_orderkey = x.l_orderkey
                        GROUP BY x.nation, o.o_year""".formatted(c.part("x", k), c.part("o", k)), "s3", k)));
                return c.fin("SELECT nation, o_year, sum(sum_profit) AS sum_profit FROM " + c.all("s3")
                        + " GROUP BY nation, o_year ORDER BY nation, o_year DESC");
            }
        });

        // shuffle aggregation: per-order quantities summed by order key, then joined with orders of the same partition
        QUERIES.put("Q18", new Query() {
            public String baseline() {
                return """
                        SELECT c_name, c_custkey, o_orderkey, o_orderdate, o_totalprice, sum(l_quantity)
                        FROM $customer, $orders, $lineitem
                        WHERE o_orderkey IN (SELECT l_orderkey FROM $lineitem GROUP BY l_orderkey HAVING sum(l_quantity) > 300)
                          AND c_custkey = o_custkey AND o_orderkey = l_orderkey
                        GROUP BY c_name, c_custkey, o_orderkey, o_orderdate, o_totalprice
                        ORDER BY o_totalprice DESC, o_orderdate, o_orderkey LIMIT 100""";
            }

            public List<String> sharded(Ctx c) throws Exception {
                c.plan("lineitem", "orders");
                c.stage("scan", i -> list(
                        c.copyPart("SELECT l_orderkey, sum(l_quantity) AS q, hash(l_orderkey) % %P AS __p FROM " + c.scan("lineitem", i)
                                + " GROUP BY l_orderkey", "l", i),
                        c.copyPart("SELECT o_orderkey, o_custkey, o_orderdate, o_totalprice, hash(o_orderkey) % %P AS __p FROM "
                                + c.scan("orders", i), "o", i)));
                c.stage("join", k -> list(c.copy("""
                        SELECT o.o_orderkey, o.o_custkey, o.o_orderdate, o.o_totalprice, l.q AS sum_qty
                        FROM (SELECT l_orderkey, sum(q) AS q FROM %s GROUP BY l_orderkey HAVING sum(q) > 300) l
                        JOIN %s o ON o.o_orderkey = l.l_orderkey""".formatted(c.part("l", k), c.part("o", k)), "s2", k)));
                return c.fin("""
                        SELECT c.c_name, c.c_custkey, x.o_orderkey, x.o_orderdate, x.o_totalprice, x.sum_qty
                        FROM %s x JOIN $customer:c ON c.c_custkey = x.o_custkey
                        ORDER BY x.o_totalprice DESC, x.o_orderdate, x.o_orderkey LIMIT 100""".formatted(c.all("s2")));
            }
        });

        // high-cardinality count(DISTINCT): every (ship mode, order) pair, partitioned by order key so the counts add up
        QUERIES.put("QD", new Query() {
            public String baseline() {
                return "SELECT l_shipmode, count(DISTINCT l_orderkey) FROM $lineitem GROUP BY l_shipmode ORDER BY l_shipmode";
            }

            public List<String> sharded(Ctx c) throws Exception {
                c.plan("lineitem");
                c.stage("scan", i -> list(c.copyPart("SELECT DISTINCT l_shipmode, l_orderkey, hash(l_orderkey) % %P AS __p FROM "
                        + c.scan("lineitem", i), "l", i)));
                c.stage("count", k -> list(c.copy("SELECT l_shipmode, count(DISTINCT l_orderkey) AS n FROM " + c.part("l", k)
                        + " GROUP BY l_shipmode", "s2", k)));
                return c.fin("SELECT l_shipmode, sum(n)::BIGINT FROM " + c.all("s2") + " GROUP BY l_shipmode ORDER BY l_shipmode");
            }
        });
    }
}
