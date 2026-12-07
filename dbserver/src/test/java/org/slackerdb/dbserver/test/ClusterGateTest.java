package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 集群闸门（{@link DBInstance#setClusterGate}）的语义：{@code 57P03} 对客户端意味着「这条语句没有执行」，
 * 所以闸门只能拦截会开始执行的报文。
 *
 * <p>回归 M5 的两条 PHANTOM：JDBC 把 COMMIT 作为 Parse/Bind/Execute/Sync 一次发出；主节点在执行 COMMIT 时被暂停，
 * 恢复时租约已过期，闸门拦下了 Sync 并回 57P03——而 Execute 早已执行、提交已生效。</p>
 *
 * <p>这里直接讲 PG 协议，以便精确控制闸门在哪一条报文上关闭。断言消息用英文。</p>
 */
class ClusterGateTest {
    private static final String DATABASE = "gate";

    private static DBInstance instance;
    private static int port;
    /** 大于等于 0 时，闸门在被询问这么多次之后关闭；小于 0 表示一直开着。 */
    private static final AtomicInteger openFor = new AtomicInteger(-1);

    @BeforeAll
    static void initAll() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPort(0);
        configuration.setData(DATABASE);
        instance = new DBInstance(configuration);
        instance.start();
        port = configuration.getPort();
        instance.setClusterGate(() -> openFor.get() < 0 || openFor.getAndDecrement() > 0);
        try (Connection c = DriverManager.getConnection(url(), "", ""); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE gate_t(v INTEGER)");
        }
    }

    @AfterAll
    static void tearDownAll() {
        if (instance != null) {
            instance.stop();
        }
    }

    @Test
    @DisplayName("COMMIT 已执行后闸门关闭：Sync 放行，客户端收到 COMMIT 的正常应答；下一条语句才回 57P03")
    void anExecutedCommitIsAcknowledged() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            DataInputStream in = new DataInputStream(socket.getInputStream());
            startup(out);
            readUntilReady(in);
            query(out, "BEGIN");
            readUntilReady(in);
            query(out, "INSERT INTO gate_t VALUES (7)");
            readUntilReady(in);

            // Parse、Bind、Execute 时闸门开着，之后关闭（主节点恢复时发现租约已过期）
            openFor.set(3);
            ByteArrayOutputStream batch = new ByteArrayOutputStream();
            DataOutputStream b = new DataOutputStream(batch);
            message(b, 'P', cstring("") + cstring("COMMIT"), new byte[]{0, 0});
            message(b, 'B', cstring("") + cstring(""), new byte[]{0, 0, 0, 0, 0, 0});
            message(b, 'E', cstring(""), new byte[]{0, 0, 0, 0});
            message(b, 'S', "", new byte[0]);
            out.write(batch.toByteArray());
            out.flush();

            List<Character> replies = readUntilReady(in);
            assertTrue(replies.contains('C'), "COMMIT must complete: " + replies);
            assertTrue(!replies.contains('E'), "an executed COMMIT must not be answered with an error: " + replies);

            // 下一条会执行的报文被拦下
            query(out, "SELECT 1");
            String sqlState = readError(in);
            assertEquals("57P03", sqlState, "the next statement must be refused with 57P03");
        } finally {
            openFor.set(-1);
        }

        try (Connection c = DriverManager.getConnection(url(), "", "");
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT count(*) FROM gate_t WHERE v = 7")) {
            assertTrue(rs.next());
            assertEquals(1, rs.getInt(1), "the acknowledged COMMIT must have taken effect");
        }
    }

    @Test
    @DisplayName("闸门在 Execute 之前关闭：COMMIT 未执行，回 57P03，事务未生效")
    void aRefusedCommitDoesNotTakeEffect() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            DataInputStream in = new DataInputStream(socket.getInputStream());
            startup(out);
            readUntilReady(in);
            query(out, "BEGIN");
            readUntilReady(in);
            query(out, "INSERT INTO gate_t VALUES (8)");
            readUntilReady(in);

            // Parse、Bind 时闸门开着，Execute 时已关闭
            openFor.set(2);
            ByteArrayOutputStream batch = new ByteArrayOutputStream();
            DataOutputStream b = new DataOutputStream(batch);
            message(b, 'P', cstring("") + cstring("COMMIT"), new byte[]{0, 0});
            message(b, 'B', cstring("") + cstring(""), new byte[]{0, 0, 0, 0, 0, 0});
            message(b, 'E', cstring(""), new byte[]{0, 0, 0, 0});
            message(b, 'S', "", new byte[0]);
            out.write(batch.toByteArray());
            out.flush();
            assertEquals("57P03", readError(in), "a COMMIT refused before Execute must get 57P03");
        } finally {
            openFor.set(-1);
        }

        try (Connection c = DriverManager.getConnection(url(), "", "");
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT count(*) FROM gate_t WHERE v = 8")) {
            assertTrue(rs.next());
            assertEquals(0, rs.getInt(1), "a COMMIT refused with 57P03 must not take effect");
        }
    }

    // ------------------------------------------------------------------ protocol helpers

    private static String url() {
        return "jdbc:postgresql://127.0.0.1:" + port + "/" + DATABASE;
    }

    private static String cstring(String s) {
        return s + "\0";
    }

    private static void message(DataOutputStream out, char type, String text, byte[] tail) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        out.writeByte(type);
        out.writeInt(4 + body.length + tail.length);
        out.write(body);
        out.write(tail);
    }

    private static void startup(DataOutputStream out) throws IOException {
        byte[] params = (cstring("user") + cstring("u") + cstring("database") + cstring(DATABASE) + "\0")
                .getBytes(StandardCharsets.UTF_8);
        out.writeInt(8 + params.length);
        out.writeInt(196608);
        out.write(params);
        out.flush();
    }

    private static void query(DataOutputStream out, String sql) throws IOException {
        message(out, 'Q', cstring(sql), new byte[0]);
        out.flush();
    }

    /** 读到 ReadyForQuery 为止，返回途中各报文的类型。 */
    private static List<Character> readUntilReady(DataInputStream in) throws IOException {
        List<Character> types = new ArrayList<>();
        while (true) {
            char type = (char) in.readUnsignedByte();
            byte[] body = new byte[in.readInt() - 4];
            in.readFully(body);
            types.add(type);
            if (type == 'Z') {
                return types;
            }
        }
    }

    /** 读到 ErrorResponse 为止，返回它的 SQLSTATE。 */
    private static String readError(DataInputStream in) throws IOException {
        while (true) {
            char type = (char) in.readUnsignedByte();
            byte[] body = new byte[in.readInt() - 4];
            in.readFully(body);
            if (type == 'E') {
                int pos = 0;
                while (pos < body.length && body[pos] != 0) {
                    char field = (char) body[pos++];
                    int end = pos;
                    while (body[end] != 0) {
                        end++;
                    }
                    if (field == 'C') {
                        return new String(body, pos, end - pos, StandardCharsets.US_ASCII);
                    }
                    pos = end + 1;
                }
                return "";
            }
        }
    }
}
