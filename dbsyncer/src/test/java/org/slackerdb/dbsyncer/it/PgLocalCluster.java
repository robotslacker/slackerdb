package org.slackerdb.dbsyncer.it;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 测试自己 initdb 的本机 PostgreSQL（trust 认证，只监听 127.0.0.1，结束时删除），用于要停、重启、提升源库的用例。
 * 需要 PG 18 的命令目录 {@code dbsyncer.it.pg.bin}（initdb、pg_ctl、pg_basebackup）。
 * {@code dbsyncer.it.pg.extraConf} 追加到主库的 postgresql.conf（排查时如 {@code log_min_messages = debug2}，
 * walsender 会记下客户端每次回报的 write/flush 位置）；服务端日志留在 {@code target/pg-local-logs/}。
 */
final class PgLocalCluster implements AutoCloseable {

    private static final String BIN = IntegrationSupport.property("dbsyncer.it.pg.bin", "");
    /** initdb 不能以 root 运行：root 下改用这个系统用户执行 PG 命令（PGDG 包会建 {@code postgres} 用户）。 */
    private static final String OS_USER = "root".equals(System.getProperty("user.name"))
            ? IntegrationSupport.property("dbsyncer.it.pg.osUser", "postgres") : "";

    private final Path base;
    private final Path[] data;

    private final String[] ports;

    private PgLocalCluster(Path base, String[] ports) {
        this.base = base;
        this.ports = ports;
        this.data = ports.length == 1 ? new Path[]{base.resolve("primary")}
                : new Path[]{base.resolve("primary"), base.resolve("standby")};
    }

    static boolean available() {
        return !BIN.isBlank();
    }

    /** 一个端口只建主库；两个端口再建一个同步槽的物理备库。 */
    static PgLocalCluster create(String... ports) throws Exception {
        Path base = Files.createTempDirectory("dbsyncer-pg-local");
        if (!OS_USER.isEmpty()) {
            exec(List.of("chown", OS_USER, base.toString()));
        }
        PgLocalCluster rig = new PgLocalCluster(base, ports);
        try {
            rig.setUp();
        } catch (Exception e) {
            rig.close();
            throw e;
        }
        return rig;
    }

    String port(int node) {
        return ports[node];
    }

    private void setUp() throws Exception {
        run("initdb", "-D", data[0].toString(), "-U", "postgres", "--auth=trust", "-E", "UTF8", "--no-instructions");
        Files.writeString(data[0].resolve("postgresql.conf"), """

                port = %s
                listen_addresses = '127.0.0.1'
                unix_socket_directories = '%s'
                wal_level = logical
                max_wal_senders = 20
                max_replication_slots = 20
                log_line_prefix = '%%m [%%p] %%b %%a '
                log_replication_commands = on
                %s
                """.formatted(ports[0], base, IntegrationSupport.property("dbsyncer.it.pg.extraConf", "")), StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
        start(0);
        if (data.length == 1) {
            return;
        }
        try (Connection primary = connect(0)) {
            IntegrationSupport.execute(primary, "SELECT pg_create_physical_replication_slot('standby1')");
        }
        run("pg_basebackup", "-D", data[1].toString(), "-R", "-S", "standby1", "-X", "stream",
                "-d", "host=127.0.0.1 port=" + ports[0] + " user=postgres dbname=postgres");
        Files.writeString(data[1].resolve("postgresql.conf"), """

                port = %s
                sync_replication_slots = on
                hot_standby_feedback = on
                """.formatted(ports[1]), StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
        start(1);
        // 作业的 walsender 只发备库已收到的 WAL：切换后新主库上不会缺目标里已有的事务
        try (Connection primary = connect(0)) {
            IntegrationSupport.execute(primary, "ALTER SYSTEM SET synchronized_standby_slots = 'standby1'");
            IntegrationSupport.execute(primary, "SELECT pg_reload_conf()");
        }
    }

    Connection connect(int node) throws Exception {
        return IntegrationSupport.connect("jdbc:postgresql://127.0.0.1:" + ports[node] + "/postgres",
                "postgres", "unused");
    }

    void start(int node) throws Exception {
        run("pg_ctl", "-D", data[node].toString(), "-l", base.resolve("node" + node + ".log").toString(),
                "-w", "start");
    }

    void stop(int node) throws Exception {
        stop(node, "fast");
    }

    void stop(int node, String mode) throws Exception {
        run("pg_ctl", "-D", data[node].toString(), "-m", mode, "-w", "stop");
    }

    void promote(int node) throws Exception {
        run("pg_ctl", "-D", data[node].toString(), "-w", "promote");
    }

    private void run(String command, String... args) throws Exception {
        List<String> line = new ArrayList<>();
        line.add(Path.of(BIN, command).toString());
        line.addAll(List.of(args));
        if (!OS_USER.isEmpty()) {
            line.addAll(0, List.of("runuser", "-u", OS_USER, "--"));
        }
        exec(line);
    }

    private static void exec(List<String> line) throws Exception {
        Process process = new ProcessBuilder(line).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(120, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw new IOException(String.join(" ", line) + " failed: " + output);
        }
    }

    @Override
    public void close() throws IOException {
        for (int node = 0; node < data.length; node++) {
            if (Files.exists(data[node].resolve("postmaster.pid"))) {
                try {
                    run("pg_ctl", "-D", data[node].toString(), "-m", "immediate", "-w", "stop");
                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    System.out.println("[IT] cannot stop node " + node + ": " + e.getMessage());
                }
            }
        }
        // 删之前把 PG 的服务端日志留在 target/pg-local-logs/ 下：偶发的问题（关机卡住等）要靠它查
        try (Stream<Path> logs = Files.list(base)) {
            Path keep = Path.of("target", "pg-local-logs", base.getFileName().toString());
            for (Path log : logs.filter(p -> p.getFileName().toString().endsWith(".log")).toList()) {
                Files.createDirectories(keep);
                Files.copy(log, keep.resolve(log.getFileName()), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            System.out.println("[IT] cannot keep the PostgreSQL logs: " + e.getMessage());
        }
        // root 下 postgresql.conf 是追加写入，文件仍归 OS_USER；删除由 root 做
        try (Stream<Path> paths = Files.walk(base)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        }
    }
}
