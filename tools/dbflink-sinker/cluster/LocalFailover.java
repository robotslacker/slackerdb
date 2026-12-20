import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * dbflink-sinker 追加写入的本机换主测试：本机两个 dbserver 节点组成 moraine 集群（本地 catalog、本地租约、
 * 本地数据目录，不需要 S3），ClusterJob 在 Flink 本地环境（另一个 JVM）里把 id 1..rows 写进集群，
 * 期间主节点轮流 {@code kill -9}（奇数轮，之后重启为成员）和 {@code SIGSTOP} 9 秒（偶数轮，租约过期后被接替）。
 * 作业结束后用 ClusterCheck verify 核对 exactly-once（行数、各列的和、逐行内容、遗留暂存表、状态表）。
 *
 * <pre>
 * java -cp "$FLINK_CP:classes" LocalFailover.java WORKDIR MODE ROUNDS [ROWS] [RATE] [KEYS]
 * </pre>
 *
 * MODE 是 {@code append}、{@code sql-append}、{@code upsert} 或 {@code ds-upsert}；ROWS 默认 3000000，
 * RATE（每秒行数）默认 20000，KEYS（upsert 的键数，键是 {@code id % KEYS}）默认 1000。
 * 环境变量：{@code NODE_CP}（dbserver 的运行 classpath）、{@code FLINK_CP}（dbflink-sinker 的测试 classpath，
 * 含 Flink 本地运行所需的包）、{@code CLASSES}（编译好的 ClusterJob / ClusterCheck）、{@code MORAINE_EXT}。
 * 用法见同目录 README.md。
 */
public class LocalFailover {

    static Path work;

    public static void main(String[] args) throws Exception {
        work = Path.of(args[0]).toAbsolutePath();
        String mode = args[1];
        int rounds = Integer.parseInt(args[2]);
        long rows = args.length > 3 ? Long.parseLong(args[3]) : 3_000_000;
        long rate = args.length > 4 ? Long.parseLong(args[4]) : 20_000;
        String keys = args.length > 5 ? args[5] : "1000";
        Files.createDirectories(work);
        Path ext = prepareExtensions();
        List<Node> nodes = List.of(new Node("a", 15431, 15481, 18471, ext), new Node("b", 15432, 15482, 18472, ext));
        String url = "jdbc:slackerdb://127.0.0.1:15431,127.0.0.1:15432/lake?loadBalanceHosts=true&connectTimeout=5"
                + "&socketTimeout=300";
        String table = "l" + (System.currentTimeMillis() % 1_000_000);
        boolean ok = false;
        Process job = null;
        try {
            nodes.get(0).start();
            awaitPrimary(nodes, 120_000);
            nodes.get(1).start();
            awaitMember(nodes.get(1), 120_000);
            int prepared = tool("prepare", "ClusterCheck", "prepare", "--url", url, "--mode", mode, "--table", table,
                    "--sink-id", table).waitFor();
            if (prepared != 0) {
                throw new IllegalStateException("prepare failed, see " + work.resolve("prepare.out"));
            }
            job = tool("job", "ClusterJob", "--url", url, "--mode", mode, "--table", table, "--sink-id", table,
                    "--rows", Long.toString(rows), "--rate", Long.toString(rate), "--parallelism", "4",
                    "--checkpoint", "5000", "--keys", keys);
            say("job " + mode + " " + table + ": " + rows + " rows at " + rate + "/s, pid " + job.pid());
            sleep(15_000);

            for (int round = 1; round <= rounds && job.isAlive(); round++) {
                Node old = awaitPrimary(nodes, 120_000);
                Node other = nodes.get(0) == old ? nodes.get(1) : nodes.get(0);
                boolean crash = round % 2 == 1;
                long start = System.currentTimeMillis();
                if (crash) {
                    say("round " + round + ": kill -9 primary " + old.id);
                    old.kill();
                } else {
                    say("round " + round + ": SIGSTOP primary " + old.id + " for 9 s (its lease expires)");
                    old.signal("STOP");
                    sleep(9_000);
                    old.signal("CONT");
                }
                Node next = awaitPrimary(nodes, 120_000);
                if (next != other) {
                    throw new IllegalStateException("expected " + other.id + " to take over, got " + next.id);
                }
                say("round " + round + ": " + next.id + " is primary after " + (System.currentTimeMillis() - start)
                        + " ms; committed rows so far " + committed(next, table));
                if (crash) {
                    old.start();
                }
                awaitMember(old, 120_000);
                sleep(10_000);
            }

            if (!job.waitFor(3_600, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("job did not finish within 1 h");
            }
            say("job exited with " + job.exitValue() + "; restarts " + restarts(work.resolve("job.out"))
                    + ", failed commit attempts "
                    + count(work.resolve("job.out"), "commit attempt"));
            if (job.exitValue() == 0) {
                Process verify = tool("verify", "ClusterCheck", "verify", "--url", url, "--mode", mode, "--table",
                        table, "--sink-id", table, "--rows", Long.toString(rows), "--keys", keys);
                ok = verify.waitFor() == 0;
                for (String line : Files.readAllLines(work.resolve("verify.out"))) {
                    if (!line.startsWith("SLF4J")) {
                        say("verify: " + line);
                    }
                }
            }
            say("inlined-data errors " + (count(work.resolve("a.log"), "ducklake_inlined_data")
                    + count(work.resolve("b.log"), "ducklake_inlined_data")) + ", Row count mismatch "
                    + count(work.resolve("job.out"), "Row count mismatch"));
            System.out.println(ok ? "RESULT PASS" : "RESULT FAIL");
        } finally {
            if (job != null && job.isAlive()) {
                job.destroyForcibly();
            }
            for (Node node : nodes) {
                node.kill();
            }
        }
        System.exit(ok ? 0 : 1);
    }

    /** 主节点上目标表当前的行数；读不到时返回 "?"。 */
    static String committed(Node node, String table) {
        try (Connection c = DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + node.pgPort + "/lake",
                "main", ""); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("SELECT count(*) FROM ct." + table)) {
            r.next();
            return r.getString(1);
        } catch (Exception e) {
            return "?";
        }
    }

