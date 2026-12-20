import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

/**
 * Prepares the target table of a dbflink-sinker cluster test and verifies it after the job.
 *
 * <pre>
 * java -cp slackerdb-dbflink-sinker-&lt;ver&gt;.jar:cluster-test.jar ClusterCheck prepare --url ... --mode append --table t1 --sink-id t1
 * java -cp slackerdb-dbflink-sinker-&lt;ver&gt;.jar:cluster-test.jar ClusterCheck verify  --url ... --mode append --table t1 --sink-id t1 --rows 20000000
 * java -cp slackerdb-dbflink-sinker-&lt;ver&gt;.jar:cluster-test.jar ClusterCheck sql     --url ... "SELECT 1"
 * </pre>
 *
 * Modes: {@code append} and {@code sql-append} write the rows {@link #row(long)} of ids 1..rows;
 * {@code upsert} writes, per key k = id % keys, the count and the sum of the ids; {@code ds-upsert}
 * the same, except that keys whose count is a multiple of 7 are deleted. Exit code 0 when
 * every check passes, 1 otherwise.
 */
public class ClusterCheck {
    static final String SCHEMA = "ct";
    static final String APPEND_DDL = "(id BIGINT, user_id BIGINT, name VARCHAR, amount DECIMAL(18,2), "
            + "qty INTEGER, ts TIMESTAMP, flag BOOLEAN, note VARCHAR)";
    static final String UPSERT_DDL = "(k BIGINT, cnt BIGINT, total BIGINT)";
    static final String[] APPEND_COLUMNS = {"id", "user_id", "name", "amount", "qty", "ts", "flag", "note"};
    static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 1, 0, 0);
    static final String NOTE_HEAD = "note for row number ";
    static final String NOTE_TAIL = " of the bench";

    /** The row the append modes write for id {@code i}; keep in step with ClusterJob's SQL. */
    public static Object[] row(long i) {
        return new Object[]{i, i % 100_000, "user-" + (i % 100_000), BigDecimal.valueOf(i % 1_000_000, 2),
                (int) (i % 1000), T0.plusSeconds(i), (i & 1) == 0, NOTE_HEAD + i + NOTE_TAIL};
    }

    public static void main(String[] a) throws Exception {
        if (a.length == 0) {
            usage();
        }
        if (a[0].equals("sql")) {
            sql(a);
            return;
        }
        Map<String, String> o = options(a, 1);
        String url = need(o, "url");
        String mode = need(o, "mode");
        String table = SCHEMA + "." + need(o, "table");
        String sinkId = need(o, "sink-id");
        if (!a[0].equals("prepare") && !a[0].equals("verify")) {
            usage();
        }
        Class.forName("org.slackerdb.jdbc.Driver");
        // prepare (drop + create) and verify (read only) can both be run again from the start, so a
        // cluster that is failing over is waited out instead of failing the case: up to --wait seconds.
        long deadline = System.nanoTime() + Long.parseLong(o.getOrDefault("wait", "300")) * 1_000_000_000L;
        for (int attempt = 1; ; attempt++) {
            try (Connection c = DriverManager.getConnection(url, o.getOrDefault("user", "main"),
                    o.getOrDefault("password", ""))) {
                if (a[0].equals("prepare")) {
                    prepare(c, mode, table, sinkId);
                    return;
                }
                long rows = Long.parseLong(need(o, "rows"));
                boolean upsert = mode.endsWith("upsert");
                boolean ok = upsert
                        ? verifyUpsert(c, table, rows, Long.parseLong(need(o, "keys")), mode.equals("ds-upsert"))
                        : verifyAppend(c, table, rows);
                ok &= verifySinkState(c, sinkId, upsert ? -1 : rows);
                System.out.println(ok ? "RESULT PASS" : "RESULT FAIL");
                System.exit(ok ? 0 : 1);
            } catch (SQLException e) {
                if (!org.slackerdb.dbflink.sinker.internal.SqlErrors.isRetryable(e)
                        && !String.valueOf(e.getMessage()).contains("not reachable now")
                        && !String.valueOf(e.getMessage()).contains("retry shortly")
                        || System.nanoTime() > deadline) {
                    throw e;
                }
                System.out.println("  retry  attempt " + attempt + " failed (" + e.getSQLState() + "), retrying in 5 s: "
                        + String.valueOf(e.getMessage()).split("\n")[0]);
                Thread.sleep(5000);
            }
        }
    }

    /** {@code sql --url U [--user u] [--password p] "SELECT ..." ...}: prints every row of each statement. */
    static void sql(String[] a) throws Exception {
        Map<String, String> o = new HashMap<>();
        java.util.List<String> statements = new java.util.ArrayList<>();
        for (int i = 1; i < a.length; i++) {
            if (a[i].startsWith("--") && i + 1 < a.length) {
                o.put(a[i].substring(2), a[++i]);
            } else {
                statements.add(a[i]);
            }
        }
        Class.forName("org.slackerdb.jdbc.Driver");
        try (Connection c = DriverManager.getConnection(need(o, "url"), o.getOrDefault("user", "main"),
                o.getOrDefault("password", ""))) {
            for (String q : statements) {
                System.out.println("> " + q);
                try (Statement s = c.createStatement()) {
                    if (!s.execute(q)) {
                        System.out.println("ok, " + s.getUpdateCount() + " row(s)");
                        continue;
                    }
                    try (ResultSet r = s.getResultSet()) {
                        int n = r.getMetaData().getColumnCount();
                        StringBuilder h = new StringBuilder();
                        for (int j = 1; j <= n; j++) {
                            h.append(j > 1 ? " | " : "").append(r.getMetaData().getColumnLabel(j));
                        }
                        System.out.println(h);
                        while (r.next()) {
                            StringBuilder b = new StringBuilder();
                            for (int j = 1; j <= n; j++) {
                                b.append(j > 1 ? " | " : "").append(r.getString(j));
                            }
                            System.out.println(b);
                        }
                    }
                }
            }
        }
    }

    static void prepare(Connection c, String mode, String table, String sinkId) throws SQLException {
        exec(c, "CREATE SCHEMA IF NOT EXISTS " + SCHEMA);
        exec(c, "DROP TABLE IF EXISTS " + table);
        exec(c, "CREATE TABLE " + table + " " + (mode.endsWith("upsert") ? UPSERT_DDL : APPEND_DDL));
        // a fresh run must not see the commit records of an earlier run with the same sink.id
        exec(c, "DROP TABLE IF EXISTS \"__dbflink\".\"ckpt_" + sinkId + "\"");
        System.out.println("prepared " + table + " (" + mode + "), state of sink.id " + sinkId + " cleared");
    }

    static boolean verifyAppend(Connection c, String table, long n) throws SQLException {
        long users = 0, qty = 0, flags = 0, noteLength = 0, amountCents = 0;
        int fixed = NOTE_HEAD.length() + NOTE_TAIL.length();
        for (long i = 1; i <= n; i++) {
            users += i % 100_000;
            amountCents += i % 1_000_000;
            qty += i % 1000;
            flags += (i & 1) == 0 ? 1 : 0;
            noteLength += fixed + digits(i);
        }
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT count(*), count(DISTINCT id), "
                + "min(id), max(id), sum(user_id), sum(amount), sum(qty), count(*) FILTER (WHERE flag), "
                + "sum(length(note)), min(ts), max(ts), "
                + "count(*) FILTER (WHERE name <> 'user-' || user_id OR note <> '" + NOTE_HEAD + "' || id || '"
                + NOTE_TAIL + "' OR user_id <> id % 100000 OR qty <> id % 1000) FROM " + table)) {
            r.next();
            boolean ok = check("rows", n, r.getLong(1));
            ok &= check("distinct ids (duplicates if lower than rows)", n, r.getLong(2));
            ok &= check("min id", n == 0 ? 0 : 1, r.getLong(3));
            ok &= check("max id", n, r.getLong(4));
            ok &= check("sum(user_id)", BigDecimal.valueOf(users), r.getBigDecimal(5));
            ok &= check("sum(amount)", BigDecimal.valueOf(amountCents, 2), r.getBigDecimal(6));
            ok &= check("sum(qty)", BigDecimal.valueOf(qty), r.getBigDecimal(7));
            ok &= check("flag = true", flags, r.getLong(8));
            ok &= check("sum(length(note))", BigDecimal.valueOf(noteLength), r.getBigDecimal(9));
            if (n > 0) {
                ok &= check("min ts", T0.plusSeconds(1).toString(), r.getTimestamp(10).toLocalDateTime().toString());
                ok &= check("max ts", T0.plusSeconds(n).toString(), r.getTimestamp(11).toLocalDateTime().toString());
            }
            ok &= check("rows whose columns do not match their id", 0, r.getLong(12));
            return ok;
        }
    }

    /** @param deletes ds-upsert: a key whose count is a multiple of 7 must be gone */
    static boolean verifyUpsert(Connection c, String table, long n, long keys, boolean deletes) throws SQLException {
        int k = Math.toIntExact(keys);
        long[] cnt = new long[k];
        long[] total = new long[k];
        for (long i = 1; i <= n; i++) {
            int key = (int) (i % keys);
            cnt[key]++;
            total[key] += i;
        }
        long expectedRows = 0;
        for (long x : cnt) {
            expectedRows += x > 0 && !(deletes && x % 7 == 0) ? 1 : 0;
        }
        long rows = 0, bad = 0;
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(
                "SELECT k, count(*) OVER (PARTITION BY k), cnt, total FROM " + table + " ORDER BY k")) {
            while (r.next()) {
                rows++;
                long key = r.getLong(1);
                boolean good = key >= 0 && key < keys && r.getLong(2) == 1
                        && r.getLong(3) == cnt[(int) key] && r.getLong(4) == total[(int) key]
                        && !(deletes && cnt[(int) key] % 7 == 0);
                if (!good && bad++ < 5) {
                    System.out.println("  bad row: k=" + key + " copies=" + r.getLong(2) + " cnt=" + r.getLong(3)
                            + " total=" + r.getLong(4) + (key >= 0 && key < keys
                            ? " (expected cnt=" + cnt[(int) key] + " total=" + total[(int) key] + ")" : ""));
                }
            }
        }
        boolean ok = check(deletes ? "rows (one per key that is not deleted)" : "rows (one per key)", expectedRows,
                rows);
        ok &= check("rows with a wrong value or a duplicate key", 0, bad);
        return ok;
    }

    /** No staging table may be left once the job finished; append: every staged row committed once. */
    static boolean verifySinkState(Connection c, String sinkId, long appendRows) throws SQLException {
        boolean ok;
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT count(*) FROM "
                + "information_schema.tables WHERE table_schema = '__dbflink' AND starts_with(table_name, 'stg_"
                + sinkId + "__')")) {
            r.next();
            ok = check("staging tables left", 0, r.getLong(1));
        }
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery("SELECT count(*), "
                + "coalesce(sum(row_count), 0), count(DISTINCT label) FROM \"__dbflink\".\"ckpt_" + sinkId + "\"")) {
            r.next();
            System.out.println("  info: committed staging tables " + r.getLong(1) + ", checkpoints "
                    + r.getLong(3) + ", staged rows " + r.getLong(2));
            if (appendRows >= 0) {
                ok &= check("rows recorded in the state table", appendRows, r.getLong(2));
            }
        }
        return ok;
    }

    static boolean check(String what, long expected, long actual) {
        return check(what, (Object) expected, (Object) actual);
    }

    static boolean check(String what, Object expected, Object actual) {
        boolean ok = expected == null ? actual == null
                : expected instanceof BigDecimal && actual instanceof BigDecimal
                ? ((BigDecimal) expected).compareTo((BigDecimal) actual) == 0
                : expected.equals(actual);
        System.out.printf("  %-4s %-45s expected %s, got %s%n", ok ? "ok" : "FAIL", what, expected, actual);
        return ok;
    }

    static int digits(long i) {
        return Long.toString(i).length();
    }

    static void exec(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    static Map<String, String> options(String[] a, int from) {
        Map<String, String> o = new HashMap<>();
        for (int i = from; i < a.length; i++) {
            if (!a[i].startsWith("--") || i + 1 >= a.length) {
                throw new IllegalArgumentException("expected --name value, got " + a[i]);
            }
            o.put(a[i].substring(2), a[++i]);
        }
        return o;
    }

    static String need(Map<String, String> o, String name) {
        String v = o.get(name);
        if (v == null) {
            throw new IllegalArgumentException("missing --" + name);
        }
        return v;
    }

    static void usage() {
        System.err.println("ClusterCheck prepare|verify --url <jdbc:slackerdb://...> --mode append|sql-append|upsert|ds-upsert "
                + "--table <name> --sink-id <id> [--rows N] [--keys K] [--wait 300] [--user main] [--password '']\n"
                + "ClusterCheck sql --url <jdbc:slackerdb://...> \"<statement>\" ...");
        System.exit(2);
    }
}
