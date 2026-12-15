import java.sql.*; import java.util.concurrent.*;
public class P1 {
  static String url;
  static void x(Connection c, String s) throws SQLException { try (Statement st = c.createStatement()) { st.execute(s); } }
  static String conc(int n, java.util.function.IntFunction<String[]> sqls) throws Exception {
    ExecutorService ex = Executors.newFixedThreadPool(n, r -> { Thread t = new Thread(r); t.setDaemon(true); return t; }); CyclicBarrier b = new CyclicBarrier(n); Future<String>[] fs = new Future[n];
    for (int i = 0; i < n; i++) { int k = i; fs[i] = ex.submit(() -> { try (Connection c = DriverManager.getConnection(url, "main", "")) {
      c.setAutoCommit(false); for (String s : sqls.apply(k)) x(c, s); b.await(10, TimeUnit.SECONDS); c.commit(); return "ok"; }
      catch (Exception e) { String m = String.valueOf(e.getMessage()).split("\n")[0]; return "ERR(" + m.substring(0, Math.min(90, m.length())) + ")"; } }); }
    StringBuilder r = new StringBuilder(); for (Future<String> f : fs) r.append(f.get()).append(' '); ex.shutdown(); return r.toString();
  }
  public static void main(String[] a) throws Exception {
    Class.forName("org.slackerdb.jdbc.Driver"); url = a[0];
    try (Connection c = DriverManager.getConnection(url, "main", "")) {
      x(c, "DROP TABLE IF EXISTS w"); x(c, "CREATE TABLE w (id BIGINT, v VARCHAR)"); x(c, "INSERT INTO w SELECT range, 'init' FROM range(4000)"); }
    System.out.println("disjoint DELETE+INSERT x4 : " + conc(4, i -> new String[]{
      "DELETE FROM w WHERE id >= " + i*1000 + " AND id < " + (i*1000+100),
      "INSERT INTO w SELECT range+" + i*1000 + ", 'u" + i + "' FROM range(100)"}));
    System.out.println("disjoint UPDATE x4        : " + conc(4, i -> new String[]{"UPDATE w SET v='z' WHERE id >= " + (i*1000+500) + " AND id < " + (i*1000+600)}));
    System.out.println("same-key UPDATE x2        : " + conc(2, i -> new String[]{"UPDATE w SET v='s" + i + "' WHERE id < 10"}));
    System.out.println("append + disjoint DELETE  : " + conc(2, i -> i == 0 ? new String[]{"INSERT INTO w SELECT range+9000,'a' FROM range(10)"} : new String[]{"DELETE FROM w WHERE id = 3999"}));
  }
}
