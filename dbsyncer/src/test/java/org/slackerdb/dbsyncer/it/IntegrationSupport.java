package org.slackerdb.dbsyncer.it;

import io.javalin.Javalin;
import org.duckdb.DuckDBConnection;
import org.slackerdb.dbsyncer.DbSyncerModule;
import org.slackerdb.dbsyncer.target.DuckDbHost;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

/**
 * 集成测试公共设施：把一个 YAML 装成真实的 {@link DbSyncerModule}，目标用内存 DuckDB，
 * 源库用外部 PostgreSQL / MySQL。
 *
 * <p>这些测试默认不进入回归（Surefire 里按 {@code integration} tag 排除），
 * 运行方式见 {@code devGuide.md} / {@code README.md}。</p>
 */
final class IntegrationSupport implements AutoCloseable {

    private static final Logger LOGGER = LoggerFactory.getLogger(IntegrationSupport.class);

    private final DbSyncerModule module;
    private final Connection duckDb;
    private final Path configFile;

    private IntegrationSupport(DbSyncerModule module, Connection duckDb, Path configFile) {
        this.module = module;
        this.duckDb = duckDb;
        this.configFile = configFile;
    }

    static IntegrationSupport start(String yaml) throws Exception {
        return start(yaml, null, false);
    }

    /**
     * 目标是本地 DuckLake（{@code lake} 库，元数据与数据都在 {@code lakeDir} 下，数据内联照常开启），
     * 与集群模式下实例库的写法相同。
     *
     * @param resumesInterruptedJobs 模拟集群新主节点：把上一个写者没停完的作业接着跑，见 {@link DuckDbHost}
     */
    static IntegrationSupport startOnLake(String yaml, Path lakeDir, boolean resumesInterruptedJobs)
            throws Exception {
        return start(yaml, lakeDir, resumesInterruptedJobs);
    }

    private static IntegrationSupport start(String yaml, Path lakeDir, boolean resumesInterruptedJobs)
            throws Exception {
        Path file = Files.createTempFile("dbsyncer-it-", ".yml");
        Files.writeString(file, yaml, StandardCharsets.UTF_8);
        String moraine = property("dbsyncer.it.lake.moraineExt", "");
        java.util.Properties options = new java.util.Properties();
        if (lakeDir != null && !moraine.isBlank()) {
            options.setProperty("allow_unsigned_extensions", "true");
        }
        Connection base = DriverManager.getConnection("jdbc:duckdb:", options);
        String catalog = "memory";
        if (lakeDir != null) {
            catalog = "lake";
            Files.createDirectories(lakeDir.resolve("data"));
            // dbsyncer.it.lake.moraineExt：目标改用 moraine 本地 catalog（与集群主节点相同的元数据实现）
            if (!moraine.isBlank()) {
                execute(base, "LOAD '" + moraine + "'");
            }
            String meta = moraine.isBlank() ? lakeDir.resolve("meta.ducklake").toString()
                    : "moraine:" + lakeDir.resolve("moraine");
            execute(base, "ATTACH 'ducklake:" + meta + "' AS lake (DATA_PATH '" + lakeDir.resolve("data") + "/')");
            execute(base, "USE lake");
        }
        String hostCatalog = catalog;
        DuckDbHost host = new DuckDbHost() {
            @Override
            public Connection duplicate() throws SQLException {
                return ((DuckDBConnection) base).duplicate();
            }

            @Override
            public String catalog() {
                return hostCatalog;
            }

            @Override
            public boolean resumesInterruptedJobs() {
                return resumesInterruptedJobs;
            }
        };
        DbSyncerModule module = new DbSyncerModule(Javalin.create(), LOGGER, host,
                Map.of(DbSyncerModule.KEY_PREFIX + "config", file.toString()));
        module.start();
        return new IntegrationSupport(module, base, file);
    }

    /** 换一份配置并热加载（作业须已停止，才会换成新定义）。 */
    void reload(String yaml) throws Exception {
        Files.writeString(configFile, yaml, StandardCharsets.UTF_8);
        module.reload();
    }

    void stopJob(String name) {
        module.jobManager().stop(name, true, 30_000);
    }

