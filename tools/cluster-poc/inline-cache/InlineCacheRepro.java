import java.nio.file.*;
import java.sql.*;
import java.util.*;

/**
 * Deterministic repro of the DuckLake schema cache poisoning (docs/DUCKLAKE-INLINE-CACHE-BUG.md), one connection,
 * no concurrency. Phase {@code write} builds the lake; each read phase runs in a fresh process so the cache is empty.
 *
 * <pre>
 * java -cp duckdb_jdbc-2.0.1.0.jar InlineCacheRepro.java DIR duckdb|moraine write
 * java -cp ... InlineCacheRepro.java DIR duckdb|moraine b@4      # correct: [0, 1, 2]
 * java -cp ... InlineCacheRepro.java DIR duckdb|moraine a,b@4    # bug: Table with name b does not exist at version 4!
 * </pre>
 * A step is {@code table} or {@code table@snapshot} (read AT (VERSION => snapshot)).
 */
public class InlineCacheRepro {
    static String EXT = System.getenv().getOrDefault("MORAINE_EXT",
            System.getProperty("user.home") + "/work/moraine/build/release/extension/moraine/moraine.duckdb_extension");
    static String q(Connection c, String sql) {
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            StringBuilder b = new StringBuilder();
            int n = r.getMetaData().getColumnCount();
            while (r.next()) { for (int i = 1; i <= n; i++) b.append(i > 1 ? "|" : "").append(r.getString(i)); b.append("; "); }
            return b.toString();
        } catch (SQLException e) { return "ERROR " + e.getMessage().split("\n")[0]; }
    }
    static void exec(Connection c, String sql) throws SQLException { try (Statement s = c.createStatement()) { s.execute(sql); } }
    public static void main(String[] a) throws Exception {
        Path dir = Paths.get(a[0]);
        String kind = a[1], phase = a[2];
        Properties p = new Properties(); p.setProperty("allow_unsigned_extensions", "true");
        Connection c = DriverManager.getConnection("jdbc:duckdb:", p);
        exec(c, "LOAD '" + EXT + "'");
        String meta = kind.equals("moraine") ? "moraine:" + dir.resolve("meta") : dir.resolve("meta.ducklake").toString();
        if (phase.equals("write")) {
            Files.createDirectories(dir.resolve("data"));
            exec(c, "ATTACH 'ducklake:" + meta + "' AS lake (DATA_PATH '" + dir.resolve("data") + "/', DATA_INLINING_ROW_LIMIT 0)");
            exec(c, "CREATE TABLE lake.a (id BIGINT)");
            exec(c, "CREATE TABLE lake.b (id BIGINT)");
            exec(c, "INSERT INTO lake.b SELECT range FROM range(3)");
            exec(c, "CALL lake.set_option('data_inlining_row_limit', 100)");
            exec(c, "INSERT INTO lake.a VALUES (1), (2)");
            exec(c, "CREATE TABLE lake.d (id BIGINT)");
            System.out.println(kind + " written: snapshots " + q(c, "SELECT snapshot_id, schema_version, changes FROM ducklake_snapshots('lake') ORDER BY 1"));
            System.out.println("  inlined tables  " + q(c, "SELECT * FROM __ducklake_metadata_lake.ducklake_inlined_data_tables ORDER BY 1"));
            System.out.println("  schema versions " + q(c, "SELECT * FROM __ducklake_metadata_lake.ducklake_schema_versions ORDER BY 1"));
        } else {
            exec(c, "ATTACH 'ducklake:" + meta + "' AS lake (DATA_PATH '" + dir.resolve("data") + "/')");
            System.out.print("  fresh process:");
            for (String step : phase.split(",")) {
                String[] tv = step.split("@");
                String sql = "SELECT list(id ORDER BY id) FROM lake." + tv[0] + (tv.length > 1 ? " AT (VERSION => " + tv[1] + ")" : "");
                System.out.print("  " + step + " -> " + q(c, sql));
            }
            System.out.println();
        }
        System.exit(0);
    }
}
