package org.slackerdb.dbproxy.test;

import io.netty.buffer.PooledByteBufAllocator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.common.utils.Sleeper;
import org.slackerdb.common.utils.Utils;
import org.slackerdb.dbproxy.server.ProxyInstance;
import org.slackerdb.dbserver.server.DBInstance;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 代理连接生命周期与背压回归（代码审计 Top-10 中的 #2、#3、#4）。
 *
 * <ul>
 *   <li>客户端断开后，代理必须关闭对应的上游连接，后端会话立即回收（而不是等后端 600 秒空闲超时）。</li>
 *   <li>客户端停止读取时，代理不能把后端吐出的结果集全部堆在内存里。</li>
 *   <li>代理自己的空闲超时不能在长查询执行中途把客户端断开。</li>
 * </ul>
 */
public class ProxyConnectionRobustnessTest {

    private static final String DATABASE = "proxyrobust";
    private static final int PROXY_CLIENT_TIMEOUT_SECONDS = 2;
    private static final long MAX_BUFFERED_BYTES = 64L * 1024 * 1024;

    private static ProxyInstance proxyInstance;
    private static DBInstance dbInstance;
    private static int proxyPort;

    @BeforeAll
    static void initAll() throws Exception {
        org.slackerdb.dbproxy.configuration.ServerConfiguration proxyConfiguration =
                new org.slackerdb.dbproxy.configuration.ServerConfiguration();
        proxyConfiguration.setPort(0);
        proxyConfiguration.setLog_level("INFO");
        proxyConfiguration.setClient_timeout(String.valueOf(PROXY_CLIENT_TIMEOUT_SECONDS));
        proxyInstance = new ProxyInstance(proxyConfiguration);
        proxyInstance.start();
        proxyPort = proxyConfiguration.getPort();
        while (!proxyInstance.instanceState.equalsIgnoreCase("RUNNING")) {
            Sleeper.sleep(50);
        }

        org.slackerdb.dbserver.configuration.ServerConfiguration cfg =
                new org.slackerdb.dbserver.configuration.ServerConfiguration();
        cfg.setPort(0);
        cfg.setData(DATABASE);
        cfg.setSqlHistory("OFF");
        cfg.setLog_level("INFO");
        dbInstance = new DBInstance(cfg);
        dbInstance.start();

        LocalBackendRegistration.register(proxyInstance, dbInstance);
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline && !proxyInstance.proxyTargets.containsKey(DATABASE)) {
            Sleeper.sleep(100);
        }
        assertTrue(proxyInstance.proxyTargets.containsKey(DATABASE), "backend not registered, test invalid");
    }

    @AfterAll
    static void tearDownAll() {
        if (dbInstance != null) {
            dbInstance.stop();
        }
        if (proxyInstance != null) {
            proxyInstance.stop();
        }
    }

    @Test
    void clientDisconnectReleasesBackendSession() throws Exception {
        int baseline = dbInstance.dbSessions.size();
        RawPgClient client = new RawPgClient(proxyPort, DATABASE);
        assertEquals('T', client.query("select 1"));
        assertEquals(baseline + 1, dbInstance.dbSessions.size());

        // 不发 Terminate，直接断开（等价于客户端进程被杀）
        client.close();
        waitForSessionCount(baseline, 5_000);
    }

    @Test
    void slowClientDoesNotMakeProxyBufferWholeResultSet() throws Exception {
        int baseline = dbInstance.dbSessions.size();
        long before = usedDirectMemory();
        long peak = 0;
        try (RawPgClient client = new RawPgClient(proxyPort, DATABASE)) {
            client.sendQuery("select repeat('x', 1000) as c from range(300000)");
            long deadline = System.currentTimeMillis() + 1_500;
            while (System.currentTimeMillis() < deadline) {
                peak = Math.max(peak, usedDirectMemory() - before);
                Sleeper.sleep(50);
            }
        }
        assertTrue(peak < MAX_BUFFERED_BYTES,
                "proxy + server buffered " + (peak >> 20) + " MB for a client that is not reading");
        waitForSessionCount(baseline, 10_000);
    }

    /** 长查询的时长：代理 client_timeout 的 3 倍，确保代理的空闲检测在查询执行期间至少触发过一次。 */
    private static final long LONG_QUERY_MILLIS = PROXY_CLIENT_TIMEOUT_SECONDS * 3 * 1000L;

    @Test
    void proxyIdleTimeoutDoesNotCutLongQuery() throws Exception {
        try (RawPgClient client = new RawPgClient(proxyPort, DATABASE)) {
            client.setReadTimeoutMillis((int) (LONG_QUERY_MILLIS + 30_000));
            long start = System.currentTimeMillis();
            // 以前用 range(700000) × range(700000) 的笛卡尔积制造长查询，时长取决于机器：
            // 快机器上不到 client_timeout 就结束（用例被 assume 跳过），慢机器上超过 120 秒读超时（用例失败）。
            // DuckDB 自带的 sleep_ms 给出与机器无关的确定时长，执行期间连接上同样没有任何流量。
            char first = client.query("select sleep_ms(" + LONG_QUERY_MILLIS + ") as s");
            long elapsed = System.currentTimeMillis() - start;
            assertEquals('T', first, "long query through the proxy should return rows");
            assertTrue(elapsed >= LONG_QUERY_MILLIS,
                    "query finished in " + elapsed + " ms, before sleeping " + LONG_QUERY_MILLIS + " ms");
            assertEquals('T', client.query("select 1"));
        }
    }

    // ------------------------------------------------------------------ helpers

    private static long usedDirectMemory() {
        return PooledByteBufAllocator.DEFAULT.metric().usedDirectMemory();
    }

    private static void waitForSessionCount(int expected, long timeoutMillis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline && dbInstance.dbSessions.size() != expected) {
            Sleeper.sleep(100);
        }
        assertEquals(expected, dbInstance.dbSessions.size(),
                "backend session still alive after the client disconnected from the proxy");
    }

    /** 极简 PG v3 线协议客户端：握手 + 简单查询。 */
    static final class RawPgClient implements AutoCloseable {
        private final Socket socket;
        private final DataInputStream in;
        private final OutputStream out;

        RawPgClient(int port, String database) throws IOException {
            socket = new Socket();
            socket.setReceiveBufferSize(16 * 1024);
            socket.connect(new InetSocketAddress("127.0.0.1", port), 5_000);
            socket.setSoTimeout(10_000);
            in = new DataInputStream(socket.getInputStream());
            out = socket.getOutputStream();

            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.writeBytes(Utils.int32ToBytes(196608));
            cstring(body, "user");
            cstring(body, "test");
            cstring(body, "database");
            cstring(body, database);
            body.write(0);
            byte[] bodyBytes = body.toByteArray();
            out.write(Utils.int32ToBytes(bodyBytes.length + 4));
            out.write(bodyBytes);
            out.flush();
            readUntilReady();
        }

        void setReadTimeoutMillis(int millis) throws SocketException {
            socket.setSoTimeout(millis);
        }

        void sendQuery(String sql) throws IOException {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            cstring(body, sql);
            byte[] bodyBytes = body.toByteArray();
            out.write('Q');
            out.write(Utils.int32ToBytes(bodyBytes.length + 4));
            out.write(bodyBytes);
            out.flush();
        }

        /** 执行查询并读到 ReadyForQuery；返回第一条应答的类型（'T' 行描述 / 'C' 命令完成 / 'E' 错误）。 */
        char query(String sql) throws IOException {
            sendQuery(sql);
            return readUntilReady();
        }

        /** 等服务端关闭连接：读到 EOF/连接重置返回 true，读超时返回 false。 */
        boolean waitForServerClose() throws IOException {
            try {
                while (true) {
                    readMessage();
                }
            } catch (EOFException | SocketException closed) {
                return true;
            } catch (SocketTimeoutException timeout) {
                return false;
            }
        }

        private char readUntilReady() throws IOException {
            char first = 0;
            while (true) {
                char type = readMessage();
                if (first == 0) {
                    first = type;
                }
                if (type == 'Z') {
                    return first;
                }
            }
        }

        private char readMessage() throws IOException {
            char type = (char) in.readUnsignedByte();
            int length = in.readInt();
            in.skipNBytes(length - 4);
            return type;
        }

        private static void cstring(ByteArrayOutputStream body, String value) {
            body.writeBytes(value.getBytes(StandardCharsets.UTF_8));
            body.write(0);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