    /** 在 FLINK_CP + CLASSES 上起一个 JVM，输出写到 WORKDIR/NAME.out。 */
    static Process tool(String name, String main, String... args) throws IOException {
        String java = ProcessHandle.current().info().command().orElse("java");
        List<String> command = new ArrayList<>(List.of(java, "-Xmx2g", "-cp", env("CLASSES") + ":" + env("FLINK_CP"),
                main));
        command.addAll(List.of(args));
        return new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(work.resolve(name + ".out").toFile())).start();
    }

    /** Flink 重启作业的次数：任务名里的尝试号（"slackerdb: Committer (1/4)#8"）的最大值。 */
    static long restarts(Path file) throws IOException {
        var pattern = java.util.regex.Pattern.compile("\\(\\d+/\\d+\\)#(\\d+)");
        long max = 0;
        try (var lines = Files.lines(file)) {
            for (String line : (Iterable<String>) lines::iterator) {
                var m = pattern.matcher(line);
                while (m.find()) {
                    max = Math.max(max, Long.parseLong(m.group(1)));
                }
            }
        }
        return max;
    }

    static long count(Path file, String text) throws IOException {
        if (!Files.exists(file)) {
            return 0;
        }
        try (var lines = Files.lines(file)) {
            return lines.filter(line -> line.contains(text)).count();
        }
    }

    /** DuckDB 扩展目录：moraine 扩展复制到工作目录，不动 ~/.duckdb。 */
    static Path prepareExtensions() throws Exception {
        Path ext = work.resolve("extensions");
        try (Connection duck = DriverManager.getConnection("jdbc:duckdb:");
             Statement st = duck.createStatement();
             ResultSet rs = st.executeQuery("SELECT version(), (SELECT platform FROM pragma_platform())")) {
            rs.next();
            Path dir = ext.resolve(rs.getString(1)).resolve(rs.getString(2));
            Files.createDirectories(dir);
            String moraine = System.getenv("MORAINE_EXT");
            Files.copy(Path.of(moraine != null ? moraine : System.getProperty("user.home")
                            + "/work/moraine/build/release/extension/moraine/moraine.duckdb_extension"),
                    dir.resolve("moraine.duckdb_extension"), StandardCopyOption.REPLACE_EXISTING);
            Path installed = Path.of(System.getProperty("user.home"), ".duckdb", "extensions", rs.getString(1),
                    rs.getString(2));
            for (String name : List.of("ducklake", "httpfs")) {
                Path file = installed.resolve(name + ".duckdb_extension");
                if (Files.exists(file)) {
                    Files.copy(file, dir.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        return ext;
    }

    static final class Node {
        final String id;
        final int pgPort;
        final Path conf;
        final Path out;
        Process process;

        Node(String id, int pgPort, int httpPort, int restPort, Path ext) throws IOException {
            this.id = id;
            this.pgPort = pgPort;
            this.conf = work.resolve(id + ".conf");
            this.out = work.resolve(id + ".out");
            Files.createDirectories(work.resolve("data"));
            // 维护用默认设置，同 docs/DBFLINK-SINKER-CLUSTER-TEST.md 第 0 节
            Files.writeString(conf, String.join("\n",
                    "data=lake",
                    "data_dir=:ducklake:",
                    "ducklake_meta=moraine:" + work.resolve("lake") + "?rest_port=" + restPort,
                    "ducklake_path=" + work.resolve("data") + "/",
                    "extension_dir=" + ext,
                    "bind=127.0.0.1",
                    "port=" + pgPort,
                    "port_x=" + httpPort,
                    "log=" + work.resolve(id + ".log"),
                    "log_level=INFO",
                    "pid=",
                    ""));
        }

        void start() throws IOException {
            Path home = work.resolve("home-" + id);
            Files.createDirectories(home);
            String java = ProcessHandle.current().info().command().orElse("java");
            process = new ProcessBuilder(java, "-cp", env("NODE_CP"), "org.slackerdb.dbserver.Main", "start",
                    "--conf", conf.toString())
                    .directory(home.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(out.toFile()))
                    .start();
            say("node " + id + " started, pid " + process.pid());
        }

        void kill() throws InterruptedException {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
                process.waitFor();
            }
        }

        void signal(String name) throws Exception {
            new ProcessBuilder("kill", "-" + name, Long.toString(process.pid())).inheritIO().start().waitFor();
        }
    }

    /** 主节点：最近一条换届日志是 "is primary" 的存活节点。 */
    static Node awaitPrimary(List<Node> nodes, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            for (Node node : nodes) {
                if (node.process != null && node.process.isAlive() && role(node).equals("primary")) {
                    return node;
                }
            }
            sleep(200);
        }
        throw new IllegalStateException("no primary within " + timeoutMs + " ms");
    }

    static void awaitMember(Node node, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (node.process.isAlive() && role(node).equals("member")) {
                return;
            }
            sleep(200);
        }
        throw new IllegalStateException("node " + node.id + " did not join as a member within " + timeoutMs + " ms");
    }

    static String role(Node node) throws IOException {
        Path log = work.resolve(node.id + ".log");
        if (!Files.exists(log)) {
            return "";
        }
        String role = "";
        try (var lines = Files.lines(log)) {
            for (String line : (Iterable<String>) lines::iterator) {
                if (line.contains("[CLUSTER] Node") && line.contains(" is primary for term ")) {
                    role = "primary";
                } else if (line.contains("[CLUSTER] Node") && line.contains(" serves as a member of term ")) {
                    role = "member";
                } else if (line.contains("[CLUSTER]") && (line.contains("demot") || line.contains("Stopping the"))) {
                    role = "";
                }
            }
        }
        return role;
    }

    static void say(String message) {
        System.out.println(LocalTime.now() + " " + message);
        System.out.flush();
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    static String env(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(name + " is not set");
        }
        return value;
    }
}
