package org.slackerdb.dbproxy.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.common.utils.Utils;
import org.slackerdb.dbproxy.server.ProxyInstance;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 代理侧"启动包缺少 database"的协议契约测试（裸 socket，直接看 PG 线上的字节）。
 *
 * <p><b>本用例的存在理由</b>：改造前 {@code PostgresProxyServerHandler} 遇到没有 database 的
 * 启动包时直接 {@code return} —— 既不回复也不关闭。客户端表现为"连上了但没有任何反应"，
 * 一直挂到空闲超时，极难排查。</p>
 *
 * <p>修复后与 dbserver 行为对齐：回一个 {@code ErrorResponse(SLACKERDB-00001)} 然后关闭连接。
 * 这里的判据是"**客户端必须能收到明确的错误**"，而不仅仅是"连接最终会关闭"——
 * 后者在修复前也会因为空闲超时而满足，无法区分两种实现。</p>
 */
public class ProxyStartupContractTest {

    private static ProxyInstance proxyInstance;
    private static int proxyPort;

    @BeforeAll
    static void initAll() throws Exception {
        org.slackerdb.dbproxy.configuration.ServerConfiguration cfg =
                new org.slackerdb.dbproxy.configuration.ServerConfiguration();
        cfg.setPort(0);
        cfg.setLog_level("INFO");
        proxyInstance = new ProxyInstance(cfg);
        proxyInstance.start();
        proxyPort = cfg.getPort();

        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline && !proxyInstance.instanceState.equalsIgnoreCase("RUNNING")) {
            Thread.sleep(50);
        }
        assert proxyInstance.instanceState.equalsIgnoreCase("RUNNING") : "代理未启动，用例无效";
    }

    @AfterAll
    static void tearDownAll() {
        if (proxyInstance != null) {
            proxyInstance.stop();
        }
    }

    /**
     * 构造一个 StartupMessage。
     *
     * @param database 为 null 时不写入 database 参数；否则写入给定值（可为空串）
     */
    private static byte[] startupPacket(String user, String database) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeInt32(body, 196608);            // 协议版本 3.0
        writeCString(body, "user");
        writeCString(body, user == null ? "test" : user);
        if (database != null) {
            writeCString(body, "database");
            writeCString(body, database);
        }
        body.write(0);                       // 参数结束标记

        byte[] bodyBytes = body.toByteArray();
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        writeInt32(packet, bodyBytes.length + 4);
        packet.writeBytes(bodyBytes);
        return packet.toByteArray();
    }

    private static void writeInt32(ByteArrayOutputStream out, int value) {
        out.writeBytes(Utils.int32ToBytes(value));
    }

    private static void writeCString(ByteArrayOutputStream out, String value) {
        out.writeBytes(value.getBytes(StandardCharsets.UTF_8));
        out.write(0);
    }

    /** 从 socket 读取一个完整的 PG 报文（类型字节 + Int32 长度 + 正文）。 */
    private static byte[] readFrame(InputStream in) throws Exception {
        int type = in.read();
        if (type == -1) {
            return null;
        }
        byte[] lenBytes = readFully(in, 4);
        int len = Utils.bytesToInt32(lenBytes);
        if (len < 4) {
            throw new IllegalStateException("非法报文长度：" + len);
        }
        byte[] body = readFully(in, len - 4);
        byte[] frame = new byte[1 + len];
        frame[0] = (byte) type;
        System.arraycopy(lenBytes, 0, frame, 1, 4);
        System.arraycopy(body, 0, frame, 5, body.length);
        return frame;
    }

    private static byte[] readFully(InputStream in, int length) throws Exception {
        byte[] buffer = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(buffer, offset, length - offset);
            if (read == -1) {
                throw new IllegalStateException("连接在报文结束前被关闭（已读 " + offset + "/" + length + " 字节）");
            }
            offset += read;
        }
        return buffer;
    }

    /** 解析 ErrorResponse 报文的字段（'S' 严重级别、'C' 错误码、'M' 错误消息）。 */
    private static Map<Character, String> parseErrorFields(byte[] frame) {
        Map<Character, String> fields = new LinkedHashMap<>();
        int pos = 5;                                  // 跳过类型字节 + 长度
        while (pos < frame.length && frame[pos] != 0) {
            char fieldType = (char) (frame[pos] & 0xFF);
            pos++;
            int start = pos;
            while (pos < frame.length && frame[pos] != 0) {
                pos++;
            }
            fields.put(fieldType, new String(frame, start, pos - start, StandardCharsets.UTF_8));
            pos++;                                    // 跳过字段结束的 0
        }
        return fields;
    }

    /** 发送启动包，返回服务端回的第一个报文；超时（客户端挂住）会抛出 SocketTimeoutException。 */
    private static byte[] sendStartup(byte[] packet) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", proxyPort), 5_000);
            socket.setSoTimeout(5_000);               // 修复前这里会超时，正是"客户端挂住"的表现
            socket.getOutputStream().write(packet);
            socket.getOutputStream().flush();
            return readFrame(socket.getInputStream());
        }
    }

    /**
     * 核心用例：启动包里没有 database 时，必须收到明确的 ErrorResponse 而不是挂住。
     */
    @Test
    void startupWithoutDatabaseGetsExplicitError() throws Exception {
        long startedAt = System.currentTimeMillis();
        byte[] frame = sendStartup(startupPacket("test", null));
        long elapsed = System.currentTimeMillis() - startedAt;

        assert frame != null
                : "服务端没有回复任何内容就关闭了连接（应回 ErrorResponse），耗时 " + elapsed + "ms";
        assert frame[0] == 'E'
                : "期望 ErrorResponse('E')，实际首字节=" + (char) frame[0];

        Map<Character, String> fields = parseErrorFields(frame);
        assert fields.containsKey('M') : "ErrorResponse 缺少消息字段 'M'";
        assert fields.get('M').contains("alias") || fields.get('M').contains("Database")
                : "错误消息没有说明原因：" + fields.get('M');
    }

    /** database 为空串时同样必须被明确拒绝（否则无法选路）。 */
    @Test
    void startupWithEmptyDatabaseGetsExplicitError() throws Exception {
        byte[] frame = sendStartup(startupPacket("test", ""));

        assert frame != null : "database 为空串时服务端没有回复任何内容";
        assert frame[0] == 'E' : "期望 ErrorResponse('E')，实际首字节=" + (char) frame[0];

        Map<Character, String> fields = parseErrorFields(frame);
        assert fields.containsKey('M') : "ErrorResponse 缺少消息字段 'M'";
    }

    /**
     * 未知别名同样必须收到明确错误（回归：确保这次改动没有破坏原有分支，
     * 也没有因为"先关闭后写"而丢掉错误响应）。
     */
    @Test
    void startupWithUnknownDatabaseGetsExplicitError() throws Exception {
        byte[] frame = sendStartup(startupPacket("test", "no_such_alias"));

        assert frame != null : "未知别名时服务端没有回复任何内容";
        assert frame[0] == 'E' : "期望 ErrorResponse('E')，实际首字节=" + (char) frame[0];

        Map<Character, String> fields = parseErrorFields(frame);
        assert fields.containsKey('M') : "ErrorResponse 缺少消息字段 'M'";
        assert fields.get('M').contains("no_such_alias")
                : "错误消息里没有带上请求的库名：" + fields.get('M');
    }

    /** 两次请求都必须收到错误响应，说明错误路径不会残留状态。 */
    @Test
    void repeatedRejectedStartupsBothGetError() throws Exception {
        for (int i = 0; i < 2; i++) {
            byte[] frame = sendStartup(startupPacket("test", null));
            assert frame != null && frame[0] == 'E'
                    : "第 " + (i + 1) + " 次被拒的连接没有收到 ErrorResponse";
        }
    }
}
