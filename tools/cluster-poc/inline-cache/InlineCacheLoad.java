import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Concurrent repro (docs/DUCKLAKE-INLINE-CACHE-BUG.md): a moraine primary serving REST and a REST member in one JVM.
 * Like dbflink-sinker, 4 member writers each CTAS a staging table and insert a big batch (Parquet) and a small tail
 * (inlined); a committer then moves the staging tables into the target in one transaction.
 *
 * <pre>
 * java -cp duckdb_jdbc-2.0.1.0.jar InlineCacheLoad.java WORKDIR ROUNDS member|primary FLUSH_MS
 * </pre>
 * committer {@code member}: tail rows silently missing; {@code primary}: "Cannot open file ducklake_inlined_data_*".
 * FLUSH_MS > 0 runs ducklake_flush_inlined_data on the primary that often (0 = never).
 */
public class InlineCacheLoad {
    static String EXT = System.getenv().getOrDefault("MORAINE_EXT",
            System.getProperty("user.home") + "/work/moraine/build/release/extension/moraine/moraine.duckdb_extension");
    static Connection open() throws Exception {
        Properties p = new Properties(); p.setProperty("allow_unsigned_extensions", "true");
        Connection c = DriverManager.getConnection("jdbc:duckdb:", p);
        try (Statement s = c.createStatement()) { s.execute("LOAD '" + EXT + "'"); }
        return c;
    }
    static void exec(Connection c, String sql) throws SQLException { try (Statement s = c.createStatement()) { s.execute(sql); } }
    static String q(Connection c, String sql) {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            StringBuilder b = new StringBuilder();
            int n = r.getMetaData().getColumnCount();
            while (r.next()) { for (int i = 1; i <= n; i++) b.append(i > 1 ? "|" : "").append(r.getString(i)); b.append("; "); }
            return b.toString();
        } catch (SQLException e) { return "ERROR " + e.getMessage().split("\n")[0]; }
    }
    static String probe(Connection c, String id) {
        StringBuilder b = new StringBuilder();
        for (int v = 0; v < 200; v++) {
            String r = q(c, "SELECT count(*) FROM __ducklake_metadata_lake.ducklake_inlined_data_" + id + "_" + v);
            if (!r.startsWith("ERROR")) b.append(v).append("->").append(r);
        }
        return b.toString();
    }
    static String crossProbe(Connection c, String id, String st) {
        String name = q(c, "SELECT table_name FROM __ducklake_metadata_lake.ducklake_inlined_data_tables WHERE table_id = " + id).replace("; ", "");
        return name + " -> " + q(c, "SELECT count(*) FROM __ducklake_metadata_lake." + name)
                + " | then user scan on same conn: " + q(c, "SELECT count(*) FROM lake.stg." + st + " WHERE note = 'tail'");
    }
    static String newDb(Path dir, String st) {
        return "(skipped: one writer per store)";
    }
    static long one(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) { r.next(); return r.getLong(1); }
    }

    public static void main(String[] a) throws Exception {
        int rounds = Integer.parseInt(a[1]);
        String committerOn = a[2];          // member | primary
        long flushMs = Long.parseLong(a[3]); // 0 = no flush thread
        Path dir = Files.createTempDirectory(Paths.get(a[0]), "lake");
        Files.createDirectories(dir.resolve("data"));
        int port = 18000 + new Random().nextInt(1000);
        Connection primary = open();
        exec(primary, "ATTACH 'ducklake:moraine:" + dir.resolve("meta") + "' AS lake (DATA_PATH '" + dir.resolve("data") + "/')");
        exec(primary, "SELECT * FROM ducklake_rest_serve('lake', host := '127.0.0.1', port := " + port + ")");
        Connection memberDb = open();
        exec(memberDb, "ATTACH 'ducklake:rest:http://127.0.0.1:" + port + "/lake' AS lake");
        Connection pdup = ((org.duckdb.DuckDBConnection) primary).duplicate();
        exec(pdup, "CREATE SCHEMA lake.stg");
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong flushes = new AtomicLong();
        Thread flusher = new Thread(() -> {
            try (Connection f = ((org.duckdb.DuckDBConnection) primary).duplicate()) {
                while (!stop.get() && flushMs > 0) {
                    Thread.sleep(flushMs);
                    try { exec(f, "CALL ducklake_flush_inlined_data('lake')"); flushes.incrementAndGet(); }
                    catch (SQLException e) { System.out.println("flush: " + e.getMessage().split("\n")[0]); }
                }
            } catch (Exception e) { e.printStackTrace(); }
        });
        flusher.start();
        Connection[] writers = new Connection[4];
        for (int i = 0; i < 4; i++) writers[i] = ((org.duckdb.DuckDBConnection) memberDb).duplicate();
        Connection committer = committerOn.equals("member") ? ((org.duckdb.DuckDBConnection) memberDb).duplicate()
                : ((org.duckdb.DuckDBConnection) primary).duplicate();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        Random rnd = new Random(42);
        int failures = 0, lost = 0;
        for (int r = 0; r < rounds; r++) {
            String t = "t" + r;
            exec(committer, "CREATE TABLE lake.main." + t + " (id BIGINT, w INTEGER, note VARCHAR)");
            exec(committer, "CREATE TABLE lake.stg.state_" + t + " (staging VARCHAR, n BIGINT)");
            long[] expected = new long[4];
            List<Future<?>> fs = new ArrayList<>();
            for (int w = 0; w < 4; w++) {
                final int ww = w; final long big = 1000 + rnd.nextInt(4000); final int tail = 1 + rnd.nextInt(8);
                expected[w] = big + tail;
                fs.add(pool.submit(() -> {
                    String st = "lake.stg.s_" + t + "_" + ww;
                    exec(writers[ww], "CREATE TABLE " + st + " AS SELECT * FROM lake.main." + t + " LIMIT 0");
                    exec(writers[ww], "INSERT INTO " + st + " SELECT range, " + ww + ", 'x' || range FROM range(" + big + ")");
                    exec(writers[ww], "INSERT INTO " + st + " SELECT range, " + ww + ", 'tail' FROM range(" + big + ", " + (big + tail) + ")");
                    return null;
                }));
            }
            for (Future<?> f : fs) f.get();
            long want = Arrays.stream(expected).sum();
            String error = null;
            try {
                committer.setAutoCommit(false);
                try (Statement s = committer.createStatement()) {
                    long got = 0;
                    for (int w = 0; w < 4; w++) {
                        long n = s.executeLargeUpdate("INSERT INTO lake.main." + t + " BY NAME SELECT * FROM lake.stg.s_" + t + "_" + w);
                        if (n != expected[w]) {
                            error = "staging " + w + " gave " + n + " rows, expected " + expected[w];
                            String st = "s_" + t + "_" + w;
                            String id = q(pdup, "SELECT table_id FROM __ducklake_metadata_lake.ducklake_table WHERE table_name = '" + st + "' AND end_snapshot IS NULL").replace("; ", "");
                            System.out.println("  " + st + " table_id " + id
                                    + "\n    same tx count(id): " + q(committer, "SELECT count(id) FROM lake.stg." + st)
                                    + "\n    fresh member     : " + q(((org.duckdb.DuckDBConnection) memberDb).duplicate(), "SELECT count(id) FROM lake.stg." + st)
                                    + "\n    fresh primary    : " + q(((org.duckdb.DuckDBConnection) primary).duplicate(), "SELECT count(id) FROM lake.stg." + st)
                                    + "\n    table rows       : " + q(pdup, "SELECT table_id, begin_snapshot, end_snapshot FROM __ducklake_metadata_lake.ducklake_table WHERE table_id = " + id)
                                    + "\n    inlined tables   : " + q(pdup, "SELECT * FROM __ducklake_metadata_lake.ducklake_inlined_data_tables WHERE table_id = " + id)
                                    + "\n    schema versions  : " + q(pdup, "SELECT * FROM __ducklake_metadata_lake.ducklake_schema_versions WHERE table_id = " + id)
                                    + "\n    data files       : " + q(pdup, "SELECT data_file_id, begin_snapshot, record_count FROM __ducklake_metadata_lake.ducklake_data_file WHERE table_id = " + id)
                                    + "\n    count(w)/count(note)/count(*) of SELECT *: " + q(committer, "SELECT count(w), count(note), (SELECT count(*) FROM (SELECT * FROM lake.stg." + st + ")) FROM lake.stg." + st)
                                    + "\n    tail rows via SELECT *: " + q(committer, "SELECT count(*) FROM (SELECT * FROM lake.stg." + st + ") WHERE note = 'tail'")
                                    + "\n    tail rows via id,w   : " + q(committer, "SELECT count(*) FROM (SELECT id, w FROM lake.stg." + st + ") WHERE w >= 0 AND id >= 0")
                                    + "\n    fresh SELECT *       : " + q(((org.duckdb.DuckDBConnection) memberDb).duplicate(), "SELECT count(*) FROM (SELECT * FROM lake.stg." + st + ") WHERE note = 'tail'")
                                    + "\n    fresh primary SELECT*: " + q(((org.duckdb.DuckDBConnection) primary).duplicate(), "SELECT count(*) FROM (SELECT * FROM lake.stg." + st + ") WHERE note = 'tail'")
                                    + "\n    probe versions   : " + probe(pdup, id)
                                    + "\n    X fresh primary, metadata table : " + crossProbe(((org.duckdb.DuckDBConnection) primary).duplicate(), id, st)
                                    + "\n    X old pdup, user table scan     : " + q(pdup, "SELECT count(*) FROM lake.stg." + st + " WHERE note = 'tail'")
                                    + "\n    X new DuckDB db, same lake      : " + newDb(dir, st)
                                    + "\n    committer snap   : " + q(committer, "SELECT id FROM lake.current_snapshot()"));
                            throw new SQLException("mismatch");
                        }
                        got += n;
                    }
                    s.execute("INSERT INTO lake.stg.state_" + t + " VALUES ('a', 1), ('b', 2), ('c', 3), ('d', 4)");
                    for (int w = 0; w < 4; w++) s.execute("DROP TABLE lake.stg.s_" + t + "_" + w);
                }
                committer.commit();
            } catch (SQLException e) {
                if (error == null) error = "commit failed: " + e.getMessage().split("\n")[0];
                try { committer.rollback(); } catch (SQLException ignored) {}
            } finally { try { committer.setAutoCommit(true); } catch (SQLException ignored) {} }
            long have = one(pdup, "SELECT count(*) FROM lake.main." + t);
            if (error != null || (have != want && have != 0)) {
                failures++;
                System.out.printf("round %d: %s; target has %d, expected %d%n", r, error, have, want);
            }
            if (have != want && have != 0) lost++;
        }
        stop.set(true); flusher.join();
        System.out.printf("rounds=%d committer=%s flushes=%d failures=%d lostRounds=%d%n", rounds, committerOn, flushes.get(), failures, lost);
        System.exit(0);
    }
}
