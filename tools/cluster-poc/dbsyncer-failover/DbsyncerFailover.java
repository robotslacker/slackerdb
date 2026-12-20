import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * dbsyncer 在真实两节点 moraine 集群上换主：源库（MySQL 或 PostgreSQL）一直在写，主节点轮流被 kill -9（崩溃）和 SIGSTOP（失去租约后降级），
 * 每次换主后新主节点从湖里的检查点续传；最后目标表与源表逐行比对、查重。
 *
 * <pre>
 * java -cp "$CP" DbsyncerFailover.java WORKDIR ROUNDS
 * </pre>
 *
 * 环境变量：{@code CP}（dbserver 的运行 classpath，也用来启动节点）、{@code MORAINE_EXT}（moraine 扩展）、
 * {@code SOURCE}（{@code mysql}，默认；或 {@code postgres}）、
 * {@code MYSQL_URL}（默认 {@code jdbc:mysql://127.0.0.1:3406/}，root/123456，库 jtls_sdc）、
 * {@code PG_URL}（默认 {@code jdbc:postgresql://127.0.0.1:5418/postgres}，postgres/123456，
 * 每次建一个 schema {@code fo_*}）、
 * {@code APPEND_ONLY=true}（MySQL 与 PostgreSQL 都可以：作业设 {@code appendOnly}，源库只有 INSERT；
 * 结束时再发一条 UPDATE，作业应暂停、目标不变）。
 * 用法见同目录 README.md。
 */
public class DbsyncerFailover {

    static final String MYSQL_URL = env("MYSQL_URL", "jdbc:mysql://127.0.0.1:3406/");
    static final String MYSQL_JOB_URL = env("MYSQL_JOB_URL", "jdbc:mysql://127.0.0.1:3406/jtls_sdc"
            + "?useCursorFetch=true&useServerPrepStmts=true&characterEncoding=UTF-8&serverTimezone=UTC"
            + "&tinyInt1isBit=false&allowPublicKeyRetrieval=true&useSSL=false");
    static final boolean PG = "postgres".equals(env("SOURCE", "mysql"));
    static final String PG_URL = env("PG_URL", "jdbc:postgresql://127.0.0.1:5418/postgres");
    /** 只追加的作业：源表自增主键，只有 INSERT（单行、多行、多语句事务），没有主键核对时换主不能重复写。 */
    static final boolean APPEND = "true".equals(env("APPEND_ONLY", "false"));
    static final String TABLE = "fo_" + (System.currentTimeMillis() % 1_000_000);
    /** 源表：MySQL 是 jtls_sdc.fo_*；PostgreSQL 是 fo_*.t（另有无主键表 fo_*.n）。 */
    static final String SOURCE_TABLE = PG ? TABLE + ".t" : "jtls_sdc." + TABLE;
    /** 目标表（sync schema 下）：PG 按源表名 t / n。 */
    static final String TARGET_TABLE = PG ? "t" : TABLE;
    /** 比对的列：PG 的 big 超过 TOAST 阈值，比较它的 md5。 */
    static final String COLUMNS = PG && APPEND ? "id, v, n, amt, epoch_us(dt), epoch_us(tz), md5(big)"
            : PG ? "id, v, n, md5(big)"
            : APPEND ? "id, v, n, amt, strftime(dt, '%Y-%m-%d %H:%M:%S.%f')" : "id, v, n";
    /** 源库那边同样的列（PG）：时间都比较 Unix 微秒，不受时区和显示格式影响。 */
    static final String SOURCE_COLUMNS = PG && APPEND ? "id, v, n, amt, (extract(epoch FROM dt) * 1000000)::bigint,"
            + " (extract(epoch FROM tz) * 1000000)::bigint, md5(big)" : COLUMNS;
    static final String JOB = "fojob";
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    static Path work;

    public static void main(String[] args) throws Exception {
        work = Path.of(args[0]).toAbsolutePath();
        int rounds = Integer.parseInt(args[1]);
        Files.createDirectories(work);
        Path ext = prepareExtensions();
        Files.writeString(work.resolve("sync.yml"), PG ? """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
                connections:
                  pg:
                    type: postgres
                    url: "%s"
                    username: postgres
                    password: "123456"
                    replication:
                      statusIntervalMs: 300
                targets:
                  lake:
                    schema: sync
                jobs:
                  - name: %s
                    source: pg
                    target: lake
                    mode: snapshot+cdc
                    appendOnly: %s
                    tables:
                      include:
                        - match: "%s.t"
                        - match: "%s.n"
                """.formatted(PG_URL, JOB, APPEND, TABLE, TABLE) : """
                version: 1
                defaults:
                  batch:
                    flushIntervalMs: 300
                connections:
                  mysql:
                    type: mysql
                    url: %s
                    username: root
                    password: "123456"
                targets:
                  lake:
                    schema: sync
                jobs:
                  - name: %s
                    source: mysql
                    target: lake
                    mode: snapshot+cdc
                    appendOnly: %s
                    tables:
                      include:
                        - match: "jtls_sdc.%s"
                """.formatted(MYSQL_JOB_URL, JOB, APPEND, TABLE));
        List<Node> nodes = List.of(new Node("a", 15431, 15481, 18471, ext), new Node("b", 15432, 15482, 18472, ext));

        try (Connection source = connectSource()) {
            if (PG && APPEND) {
                dropReplication(source);
                exec(source, "CREATE SCHEMA " + TABLE);
                exec(source, "CREATE TABLE " + SOURCE_TABLE + " (id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,"
                        + " v TEXT, n INT, amt NUMERIC(12,2), dt TIMESTAMP(6), tz TIMESTAMPTZ(6), big TEXT)");
                exec(source, "INSERT INTO " + SOURCE_TABLE + " (v, n, amt, dt, tz, big) SELECT 's' || g, g, g / 4.0,"
                        + " TIMESTAMP '2024-01-01' + g * INTERVAL '1000003 microseconds',"
                        + " TIMESTAMPTZ '2024-01-01 08:00:00+08' + g * INTERVAL '777 microseconds',"
                        + " CASE WHEN g % 3 = 0 THEN (SELECT string_agg(md5(g::text || i::text), '')"
                        + " FROM generate_series(1, 300) i) END FROM generate_series(1, 300) g");
                exec(source, "CREATE TABLE " + TABLE + ".n (k INT, v TEXT)");
                exec(source, "INSERT INTO " + TABLE + ".n SELECT g % 50, 'n' || (g % 7) FROM generate_series(1, 200) g");
            } else if (PG) {
                dropReplication(source);
                exec(source, "CREATE SCHEMA " + TABLE);
                exec(source, "CREATE TABLE " + SOURCE_TABLE + " (id INT PRIMARY KEY, v TEXT, n INT, big TEXT)");
                // big 超过 TOAST 阈值：只改别的列（包括改主键）时 pgoutput 不发它
                exec(source, "INSERT INTO " + SOURCE_TABLE + " SELECT g, 's' || g, 0, CASE WHEN g % 3 = 0 THEN"
                        + " (SELECT string_agg(md5(g::text || i::text), '') FROM generate_series(1, 300) i) END"
                        + " FROM generate_series(1, 300) g");
                exec(source, "CREATE TABLE " + TABLE + ".n (k INT, v TEXT)");
                exec(source, "INSERT INTO " + TABLE + ".n SELECT g % 50, 'n' || (g % 7) FROM generate_series(1, 200) g");
            } else if (APPEND) {
                exec(source, "CREATE TABLE " + SOURCE_TABLE + " (id BIGINT AUTO_INCREMENT PRIMARY KEY,"
                        + " v VARCHAR(32), n INT, amt DECIMAL(12,2), dt DATETIME(6))");
                exec(source, "INSERT INTO " + SOURCE_TABLE + " (v, n, amt, dt) WITH RECURSIVE s(i) AS (SELECT 1"
                        + " UNION ALL SELECT i + 1 FROM s WHERE i < 300) SELECT CONCAT('s', i), i, i / 4,"
                        + " TIMESTAMP('2024-01-01 00:00:00') + INTERVAL i * 1000003 MICROSECOND FROM s");
            } else {
                exec(source, "CREATE TABLE jtls_sdc." + TABLE + " (id INT PRIMARY KEY, v VARCHAR(32), n INT)");
                exec(source, "INSERT INTO jtls_sdc." + TABLE + " WITH RECURSIVE s(i) AS (SELECT 1 UNION ALL"
                        + " SELECT i + 1 FROM s WHERE i < 300) SELECT i, CONCAT('s', i), 0 FROM s");
            }
            AtomicBoolean running = new AtomicBoolean(true);
            AtomicLong statements = new AtomicLong();
            AtomicReference<Throwable> workloadError = new AtomicReference<>();
            Thread workload = new Thread(() -> workload(running, statements, workloadError), "workload");
            boolean ok = false;
            try {
                nodes.get(0).start();
                Node primary = awaitPrimary(nodes, 120_000);
                nodes.get(1).start();
                awaitMember(nodes.get(1), 120_000);
                say("primary " + primary.id + ", member " + nodes.get(1).id);
                post(primary, "/dbsyncer/jobs/" + JOB + "/start", "{\"resync\": true}");
                awaitStreaming(primary, 120_000);
                workload.start();
                sleep(5_000);

                for (int round = 1; round <= rounds; round++) {
                    Node old = awaitPrimary(nodes, 60_000);
                    Node other = nodes.get(0) == old ? nodes.get(1) : nodes.get(0);
                    boolean crash = round % 2 == 1;
                    long before = statements.get();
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
                    awaitStreaming(next, 120_000);
                    say("round " + round + ": " + next.id + " resumed the job; " + (statements.get() - before)
                            + " source statements during the change");
                    if (crash) {
                        old.start();
                    }
                    awaitMember(old, 120_000);
                    sleep(5_000);
                }

                running.set(false);
                workload.join(30_000);
                if (workloadError.get() != null) {
                    throw new IllegalStateException("workload failed", workloadError.get());
                }
                Node primary2 = awaitPrimary(nodes, 60_000);
                String expected = PG ? string(source, "SELECT string_agg(concat_ws('|', " + SOURCE_COLUMNS + "), ';'"
                        + " ORDER BY id) FROM " + SOURCE_TABLE) : mysqlRows(source);
                String expectedN = PG ? string(source, "SELECT string_agg(concat_ws('|', k, v), ';' ORDER BY k, v)"
                        + " FROM " + TABLE + ".n") : "";
                String actual = null;
                String actualN = "";
                long deadline = System.currentTimeMillis() + 120_000;
                try (Connection pg = primary2.pg()) {
                    while (System.currentTimeMillis() < deadline) {
                        actual = string(pg, "SELECT string_agg(concat_ws('|', " + COLUMNS + "), ';' ORDER BY id)"
                                + " FROM sync." + TARGET_TABLE);
                        if (PG) {
                            actualN = string(pg, "SELECT string_agg(concat_ws('|', k, v), ';' ORDER BY k, v)"
                                    + " FROM sync.n");
                        }
                        if (expected.equals(actual) && expectedN.equals(actualN)) {
                            break;
                        }
                        sleep(1_000);
                    }
                    long duplicates = Long.parseLong(string(pg, "SELECT count(*) - count(DISTINCT id) FROM sync."
                            + TARGET_TABLE));
                    String checkpoints = string(pg, "SELECT count(*) FROM sysaux.v$dbsync_checkpoint");
                    say("statements=" + statements.get() + " sourceRows=" + string(source, "SELECT count(*) FROM "
                            + SOURCE_TABLE) + (PG ? " toasted=" + string(source, "SELECT count(*) FROM "
                            + SOURCE_TABLE + " WHERE big IS NOT NULL") + " keylessRows=" + string(source,
                            "SELECT count(*) FROM " + TABLE + ".n") : "") + " duplicates=" + duplicates
                            + " checkpointRows=" + checkpoints);
                    ok = expected.equals(actual) && expectedN.equals(actualN) && duplicates == 0
                            && "1".equals(checkpoints);
                    if (ok && APPEND) {
                        ok = updateIsRejected(source, primary2, pg, actual);
                    }
                    if (!expected.equals(actual)) {
                        say("MISMATCH " + diff(expected, actual));
                    }
                    if (!expectedN.equals(actualN)) {
                        say("MISMATCH (no primary key) " + diff(expectedN, actualN));
                    }
                }
                System.out.println(ok ? "RESULT PASS" : "RESULT FAIL");
            } finally {
                running.set(false);
                workload.join(30_000);
                for (Node node : nodes) {
                    node.kill();
                }
                if (PG) {
                    dropReplication(source);
                    exec(source, "DROP SCHEMA IF EXISTS " + TABLE + " CASCADE");
                } else {
                    exec(source, "DROP TABLE IF EXISTS jtls_sdc." + TABLE);
                }
            }
            System.exit(ok ? 0 : 1);
        }
    }

    static Connection connectSource() throws Exception {
        return PG ? DriverManager.getConnection(PG_URL, "postgres", "123456")
                : DriverManager.getConnection(MYSQL_URL, "root", "123456");
    }

    static String mysqlRows(Connection mysql) throws Exception {
        exec(mysql, "SET SESSION group_concat_max_len = 1073741824");
        return string(mysql, "SELECT GROUP_CONCAT(CONCAT_WS('|', id, v, n" + (APPEND
                ? ", amt, DATE_FORMAT(dt, '%Y-%m-%d %H:%i:%s.%f')" : "") + ") ORDER BY id SEPARATOR ';') FROM "
                + SOURCE_TABLE);
    }

    /** 只追加的作业收到 UPDATE：作业暂停、错误说明 appendOnly，目标不变。 */
    static boolean updateIsRejected(Connection source, Node primary, Connection target, String before)
            throws Exception {
        exec(source, "UPDATE " + SOURCE_TABLE + " SET n = n + 1 WHERE id = 1");
        long deadline = System.currentTimeMillis() + 60_000;
        String status = null;
        while (System.currentTimeMillis() < deadline) {
            status = primary.status();
            if (status != null && status.contains("\"state\":\"PAUSED\"")) {
                break;
            }
            sleep(500);
        }
        boolean paused = status != null && status.contains("\"state\":\"PAUSED\"")
                && status.contains("is appendOnly, but the source sent UPDATE");
        String after = string(target, "SELECT string_agg(concat_ws('|', " + COLUMNS + "), ';' ORDER BY id)"
                + " FROM sync." + TARGET_TABLE);
        say("UPDATE on an appendOnly job: paused=" + paused + " targetUnchanged=" + before.equals(after)
                + " status=" + (status == null ? null : status.substring(0, Math.min(600, status.length()))));
        return paused && before.equals(after);
    }

    /** 作业的复制槽与 publication 在作业停止后仍保留（名字由作业名决定）：开始前和结束后都删掉。 */
    static void dropReplication(Connection pg) throws Exception {
        exec(pg, "SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots WHERE slot_name = 'sdb_slot_"
                + JOB + "' AND NOT active");
        exec(pg, "DROP PUBLICATION IF EXISTS sdb_pub_" + JOB);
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
            Files.copy(Path.of(env("MORAINE_EXT", System.getProperty("user.home")
                    + "/work/moraine/build/release/extension/moraine/moraine.duckdb_extension")),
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

    static void workload(AtomicBoolean running, AtomicLong statements, AtomicReference<Throwable> error) {
        if (PG && APPEND) {
            pgAppendWorkload(running, statements, error);
            return;
        }
        if (PG) {
            pgWorkload(running, statements, error);
            return;
        }
        String t = "jtls_sdc." + TABLE;
        if (APPEND) {
            appendWorkload(t, running, statements, error);
            return;
        }
        try (Connection mysql = DriverManager.getConnection(MYSQL_URL, "root", "123456")) {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            while (running.get()) {
                int id = random.nextInt(1, 600);
                String sql = switch (random.nextInt(5)) {
                    case 0 -> "INSERT INTO " + t + " VALUES (" + id + ", 'i" + id + "', 1)"
                            + " ON DUPLICATE KEY UPDATE n = n + 1";
                    case 1 -> "UPDATE " + t + " SET n = n + 1, v = CONCAT('u', n) WHERE id = " + id;
                    case 2 -> "DELETE FROM " + t + " WHERE id = " + id;
                    case 3 -> "UPDATE " + t + " SET n = n + 1 WHERE id BETWEEN " + id + " AND " + (id + 20);
                    default -> "UPDATE " + t + " SET id = id + 1000 WHERE id = " + id
                            + " AND NOT EXISTS (SELECT 1 FROM (SELECT id FROM " + t + ") x WHERE x.id = "
                            + (id + 1000) + ")";
                };
                exec(mysql, sql);
                statements.incrementAndGet();
                sleep(5);
            }
        } catch (Throwable e) {
            error.set(e);
        }
    }

    /** 只有 INSERT：单行、多行、一个事务里两条。 */
    static void appendWorkload(String t, AtomicBoolean running, AtomicLong statements,
                               AtomicReference<Throwable> error) {
        try (Connection mysql = DriverManager.getConnection(MYSQL_URL, "root", "123456")) {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            while (running.get()) {
                int k = random.nextInt(1, 1_000_000);
                // dt 的微秒不为 0：两边都按 6 位小数格式化比对
                String row = "('a" + k + "', " + k + ", " + (k % 100_000) + "." + (k % 100) + ", NOW(6) + INTERVAL "
                        + (k % 999_999 + 1) + " MICROSECOND)";
                int kind = random.nextInt(3);
                if (kind == 2) {
                    mysql.setAutoCommit(false);
                    exec(mysql, "INSERT INTO " + t + " (v, n, amt, dt) VALUES " + row);
                    exec(mysql, "INSERT INTO " + t + " (v, n, amt, dt) VALUES " + row + ", " + row);
                    mysql.commit();
                    mysql.setAutoCommit(true);
                } else {
                    exec(mysql, "INSERT INTO " + t + " (v, n, amt, dt) VALUES " + row
                            + (kind == 1 ? (", " + row).repeat(4) : ""));
                }
                statements.incrementAndGet();
                sleep(5);
            }
        } catch (Throwable e) {
            error.set(e);
        }
    }

    /** PG 只有 INSERT：单行、5 行、多语句事务（两张表），偶尔带超过 TOAST 阈值的 big。 */
    static void pgAppendWorkload(AtomicBoolean running, AtomicLong statements, AtomicReference<Throwable> error) {
        String t = SOURCE_TABLE;
        String n = TABLE + ".n";
        String cols = " (v, n, amt, dt, tz, big) ";
        try (Connection pg = connectSource()) {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            while (running.get()) {
                int k = random.nextInt(1, 1_000_000);
                // dt、tz 的微秒不为 0；每 7 行有一行 big 走 TOAST
                String big = k % 7 == 0 ? "(SELECT string_agg(md5(random()::text), '') FROM generate_series(1, 300))"
                        : "NULL";
                String row = "('a" + k + "', " + k + ", " + (k % 100_000) + "." + (k % 100)
                        + ", localtimestamp + INTERVAL '" + (k % 999_999 + 1) + " microseconds', clock_timestamp(), "
                        + big + ")";
                String sql = switch (random.nextInt(4)) {
                    case 0 -> "INSERT INTO " + t + cols + "VALUES " + row;
                    case 1 -> "INSERT INTO " + t + cols + "VALUES " + row + (", " + row).repeat(4);
                    case 2 -> "BEGIN; INSERT INTO " + t + cols + "VALUES " + row + "; INSERT INTO " + t + cols
                            + "VALUES " + row + ", " + row + "; INSERT INTO " + n + " VALUES (" + (k % 60)
                            + ", 'tx'); COMMIT";
                    default -> "INSERT INTO " + n + " VALUES (" + (k % 60) + ", 'n" + (k % 7) + "')";
                };
                exec(pg, sql);
                statements.incrementAndGet();
                sleep(5);
            }
        } catch (Throwable e) {
            error.set(e);
        }
    }

    /** 同 PostgresLakeIntegrationTest：多语句事务、改主键、多行 UPDATE、改大字段，无主键表按 ctid 改一行。 */
    static void pgWorkload(AtomicBoolean running, AtomicLong statements, AtomicReference<Throwable> error) {
        String t = SOURCE_TABLE;
        String n = TABLE + ".n";
        try (Connection pg = connectSource()) {
            ThreadLocalRandom random = ThreadLocalRandom.current();
            while (running.get()) {
                int id = random.nextInt(1, 600);
                int k = random.nextInt(0, 60);
                String sql = switch (random.nextInt(10)) {
                    case 0 -> "INSERT INTO " + t + " VALUES (" + id + ", 'i" + id + "', 1)"
                            + " ON CONFLICT (id) DO UPDATE SET n = " + t + ".n + 1";
                    case 1 -> "UPDATE " + t + " SET n = n + 1, v = 'u' || n WHERE id = " + id;
                    case 2 -> "DELETE FROM " + t + " WHERE id = " + id;
                    case 3 -> "UPDATE " + t + " SET id = id + 1000 WHERE id = " + id
                            + " AND NOT EXISTS (SELECT 1 FROM " + t + " WHERE id = " + (id + 1000) + ")";
                    case 4 -> "UPDATE " + t + " SET n = n + 1 WHERE id BETWEEN " + id + " AND " + (id + 20);
                    case 5 -> "BEGIN; INSERT INTO " + t + " VALUES (" + (id + 5000) + ", 'x', 0) ON CONFLICT DO NOTHING;"
                            + " UPDATE " + t + " SET v = 'y' WHERE id = " + (id + 5000) + "; DELETE FROM " + t
                            + " WHERE id = " + id + "; INSERT INTO " + n + " VALUES (" + k + ", 'tx'); COMMIT";
                    case 6 -> "INSERT INTO " + n + " VALUES (" + k + ", 'n" + (k % 7) + "')";
                    case 7 -> "UPDATE " + n + " SET v = v || '+' WHERE ctid = (SELECT ctid FROM " + n
                            + " WHERE k = " + k + " LIMIT 1)";
                    case 8 -> "UPDATE " + t + " SET big = (SELECT string_agg(md5(random()::text), '')"
                            + " FROM generate_series(1, 300)) WHERE id = " + id;
                    default -> "DELETE FROM " + n + " WHERE ctid = (SELECT ctid FROM " + n + " WHERE k = " + k
                            + " LIMIT 1)";
                };
                exec(pg, sql);
                statements.incrementAndGet();
                sleep(5);
            }
        } catch (Throwable e) {
            error.set(e);
        }
    }

    static final class Node {
        final String id;
        final int pgPort;
        final int httpPort;
        final Path conf;
        final Path out;
        Process process;

        Node(String id, int pgPort, int httpPort, int restPort, Path ext) throws IOException {
            this.id = id;
            this.pgPort = pgPort;
            this.httpPort = httpPort;
            this.conf = work.resolve(id + ".conf");
            this.out = work.resolve(id + ".out");
            Files.createDirectories(work.resolve("data"));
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
                    "lake.moraine.maintenance=false",
                    "plugin-dbsyncer.config=" + work.resolve("sync.yml"),
                    ""));
        }

        void start() throws IOException {
            Path home = work.resolve("home-" + id);
            Files.createDirectories(home);
            String java = ProcessHandle.current().info().command().orElse("java");
            process = new ProcessBuilder(java, "-cp", env("CP", null), "org.slackerdb.dbserver.Main", "start",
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

        /** 本节点的 dbsyncer 状态；节点不在、或正在换届时为 null。 */
        String status() {
            try {
                HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                                + httpPort + "/dbsyncer/jobs/" + JOB)).timeout(Duration.ofSeconds(3)).build(),
                        HttpResponse.BodyHandlers.ofString());
                return response.statusCode() + " " + response.body();
            } catch (Exception e) {
                return null;
            }
        }

        Connection pg() throws Exception {
            return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + pgPort + "/lake", "main", "");
        }

        long logCount(String text) throws IOException {
            Path log = work.resolve(id + ".log");
            if (!Files.exists(log)) {
                return 0;
            }
            try (var lines = Files.lines(log)) {
                return lines.filter(line -> line.contains(text)).count();
            }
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

    static void awaitStreaming(Node node, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        String last = null;
        while (System.currentTimeMillis() < deadline) {
            last = node.status();
            if (last != null && last.startsWith("200") && last.contains("\"state\":\"STREAMING\"")) {
                return;
            }
            if (last != null && (last.contains("\"state\":\"PAUSED\"") || last.contains("\"state\":\"FAILED\""))) {
                throw new IllegalStateException("job on " + node.id + " stopped: " + last);
            }
            sleep(300);
        }
        throw new IllegalStateException("job on " + node.id + " not STREAMING within " + timeoutMs + " ms: " + last);
    }

    static void post(Node node, String path, String body) throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                        + node.httpPort + path)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException(path + " -> " + response.statusCode() + " " + response.body());
        }
    }

    static String diff(String expected, String actual) {
        Set<String> source = new TreeSet<>(List.of(expected.split(";")));
        Set<String> target = new TreeSet<>(actual == null ? List.of() : List.of(actual.split(";")));
        Set<String> missing = new TreeSet<>(source);
        missing.removeAll(target);
        Set<String> extra = new TreeSet<>(target);
        extra.removeAll(source);
        return "only in the source " + missing + "; only in the target " + extra;
    }

    static void exec(Connection connection, String sql) throws Exception {
        try (Statement st = connection.createStatement()) {
            st.execute(sql);
        }
    }

    static String string(Connection connection, String sql) throws Exception {
        try (Statement st = connection.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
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

    static String env(String name, String fallback) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            if (fallback == null) {
                throw new IllegalStateException(name + " is not set");
            }
            return fallback;
        }
        return value;
    }
}
