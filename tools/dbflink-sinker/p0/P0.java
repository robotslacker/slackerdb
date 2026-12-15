import java.io.StringReader;
import java.sql.*;
import java.util.concurrent.*;
import org.slackerdb.jdbc.copy.CopyManager;
import org.slackerdb.jdbc.core.BaseConnection;

/** P0 checks for dbflink-sinker. Args: url  withPk(true|false) */
public class P0 {
    static String url;
    static Connection conn() throws SQLException { return DriverManager.getConnection(url, "main", ""); }
    static void run(String name, Callable<Object> c) {
        try { Object r = c.call(); System.out.println("[OK]   " + name + (r == null ? "" : " -> " + r)); }
        catch (Throwable e) { System.out.println("[FAIL] " + name + " -> " + e.getClass().getSimpleName() + ": " + e.getMessage().split("\n")[0]); }
    }
    static Object q(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) { rs.next(); return rs.getObject(1); }
    }
    static void x(Connection c, String sql) throws SQLException { try (Statement s = c.createStatement()) { s.execute(sql); } }

    public static void main(String[] a) throws Exception {
        Class.forName("org.slackerdb.jdbc.Driver");
        url = a[0];
        boolean pk = Boolean.parseBoolean(a[1]);
        try (Connection c = conn()) {
            for (String t : new String[]{"t", "stg", "sink_state", "u"}) x(c, "DROP TABLE IF EXISTS " + t);
            x(c, "CREATE TABLE t (id BIGINT, name VARCHAR, ts TIMESTAMP)");
            x(c, "CREATE TABLE stg (id BIGINT, name VARCHAR, ts TIMESTAMP)");
            x(c, "CREATE TABLE sink_state (job_id VARCHAR, subtask INT, checkpoint_id BIGINT)");
            x(c, pk ? "CREATE TABLE u (id BIGINT PRIMARY KEY, v VARCHAR)" : "CREATE TABLE u (id BIGINT, v VARCHAR)");

            run("COPY csv into staging", () -> new CopyManager((BaseConnection) c)
                    .copyIn("COPY stg FROM STDIN WITH (FORMAT csv)", new StringReader("1,a,2026-01-01 00:00:00\n2,b,2026-01-01 00:00:01\n")));
            run("COPY csv inside explicit txn + commit", () -> {
                c.setAutoCommit(false);
                long n = new CopyManager((BaseConnection) c).copyIn("COPY stg FROM STDIN WITH (FORMAT csv)", new StringReader("3,c,2026-01-01 00:00:02\n"));
                c.commit(); c.setAutoCommit(true); return n + " rows, stg=" + q(c, "SELECT count(*) FROM stg");
            });
            run("commit txn: INSERT..SELECT + state row + DROP staging", () -> {
                c.setAutoCommit(false);
                x(c, "INSERT INTO t SELECT * FROM stg");
                x(c, "INSERT INTO sink_state VALUES ('job1', 0, 7)");
                x(c, "DROP TABLE stg");
                c.commit(); c.setAutoCommit(true);
                return "t=" + q(c, "SELECT count(*) FROM t") + " state=" + q(c, "SELECT count(*) FROM sink_state");
            });
            run("rollback undoes INSERT + DROP", () -> {
                x(c, "CREATE TABLE stg2 AS SELECT * FROM t");
                c.setAutoCommit(false);
                x(c, "INSERT INTO t SELECT * FROM stg2");
                x(c, "DROP TABLE stg2");
                c.rollback(); c.setAutoCommit(true);
                Object n = q(c, "SELECT count(*) FROM stg2"); x(c, "DROP TABLE stg2");
                return "t=" + q(c, "SELECT count(*) FROM t") + " stg2 still has " + n;
            });
            run("MERGE INTO upsert+delete (no PK needed)", () -> {
                x(c, "INSERT INTO u VALUES (1,'old'),(2,'old')");
                x(c, "CREATE TEMP TABLE ch AS SELECT * FROM (VALUES (1,'new',false),(2,NULL,true),(3,'ins',false)) v(id,v,del)");
                x(c, "MERGE INTO u USING ch ON u.id = ch.id " +
                     "WHEN MATCHED AND ch.del THEN DELETE " +
                     "WHEN MATCHED THEN UPDATE SET v = ch.v " +
                     "WHEN NOT MATCHED AND NOT ch.del THEN INSERT VALUES (ch.id, ch.v)");
                x(c, "DROP TABLE ch");
                return q(c, "SELECT string_agg(id||'='||v, ',' ORDER BY id) FROM u");
            });
            if (pk) run("INSERT ON CONFLICT DO UPDATE", () -> {
                x(c, "INSERT INTO u VALUES (1,'oc') ON CONFLICT (id) DO UPDATE SET v = EXCLUDED.v");
                return q(c, "SELECT v FROM u WHERE id=1");
            });
        }
        // concurrency: 4 writers append to same table, each in its own txn, commit together
        run("4 concurrent append txns into same table", () -> concurrent(i -> "INSERT INTO t SELECT range+" + (i * 1000) + ", 'c', now() FROM range(1000)"));
        run("4 concurrent MERGE on disjoint keys into same table", () -> concurrent(i ->
                "MERGE INTO u USING (SELECT range+" + (100 + i * 1000) + " AS id, 'm' AS v FROM range(100)) s ON u.id=s.id " +
                "WHEN MATCHED THEN UPDATE SET v=s.v WHEN NOT MATCHED THEN INSERT VALUES (s.id, s.v)"));
        run("4 concurrent UPDATE on disjoint existing keys", () -> concurrent(i ->
                "UPDATE u SET v='x" + i + "' WHERE id >= " + (100 + i * 1000) + " AND id < " + (200 + i * 1000)));
        try (Connection c = conn()) { System.out.println("final t=" + q(c, "SELECT count(*) FROM t") + " u=" + q(c, "SELECT count(*) FROM u")); }
    }

    interface Sql { String of(int i); }
    static Object concurrent(Sql sql) throws Exception {
        ExecutorService ex = Executors.newFixedThreadPool(4);
        CyclicBarrier beforeCommit = new CyclicBarrier(4);
        StringBuilder res = new StringBuilder();
        Future<?>[] fs = new Future<?>[4];
        for (int i = 0; i < 4; i++) { int k = i; fs[i] = ex.submit(() -> {
            try (Connection c = conn()) {
                c.setAutoCommit(false); x(c, sql.of(k)); beforeCommit.await(10, TimeUnit.SECONDS); c.commit(); return "ok";
            } catch (Exception e) { return "ERR(" + e.getMessage().split("\n")[0] + ")"; }
        }); }
        for (Future<?> f : fs) res.append(f.get()).append(' ');
        ex.shutdown();
        return res.toString().trim();
    }
}
