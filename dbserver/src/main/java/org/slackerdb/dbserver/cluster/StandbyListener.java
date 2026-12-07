package org.slackerdb.dbserver.cluster;

import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;

/**
 * 非主节点（StandBy、挂载中、降级中）在 PG 端口上的监听。
 *
 * <p>M2：对每个连接回 {@code FATAL 57P03 cannot_connect_now}，消息里带上当前主节点地址
 * （如果知道），客户端用 JDBC 多主机串即可换到下一个节点。M3 把这里换成按连接转发到主节点。</p>
 *
 * <p>只处理握手阶段：SSLRequest / GSSENCRequest 回 {@code N}，CancelRequest 直接关闭，
 * StartupMessage 回错误后关闭。</p>
 */
final class StandbyListener implements AutoCloseable {

    private static final int SSL_REQUEST = 80877103;
    private static final int GSSENC_REQUEST = 80877104;
    private static final int CANCEL_REQUEST = 80877102;
    private static final int HANDSHAKE_TIMEOUT_MS = 5000;

    private final ServerSocket server;
    private final Supplier<String> leaderAddress;
    private final Logger logger;
    private final Thread acceptor;

    StandbyListener(String bindHost, int port, Supplier<String> leaderAddress, Logger logger) throws IOException {
        this.leaderAddress = leaderAddress;
        this.logger = logger;
        this.server = new ServerSocket();
        this.server.setReuseAddress(true);
        this.server.bind(new InetSocketAddress(bindHost, port));
        this.acceptor = Thread.ofPlatform().daemon().name("cluster-standby-" + port).start(this::acceptLoop);
        logger.info("[CLUSTER] Standby listener opened at {}:{}.", bindHost, port);
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            Socket socket;
            try {
                socket = server.accept();
            } catch (IOException e) {
                if (!server.isClosed()) {
                    logger.warn("[CLUSTER] Standby listener accept failed: {}", e.getMessage());
                }
                continue;
            }
            Thread.ofVirtual().start(() -> handle(socket));
        }
    }

    private void handle(Socket socket) {
        try (socket) {
            socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            while (true) {
                int length = in.readInt();
                if (length < 8 || length > 10_000) {
                    return;
                }
                int code = in.readInt();
                in.skipNBytes(length - 8L);
                if (code == SSL_REQUEST || code == GSSENC_REQUEST) {
                    out.write('N');
                    out.flush();
                    continue;
                }
                if (code == CANCEL_REQUEST) {
                    return;
                }
                String leader = leaderAddress.get();
                String message = leader == null
                        ? "this node is not the primary and no primary is known yet; retry shortly"
                        : "this node is not the primary; the primary is " + leader;
                out.write(errorResponse("FATAL", "57P03", message));
                out.flush();
                return;
            }
        } catch (SocketException ignored) {
            // 客户端先断开
        } catch (IOException e) {
            logger.debug("[CLUSTER] Standby handshake failed: {}", e.getMessage());
        }
    }

    static byte[] errorResponse(String severity, String code, String message) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        field(body, 'S', severity);
        field(body, 'V', severity);
        field(body, 'C', code);
        field(body, 'M', message);
        body.write(0);
        byte[] b = body.toByteArray();
        ByteArrayOutputStream msg = new ByteArrayOutputStream();
        msg.write('E');
        int len = b.length + 4;
        msg.write(len >>> 24);
        msg.write(len >>> 16);
        msg.write(len >>> 8);
        msg.write(len);
        msg.writeBytes(b);
        return msg.toByteArray();
    }

    private static void field(ByteArrayOutputStream out, char type, String value) {
        out.write(type);
        out.writeBytes(value.getBytes(StandardCharsets.UTF_8));
        out.write(0);
    }

    @Override
    public void close() {
        try {
            server.close();
        } catch (IOException ignored) {
        }
        try {
            acceptor.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
