import java.sql.*;
import java.util.*;

/**
 * M3 端到端测试的客户端（在 M2 的基础上加了 latency）。
 *
 *   setup  <url>                    建表
 *   write  <url> <from> <seconds>   每 100 ms 自动提交插入一行，逐行记录结果：
 *                                   OK / FAIL（确定未写入）/ UNKNOWN（结果未知）
 *   verify <url> <log>              对账：OK 的行必须存在，FAIL 的行必须不存在
 *   probe  <url>                    连一次，打印成功或 SQLSTATE
 *   latency <url> <n>               一条连接上跑 n 次 SELECT 1，打印 p50 / p99 / max（微秒）
 */
public class ClusterWriter {
    public static void main(String[] a) throws Exception {
        switch (a[0]) {
            case "setup" -> {
                try (Connection c = DriverManager.getConnection(a[1], "u", "p"); Statement s = c.createStatement()) {
                    s.execute("CREATE TABLE IF NOT EXISTS t(id INTEGER, ts BIGINT)");
                }
                System.out.println("setup ok");
            }
            case "probe" -> {
                try (Connection c = DriverManager.getConnection(a[1], "u", "p"); Statement s = c.createStatement();
                     ResultSet r = s.executeQuery("SELECT count(*) FROM t")) {
                    r.next();
                    System.out.println("probe ok rows=" + r.getLong(1));
                } catch (SQLException e) {
                    System.out.println("probe failed sqlstate=" + e.getSQLState() + " " + e.getMessage());
                }
            }
            case "write" -> write(a[1], Integer.parseInt(a[2]), Integer.parseInt(a[3]));
            case "verify" -> verify(a[1], a[2]);
            case "latency" -> latency(a[1], Integer.parseInt(a[2]));
            default -> throw new IllegalArgumentException(a[0]);
        }
    }

    static void write(String url, int from, int seconds) throws Exception {
        long end = System.currentTimeMillis() + seconds * 1000L;
        Connection c = null;
        int id = from;
        while (System.currentTimeMillis() < end) {
            long t0 = System.currentTimeMillis();
            String outcome;
            try {
                if (c == null || c.isClosed()) {
                    c = DriverManager.getConnection(url, "u", "p");
                }
            } catch (SQLException e) {
                // 连接未建立：语句根本没发出
                System.out.println(id + " FAIL " + t0 + " connect " + e.getSQLState());
                id++;
                Thread.sleep(100);
                continue;
            }
            try (Statement s = c.createStatement()) {
                s.executeUpdate("INSERT INTO t VALUES (" + id + ", " + t0 + ")");
                outcome = "OK";
            } catch (SQLException e) {
                String st = e.getSQLState();
                // 57P03：闸门在执行前拒绝；25006：被 fence，没有写入任何字节；其余（连接中断、40003）：结果未知
                outcome = ("57P03".equals(st) || "25006".equals(st)) ? "FAIL" : "UNKNOWN";
                outcome += " " + st + " " + String.valueOf(e.getMessage()).replace('\n', ' ');
                try { c.close(); } catch (SQLException ignored) {}
                c = null;
            }
            System.out.println(id + " " + outcome.split(" ")[0] + " " + t0 + " " + (outcome.contains(" ") ? outcome.substring(outcome.indexOf(' ') + 1) : ""));
            System.out.flush();
            id++;
            long left = 100 - (System.currentTimeMillis() - t0);
            if (left > 0) Thread.sleep(left);
        }
        if (c != null) c.close();
    }

    static void latency(String url, int n) throws Exception {
        long[] us = new long[n];
        try (Connection c = DriverManager.getConnection(url, "u", "p"); Statement s = c.createStatement()) {
            for (int i = 0; i < 50; i++) s.execute("SELECT 1");
            for (int i = 0; i < n; i++) {
                long t0 = System.nanoTime();
                s.execute("SELECT 1");
                us[i] = (System.nanoTime() - t0) / 1000;
            }
        }
        Arrays.sort(us);
        System.out.printf("p50=%dus p99=%dus max=%dus%n", us[n / 2], us[n * 99 / 100], us[n - 1]);
    }

    static void verify(String url, String log) throws Exception {
        Set<Integer> present = new HashSet<>();
        try (Connection c = DriverManager.getConnection(url, "u", "p"); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT id FROM t")) {
            while (r.next()) present.add(r.getInt(1));
        }
        int ok = 0, fail = 0, unknown = 0, unknownPresent = 0, bad = 0;
        long lastOk = -1, maxGap = 0;
        for (String line : java.nio.file.Files.readAllLines(java.nio.file.Path.of(log))) {
            String[] f = line.split(" ", 4);
            if (f.length < 3 || !f[0].matches("\\d+")) continue;
            int id = Integer.parseInt(f[0]);
            long ts = Long.parseLong(f[2]);
            switch (f[1]) {
                case "OK" -> {
                    ok++;
                    if (!present.contains(id)) { bad++; System.out.println("LOST acknowledged row " + id); }
                    if (lastOk > 0) maxGap = Math.max(maxGap, ts - lastOk);
                    lastOk = ts;
                }
                case "FAIL" -> {
                    fail++;
                    if (present.contains(id)) { bad++; System.out.println("PHANTOM row of a definite failure " + id); }
                }
                case "UNKNOWN" -> {
                    unknown++;
                    if (present.contains(id)) unknownPresent++;
                }
            }
        }
        System.out.printf("verify: ok=%d fail=%d unknown=%d (present %d) rows=%d errors=%d max_ok_gap_ms=%d%n",
                ok, fail, unknown, unknownPresent, present.size(), bad, maxGap);
        if (bad > 0) System.exit(1);
    }
}
