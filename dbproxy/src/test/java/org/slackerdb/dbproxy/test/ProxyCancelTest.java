package org.slackerdb.dbproxy.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.PGConnection;
import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.common.utils.Sleeper;
import org.slackerdb.dbproxy.server.ProxyInstance;
import org.slackerdb.dbserver.server.DBInstance;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 经代理的 CancelRequest 端到端验收测试。
 *
 * <p><b>本用例的存在理由</b>：取消报文是"新连接上的首个报文"，既没有 database 也没有别名，
 * 代理无法像普通查询那样按别名选路。改造前它在解码阶段就被静默丢弃（客户端会一直挂到空闲超时），
 * 目标查询则会一直执行到底。</p>
 *
 * <p>修复后代理会在握手期从后端的 BackendKeyData 学到 pid，并在取消到达时按 pid
 * 新建短连接把 16 字节原样回送到正确的上游。</p>
 *
 * <p>判据与 dbserver 侧保持一致：**必须在时间上可区分**。
 * 目标查询自然耗时约 11 秒，取消后必须 5 秒内结束且异常为取消语义。</p>
 */
public class ProxyCancelTest {

    /** 目标查询自然耗时约 11 秒（本机实测），取消必须 5 秒内完成。 */
    private static final long CANCEL_BUDGET_MS = 5_000;

    private static ProxyInstance proxyInstance;
    private static DBInstance dbInstance1;
    private static DBInstance dbInstance2;
    private static int proxyPort;

