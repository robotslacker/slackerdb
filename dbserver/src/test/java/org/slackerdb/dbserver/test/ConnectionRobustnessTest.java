package org.slackerdb.dbserver.test;

import io.netty.buffer.PooledByteBufAllocator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.common.utils.Sleeper;
import org.slackerdb.common.utils.Utils;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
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
 * 连接层健壮性回归（代码审计 Top-10 中的 #1、#4、#6）。
 *
 * <ul>
 *   <li><b>慢客户端背压</b>：客户端停止读取时，结果集不能全部堆进 Netty 出站缓冲（堆外内存）。</li>
 *   <li><b>空闲超时不误杀长查询</b>：执行时间超过 {@code client_timeout} 的查询结束后，连接仍可用。</li>
 *   <li><b>真正空闲的连接仍会被断开</b>：上一条修复不能把空闲检测整个关掉。</li>
 *   <li><b>客户端断开后会话被回收</b>：连接池里的连接被归还。</li>
 * </ul>
 *
 * <p>为了让空闲相关用例在几秒内完成，本类的实例把 {@code client_timeout} 设为 {@value #CLIENT_TIMEOUT_SECONDS} 秒。</p>
 */
public class ConnectionRobustnessTest {

    private static final int CLIENT_TIMEOUT_SECONDS = 2;
    private static final String DATABASE = "robust";

    /** 背压判据：客户端停读期间新增的池化堆外内存上限。修复前会涨到数百 MB。 */
    private static final long MAX_BUFFERED_BYTES = 64L * 1024 * 1024;

    private static DBInstance dbInstance;
    private static int dbPort;

    @BeforeAll
    static void initAll() throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setData(DATABASE);
        cfg.setSqlHistory("OFF");
        cfg.setLog_level("INFO");
        cfg.setClient_timeout(CLIENT_TIMEOUT_SECONDS);
        dbInstance = new DBInstance(cfg);
        dbInstance.start();
        dbPort = cfg.getPort();
    }

    @AfterAll
    static void tearDownAll() {
        if (dbInstance != null) {
            dbInstance.stop();
        }
    }

    @Test
    void slowClientDoesNotBufferWholeResultSet() throws Exception {
        long before = usedDirectMemory();
        long peak = 0;
        try (RawPgClient client = new RawPgClient(dbPort, DATABASE)) {
            // 约 300MB 的文本结果；客户端发完查询后一个字节都不读
            client.sendQuery("select repeat('x', 1000) as c from range(300000)");
            long deadline = System.currentTimeMillis() + 1_500;
            while (System.currentTimeMillis() < deadline) {
                peak = Math.max(peak, usedDirectMemory() - before);
                Sleeper.sleep(50);
            }
        }
        assertTrue(peak < MAX_BUFFERED_BYTES,
                "server buffered " + (peak >> 20) + " MB for a client that is not reading");
        waitForSessionCount(0);
    }

    /** 长查询的时长：client_timeout 的 3 倍，确保空闲检测在查询执行期间至少触发过一次。 */
    private static final long LONG_QUERY_MILLIS = CLIENT_TIMEOUT_SECONDS * 3 * 1000L;

    @Test
    void queryLongerThanClientTimeoutKeepsConnection() throws Exception {
        try (RawPgClient client = new RawPgClient(dbPort, DATABASE)) {
            client.setReadTimeoutMillis((int) (LONG_QUERY_MILLIS + 30_000));
            long start = System.currentTimeMillis();
            // 以前用 range(700000) × range(700000) 的笛卡尔积制造长查询，时长取决于机器：
            // 快机器上不到 client_timeout 就结束（用例被 assume 跳过），慢机器上超过 120 秒读超时（用例失败），
            // 所以被 @Disabled 了。DuckDB 自带的 sleep_ms 给出与机器无关的确定时长，执行期间连接上同样没有任何流量。
            char first = client.query("select sleep_ms(" + LONG_QUERY_MILLIS + ") as s");
            long elapsed = System.currentTimeMillis() - start;
            assertEquals('T', first, "long query should return rows");
            assertTrue(elapsed >= LONG_QUERY_MILLIS,
                    "query finished in " + elapsed + " ms, before sleeping " + LONG_QUERY_MILLIS + " ms");

            // 修复前：排在长查询后面的空闲事件在这里把连接断开（并回滚会话）
            assertEquals('T', client.query("select 1"), "connection must survive a long query");
        }
    }

    @Test
    void idleConnectionIsStillClosed() throws Exception {
        try (RawPgClient client = new RawPgClient(dbPort, DATABASE)) {
            client.setReadTimeoutMillis((CLIENT_TIMEOUT_SECONDS * 3 + 2) * 1000);
            assertTrue(client.waitForServerClose(), "idle connection should be closed by the server");
        }
    }

    // ------------------------------------------------------------------ helpers

    private static long usedDirectMemory() {
        return PooledByteBufAllocator.DEFAULT.metric().usedDirectMemory();
    }

    private static void waitForSessionCount(int expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && dbInstance.dbSessions.size() != expected) {
            Sleeper.sleep(100);
        }
        assertEquals(expected, dbInstance.dbSessions.size(), "sessions left after client disconnect");
        assertEquals(0, dbInstance.dbDataSourcePool.getUsedConnectionPoolSize(), "leaked pooled connections");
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
