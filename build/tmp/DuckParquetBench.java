import java.sql.*;

public class DuckParquetBench {
    public static void main(String[] args) throws Exception {
        String url = "jdbc:duckdb:" + args[0];
        String parquet = args[1];
        int rows = 1_000_000;
        int prefill = 500_000;

        try (Connection c = DriverManager.getConnection(url); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE src(id BIGINT, v VARCHAR, n INTEGER)");
            s.execute("INSERT INTO src SELECT range, 'v' || range, range FROM range(" + rows + ")");
            long t0 = System.nanoTime();
            s.execute("COPY src TO '" + parquet.replace("\\", "/") + "' (FORMAT parquet)");
            report("write parquet", t0, rows);

            s.execute("CREATE TABLE t(id BIGINT PRIMARY KEY, v VARCHAR, n INTEGER)");
            s.execute("INSERT INTO t SELECT range, 'old', -range FROM range(" + prefill + ")");

            t0 = System.nanoTime();
            s.execute("INSERT INTO t SELECT * FROM read_parquet('" + parquet.replace("\\", "/") + "') " +
                    "ON CONFLICT (id) DO UPDATE SET v=EXCLUDED.v, n=EXCLUDED.n");
            report("read parquet + upsert", t0, rows);

            try (ResultSet rs = s.executeQuery("SELECT count(*), sum(n) FROM t")) {
                rs.next();
                System.out.println("rows=" + rs.getLong(1) + " sum=" + rs.getLong(2));
            }
        }
    }

    static void report(String label, long t0, int rows) {
        long ms = (System.nanoTime() - t0) / 1_000_000;
        System.out.printf("%-26s %6d ms  %10.0f rows/s%n", label, ms, rows * 1000.0 / ms);
    }
}