    /** 等作业进入 FAILED 或 PAUSED，返回 lastError；期间进入其他终态直接失败。 */
    String awaitFailure(String jobName, String expected, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        String state = null;
        while (System.currentTimeMillis() < deadline) {
            state = module.jobManager().require(jobName).state().name();
            if (expected.equals(state)) {
                return module.jobManager().require(jobName).lastError();
            }
            sleep(100);
        }
        throw new AssertionError("job [" + jobName + "] did not reach " + expected + " within " + timeoutMs
                + "ms, current state=" + state + ", lastError=" + module.jobManager().require(jobName).lastError());
    }

    DbSyncerModule module() {
        return module;
    }

    Connection duckDb() {
        return duckDb;
    }

    /**
     * 作业刚进入 FAILED/STOPPED 时上一轮的线程可能还在收尾，start 会拒绝（"retry later"，HTTP 接口也一样）：
     * 最多重试 10 秒。
     */
    void startJob(String name, boolean resync) {
        long deadline = System.currentTimeMillis() + 10_000;
        while (true) {
            try {
                module.jobManager().start(name, resync);
                return;
            } catch (IllegalStateException e) {
                if (!String.valueOf(e.getMessage()).contains("retry later")
                        || System.currentTimeMillis() > deadline) {
                    throw e;
                }
                sleep(200);
            }
        }
    }

    /** 等作业进入指定状态；超时直接失败并带上最近的 lastError。 */
    void awaitState(String jobName, String expected, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            String state = module.jobManager().require(jobName).state().name();
            if (expected.equals(state)) {
                return;
            }
            if ("FAILED".equals(state) || "PAUSED".equals(state)) {
                throw new AssertionError("job [" + jobName + "] entered " + state + " instead of "
                        + expected + ": " + module.jobManager().require(jobName).lastError());
            }
            sleep(100);
        }
        throw new AssertionError("job [" + jobName + "] did not reach " + expected + " within "
                + timeoutMs + "ms, current state=" + module.jobManager().require(jobName).state());
    }

    /** 允许抛受检异常的轮询条件。 */
    @FunctionalInterface
    interface Check {
        boolean ok() throws Exception;
    }

    /** 轮询直到条件成立；用于等一次 flush 落到目标库。 */
    void await(String description, long timeoutMs, Check condition) {
        long start = System.currentTimeMillis();
        long deadline = start + timeoutMs;
        Throwable last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (condition.ok()) {
                    System.out.println("[IT] " + description + " ok after "
                            + (System.currentTimeMillis() - start) + "ms");
                    return;
                }
            } catch (Exception e) {
                last = e;
            }
            sleep(100);
        }
        throw new AssertionError("condition not met within " + timeoutMs + "ms: " + description, last);
    }

    /** 模拟本节点失去集群写者身份：作业不 flush、不写状态就停下，再关掉目标库（释放 DuckLake 文件）。 */
    void demote() throws SQLException {
        module.stopForDemotion();
        duckDb.close();
    }

    @Override
    public void close() {
        try {
            module.stop();
        } finally {
            try {
                if (!duckDb.isClosed()) {
                    duckDb.close();
                }
            } catch (SQLException e) {
                throw new IllegalStateException("cannot close verification connection", e);
            } finally {
                try {
                    Files.deleteIfExists(configFile);
                } catch (IOException e) {
                    System.out.println("[IT] cannot delete " + configFile + ": " + e.getMessage());
                }
            }
        }
    }

    // ------------------------------------------------------------------ SQL helpers

    static Connection connect(String url, String user, String password) throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    static int queryInt(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getInt(1) : 0;
        }
    }

    static String queryString(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    static boolean tableExists(Connection connection, String catalog, String schema, String table)
            throws SQLException {
        String sql = "SELECT count(*) FROM information_schema.tables WHERE table_catalog='"
                + catalog + "' AND table_schema='" + schema + "' AND table_name='" + table + "'";
        return queryInt(connection, sql) > 0;
    }

    static boolean columnExists(Connection connection, String schema, String table, String column)
            throws SQLException {
        String sql = "SELECT count(*) FROM information_schema.columns WHERE table_schema='"
                + schema + "' AND table_name='" + table + "' AND column_name='" + column + "'";
        return queryInt(connection, sql) > 0;
    }

    static String suffix() {
        return Long.toString(System.nanoTime() % 1_000_000L);
    }

    static int intProperty(String name, int fallback) {
        return Integer.parseInt(property(name, String.valueOf(fallback)));
    }

    static String property(String name, String fallback) {
        String value = System.getProperty(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted", e);
        }
    }
}
