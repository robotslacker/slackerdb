import java.io.*; import java.sql.*; import java.util.concurrent.*;
import org.slackerdb.jdbc.copy.CopyManager; import org.slackerdb.jdbc.core.BaseConnection;
public class P2 {
  static String url;
  static Connection cn() throws SQLException { return DriverManager.getConnection(url, "main", ""); }
  static void x(Connection c, String s) throws SQLException { try (Statement st = c.createStatement()) { st.execute(s); } }
  static Object q(Connection c, String s) throws SQLException { try (Statement st = c.createStatement(); ResultSet r = st.executeQuery(s)) { r.next(); return r.getObject(1); } }
  static String m(Exception e) { String s = String.valueOf(e.getMessage()).split("\n")[0]; return e.getClass().getSimpleName() + ":" + s.substring(0, Math.min(100, s.length())); }
  // writer k: create own staging table for ckpt, COPY rows in, autocommit
  static String writer(int k, int ckpt) { try (Connection c = cn()) {
      String t = "stg_" + k + "_" + ckpt; x(c, "CREATE TABLE " + t + " (id BIGINT, name VARCHAR)");
      StringBuilder sb = new StringBuilder(); for (int i = 0; i < 1000; i++) sb.append(k * 100000 + ckpt * 1000 + i).append(",n\n");
      new CopyManager((BaseConnection) c).copyIn("COPY " + t + " FROM STDIN WITH (FORMAT csv)", new StringReader(sb.toString())); return "ok";
    } catch (Exception e) { return "ERR(" + m(e) + ")"; } }
  static String globalCommit(int ckpt, int n) { try (Connection c = cn()) {
      c.setAutoCommit(false); StringBuilder u = new StringBuilder();
      for (int k = 0; k < n; k++) u.append(k == 0 ? "" : " UNION ALL ").append("SELECT * FROM stg_" + k + "_" + ckpt);
      x(c, "INSERT INTO tgt " + u); x(c, "INSERT INTO ckpt_state VALUES ('j', " + ckpt + ")");
      for (int k = 0; k < n; k++) x(c, "DROP TABLE stg_" + k + "_" + ckpt);
      c.commit(); return "ok"; } catch (Exception e) { return "ERR(" + m(e) + ")"; } }
  public static void main(String[] a) throws Exception {
    Class.forName("org.slackerdb.jdbc.Driver"); url = a[0];
    try (Connection c = cn()) { x(c, "DROP TABLE IF EXISTS tgt"); x(c, "DROP TABLE IF EXISTS ckpt_state");
      x(c, "CREATE TABLE tgt (id BIGINT, name VARCHAR)"); x(c, "CREATE TABLE ckpt_state (job VARCHAR, ckpt BIGINT)");
      try { x(c, "CREATE TABLE b (id BIGINT, d DECIMAL(18,3), ts TIMESTAMP, s VARCHAR)");
        StringWriter w = new StringWriter(); // round-trip binary: export from a query, import binary
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        new CopyManager((BaseConnection) c).copyOut("COPY (SELECT 1::BIGINT, 1.5::DECIMAL(18,3), TIMESTAMP '2026-01-01 01:02:03', 'x') TO STDOUT (FORMAT binary)", bo);
        long n = new CopyManager((BaseConnection) c).copyIn("COPY b FROM STDIN (FORMAT binary)", new ByteArrayInputStream(bo.toByteArray()));
        System.out.println("binary COPY round-trip    : ok rows=" + n + " -> " + q(c, "SELECT id||'|'||d||'|'||ts||'|'||s FROM b"));
      } catch (Exception e) { System.out.println("binary COPY round-trip    : ERR(" + m(e) + ")"); } }
    ExecutorService ex = Executors.newFixedThreadPool(6, r -> { Thread t = new Thread(r); t.setDaemon(true); return t; });
    int N = 4;
    // ckpt 1: 4 writers concurrently create+fill their staging tables
    StringBuilder r1 = new StringBuilder(); Future<String>[] fs = new Future[N];
    for (int k = 0; k < N; k++) { int kk = k; fs[k] = ex.submit(() -> writer(kk, 1)); }
    for (Future<String> f : fs) r1.append(f.get()).append(' ');
    System.out.println("4x concurrent CREATE+COPY staging : " + r1);
    // global commit of ckpt 1 runs while writers build ckpt 2
    Future<String> gc = ex.submit(() -> globalCommit(1, N));
    StringBuilder r2 = new StringBuilder();
    for (int k = 0; k < N; k++) { int kk = k; fs[k] = ex.submit(() -> writer(kk, 2)); }
    for (Future<String> f : fs) r2.append(f.get()).append(' ');
    System.out.println("global commit ckpt1 (concurrent)  : " + gc.get());
    System.out.println("writers ckpt2 during that commit  : " + r2);
    System.out.println("global commit ckpt2               : " + globalCommit(2, N));
    try (Connection c = cn()) { System.out.println("tgt=" + q(c, "SELECT count(*) FROM tgt") + " (expect 8000) state=" + q(c, "SELECT string_agg(ckpt::VARCHAR, ',' ORDER BY ckpt) FROM ckpt_state")
        + " leftover stg=" + q(c, "SELECT count(*) FROM duckdb_tables() WHERE table_name LIKE 'stg_%'")); }
    // same-key update conflict
    try (Connection c1 = cn(); Connection c2 = cn()) { x(c1, "CREATE TABLE IF NOT EXISTS sk (id BIGINT, v VARCHAR)"); x(c1, "INSERT INTO sk VALUES (1,'a')");
      c1.setAutoCommit(false); c2.setAutoCommit(false); x(c1, "UPDATE sk SET v='1' WHERE id=1");
      String r; try { x(c2, "UPDATE sk SET v='2' WHERE id=1"); c1.commit(); c2.commit(); r = "both ok"; } catch (Exception e) { r = "ERR(" + m(e) + ")"; }
      System.out.println("same-key UPDATE x2                : " + r); }
    System.exit(0);
  }
}
