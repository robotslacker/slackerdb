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
 */
final class PgLocalCluster implements AutoCloseable {

    private static final String BIN = IntegrationSupport.property("dbsyncer.it.pg.bin", "");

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
        PgLocalCluster rig = new PgLocalCluster(Files.createTempDirectory("dbsyncer-pg-local"), ports);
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
                """.formatted(ports[0], base), StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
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
        Process process = new ProcessBuilder(line).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (!process.waitFor(120, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw new IOException(String.join(" ", line) + " failed: " + output);
        }
    }

    @Override
    public void close() throws Exception {
        for (int node = 0; node < data.length; node++) {
            if (Files.exists(data[node].resolve("postmaster.pid"))) {
                try {
                    run("pg_ctl", "-D", data[node].toString(), "-m", "immediate", "-w", "stop");
                } catch (Exception e) {
                    System.out.println("[IT] cannot stop node " + node + ": " + e.getMessage());
                }
            }
        }
        try (Stream<Path> paths = Files.walk(base)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        }
    }
}
