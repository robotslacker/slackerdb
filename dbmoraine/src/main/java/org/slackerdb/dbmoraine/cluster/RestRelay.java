package org.slackerdb.dbmoraine.cluster;

import org.slackerdb.dbmoraine.lease.LeaderInfo;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * {@code cluster.mode=rest} 下每个节点本机的 REST 中转：只监听 {@code 127.0.0.1}，把每条 TCP 连接原样转到
 * 当前主节点的 REST 端口。
 *
 * <p>非主节点固定挂载 {@code ducklake:rest:http://127.0.0.1:<本端口>/<catalog>}，换主后挂载地址不变，
 * 不用重新挂载。DuckLake 的 REST 客户端在服务端换了进程后可以继续使用同一个挂载（PoC 实测）。</p>
 *
 * <ul>
 *   <li><b>目标</b>：每条新连接建立时从租约取主节点（{@link LeaderInfo}）的 REST 地址。暂无主节点、或主节点没有
 *       REST 地址时直接关闭连接，由 REST 客户端报错，SQL 失败后客户端重试。</li>
 *   <li><b>换主</b>：后台每 {@value #WATCH_INTERVAL_MS} ms 检查一次任期，看到新任期就关闭所有连向旧任期主节点的连接。
 *       HTTP keep-alive 连接因此不会一直连着旧主。</li>
 * </ul>
 *
 * <p>只转发字节，不解析 HTTP；token 等请求头原样经过。每条连接两个虚拟线程。</p>
 */
public final class RestRelay implements AutoCloseable {

    static final long WATCH_INTERVAL_MS = 200;
    private static final int CONNECT_TIMEOUT_MS = 2000;

    private final ServerSocket server;
    private final Supplier<Optional<LeaderInfo>> leader;
    private final Logger logger;
    private final Thread acceptor;
    private final Thread watcher;
    private final Set<Pipe> pipes = ConcurrentHashMap.newKeySet();
    private volatile boolean closed;

    /**
     * @param localPort 本机监听端口，0 表示任选
     * @param leader    当前主节点
     */
    public RestRelay(int localPort, Supplier<Optional<LeaderInfo>> leader, Logger logger) throws IOException {
        this.leader = leader;
        this.logger = logger;
        this.server = new ServerSocket();
        this.server.setReuseAddress(true);
        this.server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), localPort));
        this.acceptor = Thread.ofPlatform().daemon().name("cluster-rest-relay").start(this::acceptLoop);
        this.watcher = Thread.ofPlatform().daemon().name("cluster-rest-relay-watch").start(this::watchLoop);
        logger.info("[CLUSTER] REST relay opened at 127.0.0.1:{}; forwarding to the primary.", port());
    }

    /** 本机实际监听的端口。 */
    public int port() {
        return server.getLocalPort();
    }

    /** 非主节点挂载用的地址（不含 catalog 路径）。 */
    public String baseUrl() {
        return "http://127.0.0.1:" + port();
    }

    int openCount() {
        return pipes.size();
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            Socket socket;
            try {
                socket = server.accept();
            } catch (IOException e) {
                if (!server.isClosed()) {
                    logger.warn("[CLUSTER] REST relay accept failed: {}", e.getMessage());
                }
                continue;
            }
            Thread.ofVirtual().start(() -> handle(socket));
        }
    }

    private void handle(Socket client) {
        Optional<LeaderInfo> target = closed ? Optional.empty()
                : leader.get().filter(l -> ClusterConfig.portOf(l.restAddress()) > 0);
        if (target.isEmpty()) {
            closeQuietly(client);
            return;
        }
        LeaderInfo info = target.get();
        Socket upstream = new Socket();
        try {
            client.setTcpNoDelay(true);
            upstream.setTcpNoDelay(true);
            upstream.connect(new InetSocketAddress(ClusterConfig.hostOf(info.restAddress()),
                    ClusterConfig.portOf(info.restAddress())), CONNECT_TIMEOUT_MS);
        } catch (IOException e) {
            logger.debug("[CLUSTER] REST relay cannot reach {} (term {}): {}", info.restAddress(), info.term(), e.getMessage());
            closeQuietly(upstream);
            closeQuietly(client);
            return;
        }
        Pipe pipe = new Pipe(info.term(), client, upstream);
        pipes.add(pipe);
        if (closed) {
            pipe.close();
            return;
        }
        Thread.ofVirtual().start(() -> pump(pipe, upstream, client));
        pump(pipe, client, upstream);
    }

    private void pump(Pipe pipe, Socket from, Socket to) {
        byte[] buffer = new byte[64 * 1024];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buffer)) >= 0) {
                out.write(buffer, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
            // 任一方向断开即结束整条连接
        } finally {
            pipe.close();
        }
    }

    private void watchLoop() {
        long seenTerm = -1;
        while (!closed) {
            try {
                Thread.sleep(WATCH_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
            long term = leader.get().map(LeaderInfo::term).orElse(-1L);
            if (term > 0 && term != seenTerm) {
                seenTerm = term;
                for (Pipe pipe : pipes) {
                    if (pipe.term != term) {
                        pipe.close();
                    }
                }
            }
        }
    }

    @Override
    public void close() {
        closed = true;
        closeQuietly(server);
        watcher.interrupt();
        for (Pipe pipe : pipes) {
            pipe.close();
        }
    }

    private static void closeQuietly(AutoCloseable c) {
        try {
            c.close();
        } catch (Exception ignored) {
            // 关闭失败不影响后续
        }
    }

    private final class Pipe {
        final long term;
        final Socket client;
        final Socket upstream;

        Pipe(long term, Socket client, Socket upstream) {
            this.term = term;
            this.client = client;
            this.upstream = upstream;
        }

        void close() {
            pipes.remove(this);
            closeQuietly(client);
            closeQuietly(upstream);
        }
    }
}
