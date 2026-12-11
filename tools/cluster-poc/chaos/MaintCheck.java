import java.sql.*;

/**
 * 维护检查（第五轮 E 轮）：查快照数与 moraine 维护记录，跑 E 期间由 run-rounds.sh 调用。
 *
 * <p>用法：{@code java -cp "$CP" MaintCheck.java}；环境变量 PG_BASE（默认 15432）与 ChaosRunner 相同，
 * MAINT_RETRY_SECONDS（默认 240，比最后一次检查到混沌结束的 5 分钟短）是重试的总时长。</p>
 *
 * <p>检查直接连挂载着湖本身的节点：REST 模式下只有主节点的 {@code lake} 不是 {@code rest:} 挂载，
 * 在那里列快照是本地读，不经成员的 REST 中继（经中继列十几万个快照要几十秒）；转发模式下每个节点都转发到主节点，
 * 第一个能连上的就行。找不到这样的节点时（例如正在换主）退回多主机串。</p>
 *
 * <p>E 轮一直在注入换主，检查的连接会被断开（第五轮 Linux 复跑的两次检查都是这样失败的）。
 * 任何一步失败就等 5 秒从头再查，直到成功或超过重试时长；每次失败都记一行，成功后才输出结果。</p>
 */
public class MaintCheck {
    static final String OPTS = "connectTimeout=2&socketTimeout=120&loginTimeout=15";

    public static void main(String[] args) throws Exception {
        int base = Integer.parseInt(System.getenv().getOrDefault("PG_BASE", "15432"));
        long retryMs = Long.parseLong(System.getenv().getOrDefault("MAINT_RETRY_SECONDS", "240")) * 1000;
        long deadline = System.currentTimeMillis() + retryMs;
        for (int attempt = 1; ; attempt++) {
            String url = lakeNode(base);
            try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
                StringBuilder out = new StringBuilder();
                out.append("-- attempt ").append(attempt).append(" via ").append(url).append("\n\n");
                print(out, s, "SELECT count(*) AS snapshots, min(snapshot_id) AS min_id, max(snapshot_id) AS max_id, "
                        + "min(snapshot_time) AS oldest, max(snapshot_time) AS newest FROM ducklake_snapshots('lake')");
                print(out, s, "SELECT step, status, count(*) AS runs, max(started_at) AS last FROM moraine_maintenance_status('lake') "
                        + "GROUP BY ALL ORDER BY step, status");
                print(out, s, "SELECT started_at, step, left(detail, 200) AS detail FROM moraine_maintenance_status('lake') "
                        + "WHERE step = 'expire_snapshots' AND status = 'ran' ORDER BY started_at DESC LIMIT 3");
                print(out, s, "SELECT started_at, step, status, left(detail, 200) AS detail FROM moraine_maintenance_status('lake') "
                        + "WHERE status NOT IN ('ran', 'skipped') ORDER BY started_at DESC LIMIT 10");
                System.out.print(out);
                return;
            } catch (SQLException e) {
                String message = String.valueOf(e.getMessage()).lines().findFirst().orElse("");
                System.out.println("-- attempt " + attempt + " via " + url + " failed: " + message);
                if (System.currentTimeMillis() + 5_000 > deadline) {
                    System.out.println("-- gave up after " + retryMs / 1000 + " s");
                    System.exit(1);
                }
                Thread.sleep(5_000);
            }
        }
    }

    /** 第一个 {@code lake} 不是 REST 挂载的节点；都不是（或都连不上）时用多主机串。 */
    static String lakeNode(int base) {
        for (int i = 0; i < 3; i++) {
            String url = "jdbc:postgresql://127.0.0.1:" + (base + i) + "/lake?" + OPTS;
            try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement();
                 ResultSet r = s.executeQuery("SELECT path FROM duckdb_databases() WHERE database_name = 'lake'")) {
                if (r.next() && r.getString(1) != null && !r.getString(1).startsWith("rest:")) {
                    return url;
                }
            } catch (SQLException e) {
                // 这个节点正在重启或换主，试下一个
            }
        }
        return "jdbc:postgresql://127.0.0.1:" + base + ",127.0.0.1:" + (base + 1) + ",127.0.0.1:" + (base + 2)
                + "/lake?" + OPTS;
    }

    private static void print(StringBuilder out, Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            int n = r.getMetaData().getColumnCount();
            for (int i = 1; i <= n; i++) {
                out.append(i > 1 ? "|" : "").append(r.getMetaData().getColumnLabel(i));
            }
            out.append("\n");
            while (r.next()) {
                for (int i = 1; i <= n; i++) {
                    out.append(i > 1 ? "|" : "").append(r.getString(i));
                }
                out.append("\n");
            }
            out.append("\n");
        }
    }
}
