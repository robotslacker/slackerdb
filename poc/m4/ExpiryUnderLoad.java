/*
 * 单进程复现：持续写入下 moraine 的快照过期一直提交冲突（2026-12-08，M4 轮次 E 中发现）。
 *
 * 先在本地湖里关着维护连续提交 <backlog> 次，造出积压的快照；再带维护重新挂载
 * （间隔 3 秒、过期早于 2 秒的快照），由一个连接以 <tps> 的速率持续提交，每 5 秒打印
 * 快照数、最小快照号和最近一次 expire_snapshots 的结果。
 *
 *   MORAINE_EXT=<moraine.duckdb_extension> java -cp <duckdb_jdbc-2.0.1.0.jar> ExpiryUnderLoad.java <tps> <seconds> <backlog>
 *
 * Mac 结果（积压 20000）：tps=1 时约 20 秒清完积压；tps=50 时每次都在第一批失败
 * （commit conflict: a concurrent commit moved the head on every attempt），积压只增不减。
 */
import java.sql.*; import java.nio.file.*; import java.util.concurrent.atomic.*;
public class ExpiryUnderLoad { public static void main(String[] a) throws Exception {
  int tps = Integer.parseInt(a[0]); int seconds = Integer.parseInt(a[1]);
  Path dir = Files.createTempDirectory("exp");
  java.util.Properties p = new java.util.Properties(); p.setProperty("allow_unsigned_extensions","true");
  Connection c = DriverManager.getConnection("jdbc:duckdb:", p);
  int backlog = Integer.parseInt(a[2]);
  try (Statement s = c.createStatement()) {
    s.execute("LOAD '" + System.getenv("MORAINE_EXT") + "'");
    s.execute("ATTACH 'ducklake:moraine:" + dir + "/catalog' AS pre (DATA_PATH '" + dir + "/data/')");
    s.execute("CREATE TABLE pre.t(i INT)");
    long b0 = System.nanoTime();
    for (int i = 0; i < backlog; i++) s.execute("INSERT INTO pre.t VALUES (1)");
    System.out.printf("backlog %d commits in %d ms%n", backlog, (System.nanoTime() - b0) / 1_000_000);
    s.execute("DETACH pre");
    Thread.sleep(3000);
    s.execute("ATTACH 'ducklake:moraine:" + dir + "/catalog' AS lake (DATA_PATH '" + dir + "/data/', " +
      "META_MAINTENANCE_INTERVAL INTERVAL '3 seconds', META_MAINTENANCE_KIND 'routine', " +
      "META_MAINTENANCE_EXPIRE_SNAPSHOTS_OLDER_THAN INTERVAL '2 seconds')");
  }
  AtomicBoolean stop = new AtomicBoolean(); AtomicLong commits = new AtomicLong();
  Thread w = new Thread(() -> { try (Connection wc = ((org.duckdb.DuckDBConnection) c).duplicate(); Statement s = wc.createStatement()) {
      long period = 1_000_000_000L / tps, next = System.nanoTime();
      while (!stop.get()) { s.execute("INSERT INTO lake.t VALUES (1)"); commits.incrementAndGet();
        next += period; long d = next - System.nanoTime(); if (d > 0) Thread.sleep(d / 1_000_000, (int) (d % 1_000_000)); }
    } catch (Exception e) { e.printStackTrace(); } });
  w.start();
  for (int i = 0; i < seconds / 5; i++) { Thread.sleep(5000);
    try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(
        "SELECT (SELECT count(*) FROM ducklake_snapshots('lake')), (SELECT min(snapshot_id) FROM ducklake_snapshots('lake')), " +
        "(SELECT max(started_at)::VARCHAR || ' ' || string_agg(DISTINCT left(detail, 90), ' | ') FROM moraine_maintenance_status('lake') WHERE step='expire_snapshots' AND started_at=(SELECT max(started_at) FROM moraine_maintenance_status('lake')))")) {
      r.next(); System.out.printf("t=%ds commits=%d snapshots=%d min_id=%s last_expire=%s%n", (i+1)*5, commits.get(), r.getLong(1), r.getString(2), r.getString(3)); } }
  stop.set(true); w.join(); c.close();
} }
