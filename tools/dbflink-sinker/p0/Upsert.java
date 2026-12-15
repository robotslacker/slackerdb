import java.sql.*;
public class Upsert {
  static void x(Statement s, String q) throws SQLException { s.execute(q); }
  static void run(Connection c, String name, String... sqls) {
    try (Statement s = c.createStatement()) {
      c.setAutoCommit(false); for (String q : sqls) x(s, q); c.commit(); c.setAutoCommit(true);
      System.out.println("[OK]   " + name);
    } catch (Exception e) { try { c.rollback(); c.setAutoCommit(true);} catch (Exception ig) {}
      System.out.println("[FAIL] " + name + " -> " + String.valueOf(e.getMessage()).split("\n")[0]); }
  }
  static String q(Connection c, String sql) throws SQLException { try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) { r.next(); return r.getString(1); } }
  public static void main(String[] a) throws Exception {
    Class.forName("org.slackerdb.jdbc.Driver");
    boolean pk = Boolean.parseBoolean(a[1]);
    try (Connection c = DriverManager.getConnection(a[0], "main", ""); Statement s = c.createStatement()) {
      for (String t : new String[]{"tgt","s1","s2"}) s.execute("DROP TABLE IF EXISTS " + t);
      s.execute(pk ? "CREATE TABLE tgt (k1 BIGINT, k2 VARCHAR, v VARCHAR, PRIMARY KEY (k1, k2))" : "CREATE TABLE tgt (k1 BIGINT, k2 VARCHAR, v VARCHAR)");
      s.execute("INSERT INTO tgt VALUES (1,'a','old1'),(2,'a','old2'),(3,'a','old3')");
      s.execute("CREATE TABLE s1 AS SELECT k1, k2, v, 0::BIGINT AS __dbflink_seq, false AS __dbflink_del FROM tgt LIMIT 0");
      s.execute("CREATE TABLE s2 AS SELECT * FROM s1 LIMIT 0");
      // s1: key 1 updated twice (last wins), key 2 deleted; s2: key 4 inserted then deleted, key 5 inserted
      s.execute("INSERT INTO s1 VALUES (1,'a','new1a',1,false),(1,'a','new1b',2,false),(2,'a',NULL,3,true)");
      s.execute("INSERT INTO s2 VALUES (4,'a','x',1,false),(4,'a',NULL,2,true),(5,'a','new5',3,false)");
      String chg = "(SELECT * FROM s1 UNION ALL SELECT * FROM s2)";
      run(c, "DELETE USING + INSERT latest (same txn, same keys)",
        "DELETE FROM tgt USING (SELECT DISTINCT k1, k2 FROM " + chg + ") c WHERE tgt.k1 = c.k1 AND tgt.k2 = c.k2",
        "INSERT INTO tgt BY NAME SELECT * EXCLUDE (__dbflink_seq, __dbflink_del) FROM " + chg
          + " QUALIFY row_number() OVER (PARTITION BY k1, k2 ORDER BY __dbflink_seq DESC) = 1 AND NOT __dbflink_del");
      System.out.println("  result => " + q(c, "SELECT string_agg(k1||'='||v, ',' ORDER BY k1) FROM tgt"));
      run(c, "QUALIFY with NOT filter combined",
        "SELECT * FROM " + chg + " QUALIFY row_number() OVER (PARTITION BY k1, k2 ORDER BY __dbflink_seq DESC) = 1 AND NOT __dbflink_del");
      run(c, "TEMP table + DuckLake/main write in one txn",
        "CREATE TEMP TABLE tmpchg AS SELECT * FROM " + chg, "DELETE FROM tgt WHERE k1 = 5", "INSERT INTO tgt SELECT k1,k2,v FROM tmpchg WHERE k1 = 5 AND NOT __dbflink_del", "DROP TABLE tmpchg");
      System.out.println("  after temp => " + q(c, "SELECT string_agg(k1||'='||v, ',' ORDER BY k1) FROM tgt"));
      if (pk) run(c, "INSERT OR REPLACE after DELETE in txn",
        "DELETE FROM tgt WHERE k1 = 1", "INSERT OR REPLACE INTO tgt VALUES (1,'a','r1')");
    }
  }
}
