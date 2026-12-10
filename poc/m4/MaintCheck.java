import java.sql.*;

/**
 * 维护检查（第五轮 E 轮）：经任一节点（多主机串）查快照数与 moraine 维护记录，跑 E 期间由 run5.sh 调用。
 *
 * <p>用法：{@code java -cp "$CP" MaintCheck.java}；环境变量 PG_BASE（默认 15432）与 ChaosRunner 相同。</p>
 */
public class MaintCheck {
    public static void main(String[] args) throws Exception {
        int base = Integer.parseInt(System.getenv().getOrDefault("PG_BASE", "15432"));
        String url = "jdbc:postgresql://127.0.0.1:" + base + ",127.0.0.1:" + (base + 1) + ",127.0.0.1:" + (base + 2)
                + "/lake?connectTimeout=2&socketTimeout=60&loginTimeout=15";
        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            print(s, "SELECT count(*) AS snapshots, min(snapshot_id) AS min_id, max(snapshot_id) AS max_id, "
                    + "min(snapshot_time) AS oldest, max(snapshot_time) AS newest FROM ducklake_snapshots('lake')");
            print(s, "SELECT step, status, count(*) AS runs, max(started_at) AS last FROM moraine_maintenance_status('lake') "
                    + "GROUP BY ALL ORDER BY step, status");
            print(s, "SELECT started_at, step, left(detail, 200) AS detail FROM moraine_maintenance_status('lake') "
                    + "WHERE step = 'expire_snapshots' AND status = 'ran' ORDER BY started_at DESC LIMIT 3");
            print(s, "SELECT started_at, step, status, left(detail, 200) AS detail FROM moraine_maintenance_status('lake') "
                    + "WHERE status NOT IN ('ran', 'skipped') ORDER BY started_at DESC LIMIT 10");
        }
    }

    private static void print(Statement s, String sql) throws SQLException {
        try (ResultSet r = s.executeQuery(sql)) {
            int n = r.getMetaData().getColumnCount();
            StringBuilder head = new StringBuilder();
            for (int i = 1; i <= n; i++) {
                head.append(i > 1 ? "|" : "").append(r.getMetaData().getColumnLabel(i));
            }
            System.out.println(head);
            while (r.next()) {
                StringBuilder row = new StringBuilder();
                for (int i = 1; i <= n; i++) {
                    row.append(i > 1 ? "|" : "").append(r.getString(i));
                }
                System.out.println(row);
            }
            System.out.println();
        }
    }
}
