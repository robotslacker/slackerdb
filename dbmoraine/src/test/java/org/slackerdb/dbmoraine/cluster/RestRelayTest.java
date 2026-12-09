package org.slackerdb.dbmoraine.cluster;

import org.junit.jupiter.api.Test;
import org.slackerdb.dbmoraine.lease.LeaderInfo;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 本机 REST 中转：按租约转到主节点的 REST 地址，换任期时断开连向旧主的连接。 */
class RestRelayTest {

    /** 回显服务：每条连接把收到的字节加上前缀原样写回。 */
    private static ServerSocket echo(String tag) throws IOException {
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(() -> {
            while (!server.isClosed()) {
                try {
                    Socket s = server.accept();
                    Thread.ofVirtual().start(() -> {
                        try (s; InputStream in = s.getInputStream(); OutputStream out = s.getOutputStream()) {
                            int b;
                            while ((b = in.read()) >= 0) {
                                out.write((tag + (char) b).getBytes(StandardCharsets.US_ASCII));
                                out.flush();
                            }
                        } catch (IOException ignored) {
                            // 连接被中转断开
                        }
                    });
                } catch (IOException ignored) {
                    // 服务关闭
                }
            }
        });
        return server;
    }

    private static LeaderInfo leader(long term, ServerSocket rest) {
        return new LeaderInfo(term, "p" + term, "127.0.0.1:5432", 0, "127.0.0.1:" + rest.getLocalPort());
    }

    private static String roundTrip(Socket s, char c) throws IOException {
        s.getOutputStream().write(c);
        s.getOutputStream().flush();
        byte[] reply = s.getInputStream().readNBytes(2);
        return new String(reply, StandardCharsets.US_ASCII);
    }

    @Test
    void connections_follow_the_primary_and_old_ones_close_on_a_new_term() throws Exception {
        try (ServerSocket a = echo("A"); ServerSocket b = echo("B")) {
            AtomicReference<Optional<LeaderInfo>> view = new AtomicReference<>(Optional.of(leader(1, a)));
            try (RestRelay relay = new RestRelay(0, view::get, LoggerFactory.getLogger(RestRelayTest.class));
                 Socket first = new Socket(InetAddress.getLoopbackAddress(), relay.port())) {
                assertTrue(relay.baseUrl().startsWith("http://127.0.0.1:"));
                assertEquals("Ax", roundTrip(first, 'x'));

                view.set(Optional.of(leader(2, b)));
                first.setSoTimeout(5000);
                assertEquals(-1, first.getInputStream().read(), "a connection to the old primary is closed");

                try (Socket second = new Socket(InetAddress.getLoopbackAddress(), relay.port())) {
                    assertEquals("By", roundTrip(second, 'y'));
                }
            }
        }
    }

    @Test
    void without_a_primary_or_its_rest_address_a_connection_is_closed_at_once() throws Exception {
        AtomicReference<Optional<LeaderInfo>> view = new AtomicReference<>(Optional.empty());
        try (RestRelay relay = new RestRelay(0, view::get, LoggerFactory.getLogger(RestRelayTest.class))) {
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), relay.port())) {
                s.setSoTimeout(5000);
                assertEquals(-1, s.getInputStream().read());
            }
            view.set(Optional.of(new LeaderInfo(1, "p1", "127.0.0.1:5432", 0)));
            try (Socket s = new Socket(InetAddress.getLoopbackAddress(), relay.port())) {
                s.setSoTimeout(5000);
                assertEquals(-1, s.getInputStream().read(), "a forward-mode primary has no REST address");
            }
        }
    }
}