    @BeforeAll
    static void initAll() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));

        // 启动代理
        org.slackerdb.dbproxy.configuration.ServerConfiguration proxyConfiguration =
                new org.slackerdb.dbproxy.configuration.ServerConfiguration();
        proxyConfiguration.setPort(0);
        proxyConfiguration.setLog_level("INFO");
        proxyInstance = new ProxyInstance(proxyConfiguration);
        proxyInstance.start();
        proxyPort = proxyConfiguration.getPort();

        while (!proxyInstance.instanceState.equalsIgnoreCase("RUNNING")) {
            Sleeper.sleep(50);
        }

        // 启动两个 dbserver，让它们向代理自注册
        org.slackerdb.dbserver.configuration.ServerConfiguration cfg1 =
                new org.slackerdb.dbserver.configuration.ServerConfiguration();
        cfg1.setPort(0);
        cfg1.setData("mem1");
        cfg1.setLog_level("INFO");
        cfg1.setRemoteListener("127.0.0.1:" + proxyPort);
        dbInstance1 = new DBInstance(cfg1);
        dbInstance1.start();

        org.slackerdb.dbserver.configuration.ServerConfiguration cfg2 =
                new org.slackerdb.dbserver.configuration.ServerConfiguration();
        cfg2.setPort(0);
        cfg2.setData("mem2");
        cfg2.setLog_level("INFO");
        cfg2.setRemoteListener("127.0.0.1:" + proxyPort);
        dbInstance2 = new DBInstance(cfg2);
        dbInstance2.start();

        // 等待远程注册完成（dbserver 的注册心跳周期为 10 秒）
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline
                && !(proxyInstance.proxyTarget.containsKey("mem1") && proxyInstance.proxyTarget.containsKey("mem2"))) {
            Sleeper.sleep(200);
        }
        assert proxyInstance.proxyTarget.containsKey("mem1") : "mem1 未注册到代理，用例无效";
        assert proxyInstance.proxyTarget.containsKey("mem2") : "mem2 未注册到代理，用例无效";
    }

    @AfterAll
    static void tearDownAll() {
        if (dbInstance1 != null) {
            dbInstance1.stop();
        }
        if (dbInstance2 != null) {
            dbInstance2.stop();
        }
        if (proxyInstance != null) {
            proxyInstance.stop();
        }
    }

    private static Connection connect(String alias) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + proxyPort + "/" + alias, "", "");
    }

    /** 一条自然耗时约 11 秒的查询（尺寸沿用 dbserver 侧实测标定）。 */
    private static String longQuery() {
        return "SELECT count(*) FROM (SELECT sum(a.i * b.i) FROM range(200000) a(i), range(200000) b(i)) t";
    }

    private static boolean isCancelError(SQLException e) {
        String message = e.getMessage();
        if (message == null) {
            return false;
        }
        String lower = message.toLowerCase();
        return lower.contains("cancel") || lower.contains("interrupt");
    }

    /** 等待基线会话全部建立（取消路由表条目数达到期望值）。 */
    private static void waitRouteSize(int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && proxyInstance.cancelRouter.size() != expected) {
            Thread.sleep(50);
        }
    }

    /**
     * 核心用例：经代理连接时，取消必须真的中断查询。
     *
     * <p>{@link Statement#cancel()} 会在另一条线程上**新建连接向代理**发送 16 字节取消报文，
     * 走的正是本次修复的解码分支与 pid→上游 路由。</p>
     */
    @Test
    void cancelThroughProxyInterruptsRunningQuery() throws Exception {
        try (Connection target = connect("mem1");
             Statement targetStmt = target.createStatement()) {
            waitRouteSize(1);

            AtomicReference<Throwable> failure = new AtomicReference<>();
            long startedAt = System.currentTimeMillis();

            Thread queryThread = new Thread(() -> {
                try (ResultSet rs = targetStmt.executeQuery(longQuery())) {
                    rs.next();
                }
                catch (Throwable t) {
                    failure.set(t);
                }
            }, "proxy-cancel-target");
            queryThread.start();

            Thread.sleep(1_500);
            assert queryThread.isAlive()
                    : "目标查询在 1.5 秒内就结束了，用例无效（查询不够重，无法区分取消是否生效）";

            targetStmt.cancel();

            queryThread.join(CANCEL_BUDGET_MS);
            long elapsed = System.currentTimeMillis() - startedAt;

            assert !queryThread.isAlive()
                    : "经代理取消无效：查询在 " + CANCEL_BUDGET_MS + "ms 后仍在执行（自然耗时约 11s）";

            Throwable thrown = failure.get();
            assert thrown != null
                    : "查询在 " + elapsed + "ms 内结束但没有抛异常，无法判定是取消生效还是提前返回";
            assert thrown instanceof SQLException
                    : "取消后抛出的不是 SQLException：" + thrown;
            assert isCancelError((SQLException) thrown)
                    : "异常看起来不是[语句被取消]：" + thrown.getMessage();

            // 取消不等于断连
            try (Statement verify = target.createStatement();
                 ResultSet rs = verify.executeQuery("SELECT 1")) {
                assert rs.next() && rs.getInt(1) == 1 : "取消之后经代理的连接不可用";
            }
        }

        // 会话关闭后路由必须被摘除
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && proxyInstance.cancelRouter.size() != 0) {
            Thread.sleep(50);
        }
        assert proxyInstance.cancelRouter.size() == 0
                : "会话关闭后取消路由未摘除，残留 " + proxyInstance.cancelRouter.size() + " 条";
    }

    /**
     * {@code setQueryTimeout} 在代理后必须生效（底层等价于定时取消）。
     * 这条用例直接验收"代理后超时完全失效"的原始问题。
     */
    @Test
    void queryTimeoutWorksThroughProxy() throws Exception {
        try (Connection target = connect("mem1");
             Statement stmt = target.createStatement()) {
            waitRouteSize(1);

            stmt.setQueryTimeout(2);

            long startedAt = System.currentTimeMillis();
            try (ResultSet rs = stmt.executeQuery(longQuery())) {
                rs.next();
                throw new AssertionError("查询在 2 秒超时设置下竟然正常完成了，说明超时取消没有生效");
            }
            catch (SQLException e) {
                long elapsed = System.currentTimeMillis() - startedAt;
                // 自然耗时约 11 秒；生效应在 2 秒附近、最迟不超过预算
                assert elapsed < CANCEL_BUDGET_MS + 3_000
                        : "setQueryTimeout(2) 生效太慢：" + elapsed + "ms";
            }
        }
    }

    /** 取消空闲会话必须无害：不报错、连接仍可用、路由表不膨胀。 */
    @Test
    void cancelIdleSessionThroughProxyIsHarmless() throws Exception {
        try (Connection idle = connect("mem2");
             Statement idleStmt = idle.createStatement()) {
            waitRouteSize(1);

            // 以本连接的身份构造取消：经代理发送一次真实的取消（Statement.cancel 作用于空闲语句）
            idleStmt.cancel();

            try (ResultSet rs = idleStmt.executeQuery("SELECT 3")) {
                assert rs.next() && rs.getInt(1) == 3 : "对空闲会话取消之后经代理的连接不可用";
            }
        }
    }

    /** 多别名隔离：用 mem2 连接的 pid 去取消 mem1 上正在跑的查询，必须不产生影响。 */
    @Test
    void cancelIsRoutedToCorrectUpstreamOnly() throws Exception {
        try (Connection target = connect("mem1");
             Connection other = connect("mem2");
             Statement targetStmt = target.createStatement();
             Statement otherStmt = other.createStatement()) {

            waitRouteSize(2);

            // 记录 alias 对应的上游，确保两者确实不同（否则用例无意义）
            assert proxyInstance.proxyTarget.get("mem1").port != proxyInstance.proxyTarget.get("mem2").port
                    : "mem1 与 mem2 指向同一上游，无法验证路由隔离";

            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread queryThread = new Thread(() -> {
                try (ResultSet rs = targetStmt.executeQuery(longQuery())) {
                    rs.next();
                }
                catch (Throwable t) {
                    failure.set(t);
                }
            }, "isolation-target");
            queryThread.start();

            try {
                Thread.sleep(1_500);
                assert queryThread.isAlive() : "目标查询结束太快，用例无效";

                // 对"另一个别名上的会话"发取消（pid 属于 mem2 的会话）
                otherStmt.cancel();

                // 目标查询必须继续执行：1 秒后仍然活着
                Thread.sleep(1_000);
                assert queryThread.isAlive()
                        : "取消被路由到了错误的上游：mem1 上的查询被 mem2 的取消打断了";

                // 收尾：真正取消 mem1 上的查询
                targetStmt.cancel();
                queryThread.join(CANCEL_BUDGET_MS);
                assert !queryThread.isAlive() : "收尾取消失败，查询仍在执行";
            }
            finally {
                targetStmt.cancel();
                queryThread.join(CANCEL_BUDGET_MS);
            }
        }
    }

    /** 取消一个代理不认识的 pid：静默忽略，不影响其他会话与路由表。 */
    @Test
    void cancelUnknownPidThroughProxyIsIgnored() throws Exception {
        try (Connection alive = connect("mem1");
             Statement stmt = alive.createStatement()) {
            waitRouteSize(1);

            byte[] frame = new byte[16];
            System.arraycopy(org.slackerdb.common.utils.Utils.int32ToBytes(16), 0, frame, 0, 4);
            System.arraycopy(org.slackerdb.common.utils.Utils.int32ToBytes(80877102), 0, frame, 4, 4);
            System.arraycopy(org.slackerdb.common.utils.Utils.int32ToBytes(999_999), 0, frame, 8, 4);
            System.arraycopy(org.slackerdb.common.utils.Utils.int32ToBytes(5678), 0, frame, 12, 4);

            try (java.net.Socket socket = new java.net.Socket()) {
                socket.connect(new java.net.InetSocketAddress("127.0.0.1", proxyPort), 5_000);
                socket.setSoTimeout(10_000);
                socket.getOutputStream().write(frame);
                socket.getOutputStream().flush();
                // PG 规范：取消不应有任何响应字节
                assert socket.getInputStream().read() == -1
                        : "取消未知 pid 时代理不应返回任何数据";
            }

            try (ResultSet rs = stmt.executeQuery("SELECT 11")) {
                assert rs.next() && rs.getInt(1) == 11 : "取消未知 pid 影响了其他会话";
            }
        }
    }

    /** 会话断开后，其 pid 对应的取消路由必须被摘除（避免陈旧路由把取消送错上游）。 */
    @Test
    void routeIsRemovedWhenSessionCloses() throws Exception {
        int baseline = proxyInstance.cancelRouter.size();

        try (Connection temp = connect("mem1")) {
            int pid = ((PGConnection) temp).getBackendPID();
            waitRouteSize(baseline + 1);

            assert proxyInstance.cancelRouter.find(pid) != null
                    : "握手后未登记取消路由，pid=" + pid;
        }

        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && proxyInstance.cancelRouter.size() > baseline) {
            Thread.sleep(50);
        }
        assert proxyInstance.cancelRouter.size() == baseline
                : "连接关闭后取消路由未摘除：baseline=" + baseline
                        + " current=" + proxyInstance.cancelRouter.size();
    }
}
