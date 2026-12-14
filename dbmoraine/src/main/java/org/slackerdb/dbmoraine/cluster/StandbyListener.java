package org.slackerdb.dbmoraine.cluster;

import org.slackerdb.dbmoraine.lease.LeaderInfo;
import org.slf4j.Logger;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * 非主节点（StandBy、挂载中、降级中）在 PG 端口上的监听：把每条客户端连接整条转发到当前主节点。
 *
 * <ul>
 *   <li><b>握手</b>：SSLRequest / GSSENCRequest 回 {@code N}（dbserver 不支持加密）；读到 StartupMessage 后，
 *       在其中加上 {@value #FORWARDED_BY} 参数再发给主节点，之后双向原样转发字节。</li>
 *   <li><b>目标</b>：取自租约（{@link LeaderInfo}），只转发给「持有者不是自己」的节点。暂时没有可用主节点时
 *       最多等 {@code leaderWait}，仍没有就回 {@code FATAL 57P03}。目标对握手回 {@code 57P03}（它已不是或还不是主节点）
 *       也算「暂无可用主节点」，继续等。目标连不上、而它的租约刚续过（{@value #LIVE_LEASE_MS} ms 内）时，主节点活着、
 *       只是本节点到不了它，再等也不会换主，立即回 {@code 57P03}，让多主机串的客户端换下一个节点。</li>
 *   <li><b>不连环转发</b>：带 {@value #FORWARDED_BY} 的连接说明发起方把本节点当作主节点，而本节点不是，
 *       直接回 {@code 57P03}，不再转发，避免各节点租约视图不一致时形成环路。</li>
 *   <li><b>换主</b>：后台每 {@value #WATCH_INTERVAL_MS} ms 检查一次，看到新任期就关闭所有连向旧任期主节点的连接；
 *       客户端看到的是连接断开，重连后接到新主。转发的请求不在新主上重发。</li>
 *   <li><b>取消</b>：握手期从主节点回的 BackendKeyData 记下 pid，CancelRequest 按 pid 送回该连接的主节点，
 *       且只在该任期仍是当前任期时才送，避免新主上同号会话被误取消。</li>
 *   <li><b>转成员</b>：{@link #stopAccepting()} 只关监听端口、让成员实例接手，
 *       已在转发和正在握手的连接照常连着主节点，直到客户端断开或换主；都结束后监听器自行收尾。
 *       转成主节点或停机时用 {@link #close()}，全部断开。</li>
 * </ul>
 *
 * <p>每条连接两个虚拟线程，阻塞读写，背压由 TCP 自然提供。</p>
 */
public final class StandbyListener implements AutoCloseable {

    /** 转发时加在 StartupMessage 里的参数，值为转发节点的 ID；dbserver 忽略未知参数。 */
    static final String FORWARDED_BY = "slackerdb_forwarded_by";

    private static final int PROTOCOL_3 = 196608;
    private static final int SSL_REQUEST = 80877103;
    private static final int GSSENC_REQUEST = 80877104;
    private static final int CANCEL_REQUEST = 80877102;
    private static final int HANDSHAKE_TIMEOUT_MS = 5000;
    private static final int CONNECT_TIMEOUT_MS = 2000;
    private static final int MAX_STARTUP_LENGTH = 10_000;
    private static final long POLL_MS = 100;
    static final long WATCH_INTERVAL_MS = 200;
    /**
     * 主节点连不上、而租约在这段时间内刚续过：主节点活着，只是本节点到不了它（节点间断网）。
     * 再等也不会换主，立即回 57P03，让多主机串的客户端换下一个节点。续约间隔 1 秒、读取间隔 1 秒，取 2.5 秒。
     */
    static final long LIVE_LEASE_MS = 2_500;
    /** 转发不了而拒绝客户端时，最多每隔这么久记一条 WARN（其间的次数合并进下一条）。 */
    static final long REFUSAL_LOG_INTERVAL_MS = 30_000;

    private final ServerSocket server;
    private final Supplier<Optional<LeaderInfo>> leader;
    /** 本节点读不到租约时的说明（见 {@code LeaseManager.storeTrouble}），读得到时为空。 */
    private final Supplier<Optional<String>> leaseTrouble;
    private final String selfId;
    private final Duration leaderWait;
    private final Logger logger;
    private final Thread acceptor;
    private final Thread watcher;
    private final Set<Forwarded> sessions = ConcurrentHashMap.newKeySet();
    private final Set<Socket> handshaking = ConcurrentHashMap.newKeySet();
    private final Map<Integer, Forwarded> byPid = new ConcurrentHashMap<>();
    private volatile boolean closed;
    /** {@link #stopAccepting()} 之后为 false：不再接受新连接，已有连接转发到结束。 */
    private volatile boolean accepting = true;
    /** 上次记录拒绝的时刻（nanoTime），0 表示自上次恢复以来还没记过。 */
    private final java.util.concurrent.atomic.AtomicLong refusalLoggedNanos = new java.util.concurrent.atomic.AtomicLong();
    /** 上次记录以来被拒绝的连接数。 */
    private final java.util.concurrent.atomic.AtomicLong refusalsSinceLog = new java.util.concurrent.atomic.AtomicLong();
    /** 本轮连续拒绝开始以来的总数，恢复时报告。 */
    private final java.util.concurrent.atomic.AtomicLong refusalsInRow = new java.util.concurrent.atomic.AtomicLong();

    public StandbyListener(String bindHost, int port, Supplier<Optional<LeaderInfo>> leader, String selfId,
                    Duration leaderWait, Logger logger) throws IOException {
        this(bindHost, port, leader, Optional::empty, selfId, leaderWait, logger);
    }

    public StandbyListener(String bindHost, int port, Supplier<Optional<LeaderInfo>> leader,
                    Supplier<Optional<String>> leaseTrouble, String selfId, Duration leaderWait, Logger logger)
            throws IOException {
        this.leader = leader;
        this.leaseTrouble = leaseTrouble;
        this.selfId = selfId;
        this.leaderWait = leaderWait;
        this.logger = logger;
        this.server = new ServerSocket();
        this.server.setReuseAddress(true);
        this.server.bind(new InetSocketAddress(bindHost, port));
        this.acceptor = Thread.ofPlatform().daemon().name("cluster-standby-" + port).start(this::acceptLoop);
        this.watcher = Thread.ofPlatform().daemon().name("cluster-standby-watch-" + port).start(this::watchLoop);
        logger.info("[CLUSTER] Standby listener opened at {}:{}; forwarding to the primary.", bindHost, port);
    }

    /** 本地实际监听的端口（测试用 0 绑定时取实际端口）。 */
    int port() {
        return server.getLocalPort();
    }

    /** 当前转发中的连接数。 */
    int forwardedCount() {
        return sessions.size();
    }

    /** 停止接受后，已有连接都已结束、监听器已收尾。 */
    public boolean drained() {
        return closed;
    }

    /**
     * 本节点转成成员：关闭监听端口，让成员实例监听同一端口；已在转发的连接
     * 和正在握手的连接不断开，继续连着当前主节点，直到客户端断开或换主（换主照常由后台检查断开）。
     * 这些连接都结束后监听器自行收尾。转成主节点或停机时用 {@link #close()}。
     */
    public void stopAccepting() {
        if (closed || !accepting) {
            return;
        }
        accepting = false;
        try {
            server.close();
        } catch (IOException ignored) {
        }
        try {
            acceptor.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int forwarded = sessions.size() + handshaking.size();
        if (forwarded == 0) {
            finishDraining();
        } else {
            logger.info("[CLUSTER] Standby listener stopped accepting; {} forwarded connection(s) stay with the primary until they end.",
                    forwarded);
        }
    }

    private void finishDraining() {
        if (closed) {
            return;
        }
        closed = true;
        watcher.interrupt();
        logger.info("[CLUSTER] Standby listener closed.");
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
            // 接受时就登记，stopAccepting 据此判断还有没有连接要转发
            handshaking.add(socket);
            Thread.ofVirtual().start(() -> handle(socket));
        }
    }

    private void handle(Socket client) {
        boolean handedOff = false;
        try {
            if (closed) {
                return;
            }
            client.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            client.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();
            while (true) {
                int length = in.readInt();
                if (length < 8 || length > MAX_STARTUP_LENGTH) {
                    return;
                }
                int code = in.readInt();
                byte[] body = in.readNBytes(length - 8);
                if (body.length != length - 8) {
                    return;
                }
                if (code == SSL_REQUEST || code == GSSENC_REQUEST) {
                    out.write('N');
                    out.flush();
                    continue;
                }
                if (code == CANCEL_REQUEST) {
                    forwardCancel(body);
                    return;
                }
                if (code != PROTOCOL_3) {
                    reject(out, "08P01", "unsupported frontend protocol " + (code >>> 16) + "." + (code & 0xffff));
                    return;
                }
                Map<String, String> parameters = startupParameters(body);
                String via = parameters.get(FORWARDED_BY);
                if (via != null) {
                    reject(out, "57P03", "node " + selfId + " is not the primary (forwarded here by " + via
                            + ", whose view of the lease is stale); retry shortly");
                    return;
                }
                parameters.put(FORWARDED_BY, selfId);
                Forwarded forwarded = connectToPrimary(client, startupMessage(parameters));
                if (forwarded == null) {
                    return;
                }
                client.setSoTimeout(0);
                sessions.add(forwarded);
                handedOff = true;
                if (closed) {
                    // close() 已遍历过 sessions：本节点正在换角色，不再开始转发
                    forwarded.close();
                    return;
                }
                forwarded.start(in);
                return;
            }
        } catch (EOFException | SocketException ignored) {
            // 客户端先断开
        } catch (IOException e) {
            logger.debug("[CLUSTER] Standby handshake failed: {}", e.getMessage());
        } finally {
            handshaking.remove(client);
            if (!handedOff) {
                closeQuietly(client);
            }
        }
    }

    /**
     * 等到有可用主节点、连上它并发出 StartupMessage；等不到时已向客户端回了错误，返回 null。
     *
     * <p>目标对 StartupMessage 的第一个回复若是 {@code 57P03}，说明它已不是（或还不是）主节点——
     * 例如换主期间本节点的租约视图仍指向刚重启的旧主——此时按「暂无可用主节点」继续等，而不是把错误交给客户端。</p>
     */
    private Forwarded connectToPrimary(Socket client, byte[] startup) throws IOException {
        long deadline = System.nanoTime() + leaderWait.toNanos();
        String problem = "no primary is known";
        Optional<LeaderInfo> current = Optional.empty();
        while (!closed) {
            current = leader.get();
            if (current.isPresent() && selfId.equals(current.get().holder())) {
                problem = "this node is taking over as the primary";
            } else if (current.isPresent()) {
                LeaderInfo target = current.get();
                long remainingMs = Math.max(1, (deadline - System.nanoTime()) / 1_000_000);
                Socket upstream = new Socket();
                try {
                    upstream.connect(socketAddress(target.address()), (int) Math.min(CONNECT_TIMEOUT_MS, remainingMs));
                    upstream.setTcpNoDelay(true);
                    upstream.setSoTimeout((int) Math.min(HANDSHAKE_TIMEOUT_MS, remainingMs));
                    upstream.getOutputStream().write(startup);
                    upstream.getOutputStream().flush();
                    byte[] first = readMessage(new DataInputStream(upstream.getInputStream()));
                    if (first == null) {
                        throw new EOFException("closed before replying");
                    }
                    if (isNotPrimary(first)) {
                        closeQuietly(upstream);
                        problem = "the lease names " + target.holder() + " at " + target.address()
                                + ", which is not the primary (yet)";
                    } else {
                        upstream.setSoTimeout(0);
                        forwardedAgain(target);
                        return new Forwarded(client, upstream, target, first);
                    }
                } catch (IOException | IllegalArgumentException e) {
                    closeQuietly(upstream);
                    if (e instanceof SocketTimeoutException && budgetLimited(remainingMs) && !problem.equals("no primary is known")) {
                        // 超时是因为本次只剩这点预算，不说明主节点不可达：保留上一次的结论（例如「还不是主节点」），
                        // 否则会把客户端误导成「主节点在续约、本节点却连不上」
                    } else {
                        problem = "the primary " + target.holder() + " at " + target.address()
                                + " is unreachable (" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()) + ")";
                        if (target.renewedAgoMillis() < LIVE_LEASE_MS) {
                            // 主节点仍在续约：不是换主，是本节点到不了它
                            problem += " although its lease was renewed " + target.renewedAgoMillis()
                                    + " ms ago; connect to it directly";
                            break;
                        }
                    }
                }
            }
            if (System.nanoTime() >= deadline) {
                break;
            }
            sleep(POLL_MS);
        }
        if (closed) {
            problem = "this node is changing role";
            logger.debug("[CLUSTER] Standby refused a connection: {}", problem);
        } else {
            if (current.isEmpty()) {
                // 集群可能好好的，只是本节点读不到租约（凭据错、到存储的网络断了）：告诉客户端换个节点
                Optional<String> trouble = leaseTrouble.get();
                if (trouble.isPresent()) {
                    problem += ": " + trouble.get();
                }
            }
            refused(problem, current);
        }
        reject(client.getOutputStream(), "57P03", "node " + selfId + " is not the primary and cannot forward: "
                + problem + "; retry shortly");
        return null;
    }

    private void forwardCancel(byte[] body) {
        if (body.length != 8) {
            return;
        }
        int pid = ByteBuffer.wrap(body).getInt();
        Forwarded target = byPid.get(pid);
        Optional<LeaderInfo> current = leader.get();
        if (target == null || current.isEmpty() || current.get().term() != target.term) {
            logger.debug("[CLUSTER] Dropping a cancel for pid {}: no forwarded session in the current term.", pid);
            return;
        }
        try (Socket upstream = new Socket()) {
            upstream.connect(socketAddress(target.address), CONNECT_TIMEOUT_MS);
            ByteBuffer cancel = ByteBuffer.allocate(16).putInt(16).putInt(CANCEL_REQUEST).put(body);
            upstream.getOutputStream().write(cancel.array());
            upstream.getOutputStream().flush();
        } catch (IOException | IllegalArgumentException e) {
            logger.debug("[CLUSTER] Forwarding a cancel to {} failed: {}", target.address, e.getMessage());
        }
    }

    /**
     * 一个客户端因转发不了而被拒绝：记 WARN，带上原因与本节点眼中的主节点，最多每
     * {@link #REFUSAL_LOG_INTERVAL_MS} 一条。拒绝原因原本只回给客户端，客户端先超时就看不到，
     * 节点「活着但不服务」时日志里没有任何线索。
     */
    private void refused(String problem, Optional<LeaderInfo> view) {
        long pending = refusalsSinceLog.incrementAndGet();
        refusalsInRow.incrementAndGet();
        long now = System.nanoTime();
        long last = refusalLoggedNanos.get();
        if (last != 0 && now - last < REFUSAL_LOG_INTERVAL_MS * 1_000_000L) {
            return;
        }
        if (!refusalLoggedNanos.compareAndSet(last, now == 0 ? 1 : now)) {
            return;
        }
        refusalsSinceLog.addAndGet(-pending);
        logger.warn("[CLUSTER] Standby cannot forward, refusing clients with 57P03 ({} since the last report): {}; "
                + "lease view: {}", pending, problem, describe(view));
    }

    /** 转发成功：之前记过拒绝的话，报告恢复。 */
    private void forwardedAgain(LeaderInfo target) {
        if (refusalLoggedNanos.get() == 0) {
            refusalsInRow.set(0);
            refusalsSinceLog.set(0);
            return;
        }
        refusalLoggedNanos.set(0);
        refusalsSinceLog.set(0);
        logger.info("[CLUSTER] Standby forwards again, to {} at {} (term {}), after refusing {} connection(s).",
                target.holder(), target.address(), target.term(), refusalsInRow.getAndSet(0));
    }

    static String describe(Optional<LeaderInfo> view) {
        return view.map(l -> "term " + l.term() + ", holder " + l.holder() + " at " + l.address()
                + ", renewed " + l.renewedAgoMillis() + " ms ago").orElse("no primary");
    }

    /** 看到新任期就断开连向旧任期主节点的连接。看不到主节点（租约读失败、选主中）时不动。 */
    private void watchLoop() {
        while (!closed) {
            sleep(WATCH_INTERVAL_MS);
            if (!accepting && sessions.isEmpty() && handshaking.isEmpty()) {
                finishDraining();
                return;
            }
            Optional<LeaderInfo> current = leader.get();
            if (current.isEmpty()) {
                continue;
            }
            long term = current.get().term();
            for (Forwarded session : sessions) {
                if (session.term != term) {
                    logger.info("[CLUSTER] Closing a connection forwarded to {} (term {}): term {} is current.",
                            session.address, session.term, term);
                    session.close();
                }
            }
        }
    }

    /** 一条转发中的连接。 */
    private final class Forwarded {
        final Socket client;
        final Socket upstream;
        final long term;
        final String address;
        final AtomicBoolean closing = new AtomicBoolean();
        final byte[] firstReply;
        volatile int pid;

        Forwarded(Socket client, Socket upstream, LeaderInfo target, byte[] firstReply) {
            this.client = client;
            this.upstream = upstream;
            this.term = target.term();
            this.address = target.address();
            this.firstReply = firstReply;
        }

        void start(InputStream clientIn) {
            Thread.ofVirtual().start(() -> {
                try {
                    clientIn.transferTo(upstream.getOutputStream());
                } catch (IOException ignored) {
                    // 任一方断开
                } finally {
                    close();
                }
            });
            Thread.ofVirtual().start(() -> {
                try {
                    relayFromPrimary();
                } catch (IOException ignored) {
                    // 任一方断开
                } finally {
                    close();
                }
            });
        }

        /** 握手期逐条转发并记下 BackendKeyData 的 pid，看到第一个 ReadyForQuery 后原样转发。 */
        private void relayFromPrimary() throws IOException {
            DataInputStream in = new DataInputStream(upstream.getInputStream());
            OutputStream out = client.getOutputStream();
            byte[] message = firstReply;
            while (message != null) {
                if (message[0] == 'K' && message.length == 13) {
                    pid = ByteBuffer.wrap(message, 5, 4).getInt();
                    byPid.put(pid, this);
                }
                out.write(message);
                out.flush();
                if (message[0] == 'Z') {
                    in.transferTo(out);
                    return;
                }
                message = readMessage(in);
            }
        }

        void close() {
            if (!closing.compareAndSet(false, true)) {
                return;
            }
            sessions.remove(this);
            if (pid != 0) {
                byPid.remove(pid, this);
            }
            closeQuietly(upstream);
            closeQuietly(client);
        }
    }

    /** 读一条后端消息（类型 + 长度 + 内容）；对端关闭或格式不对时返回 null。 */
    static byte[] readMessage(DataInputStream in) throws IOException {
        int type = in.read();
        if (type < 0) {
            return null;
        }
        int length = in.readInt();
        if (length < 4 || length > 64 * 1024 * 1024) {
            return null;
        }
        byte[] body = in.readNBytes(length - 4);
        if (body.length != length - 4) {
            return null;
        }
        return ByteBuffer.allocate(1 + length).put((byte) type).putInt(length).put(body).array();
    }

    /** 是否是 {@code 57P03}（cannot_connect_now）的 ErrorResponse。 */
    static boolean isNotPrimary(byte[] message) {
        if (message[0] != 'E') {
            return false;
        }
        String body = new String(message, 5, message.length - 5, StandardCharsets.UTF_8);
        return body.startsWith("C57P03\0") || body.contains("\0C57P03\0");
    }

    static Map<String, String> startupParameters(byte[] body) {
        Map<String, String> parameters = new LinkedHashMap<>();
        int start = 0;
        String name = null;
        for (int i = 0; i < body.length; i++) {
            if (body[i] != 0) {
                continue;
            }
            if (i == start && name == null) {
                break;
            }
            String value = new String(body, start, i - start, StandardCharsets.UTF_8);
            if (name == null) {
                name = value;
            } else {
                parameters.put(name, value);
                name = null;
            }
            start = i + 1;
        }
        return parameters;
    }

    static byte[] startupMessage(Map<String, String> parameters) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        parameters.forEach((name, value) -> {
            body.writeBytes(name.getBytes(StandardCharsets.UTF_8));
            body.write(0);
            body.writeBytes(value.getBytes(StandardCharsets.UTF_8));
            body.write(0);
        });
        body.write(0);
        byte[] b = body.toByteArray();
        return ByteBuffer.allocate(8 + b.length).putInt(8 + b.length).putInt(PROTOCOL_3).put(b).array();
    }

    static InetSocketAddress socketAddress(String address) {
        int colon = address == null ? -1 : address.lastIndexOf(':');
        if (colon <= 0 || colon == address.length() - 1) {
            throw new IllegalArgumentException("not a host:port address: " + address);
        }
        String host = address.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        return new InetSocketAddress(host, Integer.parseInt(address.substring(colon + 1)));
    }

    /** 本次尝试的超时是否被剩余预算压短了（比正常的连接或握手超时短）。 */
    private static boolean budgetLimited(long remainingMs) {
        return remainingMs < Math.min(CONNECT_TIMEOUT_MS, HANDSHAKE_TIMEOUT_MS);
    }

    private static void reject(OutputStream out, String code, String message) throws IOException {
        out.write(errorResponse("FATAL", code, message));
        out.flush();
    }

    static byte[] errorResponse(String severity, String code, String message) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        field(body, 'S', severity);
        field(body, 'V', severity);
        field(body, 'C', code);
        field(body, 'M', message);
        body.write(0);
        byte[] b = body.toByteArray();
        return ByteBuffer.allocate(5 + b.length).put((byte) 'E').putInt(4 + b.length).put(b).array();
    }

    private static void field(ByteArrayOutputStream out, char type, String value) {
        out.write(type);
        out.writeBytes(value.getBytes(StandardCharsets.UTF_8));
        out.write(0);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    /** 关闭监听、断开所有转发中的连接与握手中的连接（本节点即将成为主节点或停机）。 */
    @Override
    public void close() {
        boolean wasClosed = closed;
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
        }
        for (Forwarded session : sessions) {
            session.close();
        }
        for (Socket socket : handshaking) {
            closeQuietly(socket);
        }
        watcher.interrupt();
        try {
            acceptor.join(2000);
            watcher.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!wasClosed) {
            logger.info("[CLUSTER] Standby listener closed.");
        }
    }
}
