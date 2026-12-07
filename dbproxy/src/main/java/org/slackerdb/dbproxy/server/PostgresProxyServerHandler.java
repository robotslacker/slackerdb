package org.slackerdb.dbproxy.server;

import ch.qos.logback.classic.Logger;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.AttributeKey;
import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.common.utils.SessionId;
import org.slackerdb.dbproxy.message.PostgresMessage;
import org.slackerdb.dbproxy.message.request.AdminClientRequest;
import org.slackerdb.dbproxy.message.request.CancelRequest;
import org.slackerdb.dbproxy.message.request.ProxyRequest;
import org.slackerdb.dbproxy.message.request.SSLRequest;
import org.slackerdb.dbproxy.message.request.StartupRequest;
import org.slackerdb.dbproxy.message.response.ErrorResponse;
import org.slackerdb.dbproxy.message.response.NoticeMessage;
import org.slackerdb.dbproxy.message.response.ProxyResponse;
import org.slackerdb.dbproxy.instance.ObservedInstance;
import org.slackerdb.common.utils.Utils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

public class PostgresProxyServerHandler  extends ChannelInboundHandlerAdapter {
    // 取消转发用的短连接建立超时：上游不可达时不能让事件循环一直等
    private static final int CANCEL_CONNECT_TIMEOUT_MS = 5_000;
    // 数据面建连超时：后端进程已死但端口还在（或防火墙丢包）时，必须给客户端一个明确的失败
    private static final int UPSTREAM_CONNECT_TIMEOUT_MS = 5_000;

    private final Logger logger;
    private Channel outboundChannel;
    private final ProxyInstance proxyInstance;

    // 本会话转发到的上游信息（握手期填充）。
    // 仅由本连接的 EventLoop 线程访问：入向链路的回调与出向链路（同一 EventLoop）的回调，
    // 因此不需要同步。
    private CancelRoute pendingRouteContext;

    // 本会话在转发 StartupMessage 时使用的"上游真实库名"
    private String forwardedDatabase;

    // 握手期选路状态：客户端的 StartupMessage、请求的别名、本次连接可依次尝试的后端（见 connectUpstream）
    private StartupRequest startupRequest;
    private String aliasName;
    private List<ProxyInstance.RouteTarget> candidates = List.of();

    public PostgresProxyServerHandler(Logger pLogger, ProxyInstance proxyInstance)
    {
        super();
        this.logger = pLogger;
        this.proxyInstance = proxyInstance;
    }

    @Override
    public void channelRegistered(ChannelHandlerContext ctx) {
        // 获取远端的 IP 地址和端口号
        InetSocketAddress remoteAddress = (InetSocketAddress) ctx.channel().remoteAddress();

        // 为每个会话创建一个sessionId，记录之前的路由选项。
        // 会话号由代理实例分配（进程内唯一）；旧实现放在 handler 字段里，每条连接都从 1000 开始。
        long sessionId = proxyInstance.nextSessionId();
        ctx.channel().attr(AttributeKey.valueOf("SessionId")).set(sessionId);

        // 不改线程名：事件循环线程被多个连接共享
        logger.trace("[PROXY] Accepted connection from {} (session {})", remoteAddress, sessionId);
    }

    /** 本会话的代理侧会话号（通道属性在 channelRegistered 中写入）。 */
    private long currentSessionId(ChannelHandlerContext ctx) {
        Object value = ctx.channel().attr(AttributeKey.valueOf("SessionId")).get();
        return value instanceof Number ? ((Number) value).longValue() : 0L;
    }

    /**
     * 握手期从后端 BackendKeyData 学到 pid 后，登记"pid → 上游"的取消路由。
     *
     * <p>只在 EventLoop 线程上被调用（出向链路与入向链路共用同一个 EventLoop），
     * 且必须发生在 pendingRouteContext 就绪之后——顺序由 Netty 保证：
     * 入向先 writeAndFlush(StartupMessage)，后端才可能回包。</p>
     */
    void registerRouteFromBackendKeyData(int backendPid, int backendSecret) {
        CancelRoute context = this.pendingRouteContext;
        if (context == null) {
            logger.warn("[PROXY][CANCEL     ] Backend key data received before routing context is ready. pid={}. Cancel will not work for this session.", SessionId.format(backendPid));
            return;
        }

        CancelRoute route = new CancelRoute();
        route.backendPid = backendPid;
        route.backendSecret = backendSecret;
        route.upstreamHost = context.upstreamHost;
        route.upstreamPort = context.upstreamPort;
        route.database = context.database;
        route.alias = context.alias;
        route.clientSessionId = context.clientSessionId;
        route.createdTime = java.time.LocalDateTime.now();

        this.proxyInstance.cancelRouter.register(route);

        // 绑定到出向连接，供连接关闭时精确摘除
        if (this.outboundChannel != null) {
            this.outboundChannel.attr(AttributeKey.valueOf("CancelRoute")).set(route);
        }

        logger.debug("[PROXY][CANCEL     ] Cancel route registered: {}", route);
    }

    /** 出向连接关闭时摘除取消路由（只按 pid 摘除会误删被复用 pid 的新会话映射）。 */
    private void unregisterRoute() {
        if (this.outboundChannel == null) {
            return;
        }
        Object bound = this.outboundChannel.attr(AttributeKey.valueOf("CancelRoute")).get();
        if (bound instanceof CancelRoute route) {
            this.proxyInstance.cancelRouter.unregister(route.backendPid, route.clientSessionId);
            logger.debug("[PROXY][CANCEL     ] Cancel route removed: {}", route);
        }
    }

    /**
     * 回复一个 ErrorResponse 并关闭连接。
     *
     * <p>顺序保证：先把错误响应 writeAndFlush 排入出站队列，再调用 {@code ctx.close()}。
     * Netty 关闭通道时会先写出出站队列中已排入的数据，因此客户端能收到具体错误，
     * 而不是只看到"连接被关闭"。</p>
     */
    private void sendErrorAndClose(ChannelHandlerContext ctx, String errorCode, String errorMessage) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ErrorResponse errorResponse = new ErrorResponse(null);
            errorResponse.setErrorResponse(errorCode, errorMessage);
            errorResponse.process(ctx, null, out);
            PostgresMessage.writeAndFlush(ctx, ErrorResponse.class.getSimpleName(), out, logger);
        }
        catch (IOException ioe) {
            logger.warn("[PROXY][STARTUP    ] Failed to build error response [{}]: {}", errorCode, ioe.getMessage());
            ctx.close();
            return;
        }
        finally {
            try {
                out.close();
            }
            catch (IOException ignored) {
                // ByteArrayOutputStream.close() 不会抛，这里只是保持结构完整
            }
        }

        // 错误响应已排入出站队列，这里关闭连接；
        // 不能改用 writeAndFlush(EMPTY_BUFFER)+CLOSE —— 空 ByteBuf 不是
        // RawMessageEncoder(MessageToByteEncoder<ByteBuffer>) 接受的类型。
        ctx.close();
    }

    /**
     * 连接第 {@code index} 个候选后端并转发 StartupMessage。
     *
     * <p>还有后续候选时，以下三种情况换下一台重试：连不上；连上后在回复任何报文之前就断开；
     * 第一个回复是 {@code 57P03}（cannot_connect_now，例如集群中刚失去主节点身份的节点）。
     * 这些情况下客户端还没有收到任何后端字节，后端也只收到了 StartupMessage，重试不会重复执行任何语句。
     * 最后一台的回复原样交给客户端。</p>
     */
    private void connectUpstream(ChannelHandlerContext ctx, int index) {
        final Channel inboundChannel = ctx.channel();
        if (!inboundChannel.isActive()) {
            return;
        }
        final ProxyInstance.RouteTarget target = candidates.get(index);
        final boolean hasNext = index + 1 < candidates.size();
        final Runnable tryNext = hasNext ? () -> connectUpstream(ctx, index + 1) : null;
        final String upstreamHost = target.host();
        final int upstreamPort = target.port();
        final String upstreamDatabase = target.database();
        try {
            // 构建一个目的转发器
            Bootstrap bootstrap = new Bootstrap();
            bootstrap.group(inboundChannel.eventLoop())
                    .channel(NioSocketChannel.class)
                    // 后端不可达时不能把客户端挂死
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, UPSTREAM_CONNECT_TIMEOUT_MS)
                    .handler(new ChannelInitializer<>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            ch.pipeline().addLast(new OutboundHandler(inboundChannel, logger,
                                    PostgresProxyServerHandler.this, tryNext));
                        }
                    });
            ChannelFuture future = bootstrap.connect(upstreamHost, upstreamPort);

            // 记录握手上下文：后端回 BackendKeyData 时据此登记取消路由。
            // 必须在 writeAndFlush(StartupMessage) 之前设置好（同一个 EventLoop 上顺序执行）。
            CancelRoute routeContext = new CancelRoute();
            routeContext.upstreamHost = upstreamHost;
            routeContext.upstreamPort = upstreamPort;
            routeContext.database = upstreamDatabase;
            routeContext.alias = aliasName;
            routeContext.clientSessionId = this.currentSessionId(ctx);
            this.pendingRouteContext = routeContext;

            // 确保连接成功后，继续处理
            future.addListener((ChannelFutureListener) f -> {
                if (f.isSuccess()) {
                    if (!inboundChannel.isActive()) {
                        // 客户端在上游建连期间已经断开：这条刚建好的上游连接没有主人，必须立刻关掉，
                        // 否则后端会多出一个永远等不到 Startup 的连接，直到它自己的空闲超时。
                        this.pendingRouteContext = null;
                        f.channel().close();
                        return;
                    }
                    outboundChannel = f.channel();

                    // 记录远程端口号，便于日志信息
                    ctx.channel().attr(AttributeKey.valueOf("ForwardTarget"))
                            .set(outboundChannel.remoteAddress().toString());

                    // Startup消息要重新拼接内容, database用新的来覆盖
                    Map<String, String> oldStartupOptions = startupRequest.getStartupOptions();
                    oldStartupOptions.put("database", upstreamDatabase);
                    byte[] newStartupOption = startupRequest.rebuildData();
                    this.forwardedDatabase = upstreamDatabase;

                    // 转发Startup消息
                    ByteBuf byteBuf = Unpooled.buffer();
                    byteBuf.writeBytes(Utils.int32ToBytes(newStartupOption.length + 4));
                    byteBuf.writeBytes(newStartupOption);
                    outboundChannel.writeAndFlush(byteBuf);
                } else {
                    this.pendingRouteContext = null;
                    logger.warn("[PROXY][STARTUP    ] Cannot connect upstream {}:{} for [{}]: {}{}",
                            upstreamHost, upstreamPort, aliasName,
                            f.cause() == null ? "unknown" : f.cause().getMessage(),
                            hasNext ? "; trying the next backend" : "");
                    if (hasNext) {
                        tryNext.run();
                        return;
                    }
                    sendErrorAndClose(ctx, "SLACKERDB-00023",
                            Utils.getMessage("SLACKERDB-00023", aliasName, upstreamHost,
                                    String.valueOf(upstreamPort),
                                    f.cause() == null ? "" : f.cause().getMessage()));
                }
            });
        }
        catch (Exception e)
        {
            this.pendingRouteContext = null;
            String code = e instanceof ServerException se ? se.getErrorCode() : "SLACKERDB-00023";
            sendErrorAndClose(ctx, code, e.getMessage());
        }
    }

    /**
     * 处理取消报文：按 pid 找到上游，新建一条**短连接**把 16 字节原样送达。
     *
     * <p>要点：① 必须新建连接，不能借用正在传输结果的数据通道；
     * ② 不给客户端任何响应字节（PG 规范），处理完直接关闭；
     * ③ 找不到目标（会话已结束等）属正常时序，静默忽略。</p>
     */
    private void handleCancelRequest(ChannelHandlerContext ctx, CancelRequest cancelRequest) {
        final int processId = cancelRequest.processId;
        try {
            CancelRoute route = this.proxyInstance.cancelRouter.find(processId);
            if (route == null) {
                logger.info("[PROXY][CANCEL     ] Cancel request for unknown backend pid [{}] from [{}]. Ignored.",
                        SessionId.format(processId), ctx.channel().remoteAddress());
                return;
            }

            logger.debug("[PROXY][CANCEL     ] Forwarding cancel for pid [{}] to {}:{}/{}",
                    SessionId.format(processId), route.upstreamHost, route.upstreamPort, route.database);

            final byte[] frame = CancelRequest.buildFrame(processId, cancelRequest.secretKey);

            Bootstrap bootstrap = new Bootstrap();
            bootstrap.group(ctx.channel().eventLoop())
                    .channel(NioSocketChannel.class)
                    .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, CANCEL_CONNECT_TIMEOUT_MS)
                    .handler(new ChannelInitializer<>() {
                        @Override
                        protected void initChannel(Channel ch) {
                            ch.pipeline().addLast(new ChannelInboundHandlerAdapter());
                        }
                    });

            ChannelFuture connectFuture = bootstrap.connect(route.upstreamHost, route.upstreamPort);
            connectFuture.addListener((ChannelFutureListener) f -> {
                if (!f.isSuccess()) {
                    // 上游不可达：只记日志，客户端侧仍然是"无响应 + 关闭"
                    logger.warn("[PROXY][CANCEL     ] Failed to connect upstream {}:{} for cancel of pid [{}]. {}",
                            route.upstreamHost, route.upstreamPort, SessionId.format(processId),
                            f.cause() == null ? "" : f.cause().getMessage());
                    return;
                }
                Channel cancelChannel = f.channel();
                ByteBuf buffer = cancelChannel.alloc().buffer(frame.length);
                buffer.writeBytes(frame);
                cancelChannel.writeAndFlush(buffer).addListener(ChannelFutureListener.CLOSE);
            });
        }
        catch (Exception e) {
            logger.warn("[PROXY][CANCEL     ] Error while forwarding cancel for pid [{}]: {}",
                    SessionId.format(processId), e.getMessage());
        }
        finally {
            // PG 协议规定：取消不产生任何响应，直接关闭客户端这条连接
            ctx.close();
        }
    }

    @Override
    public void channelRead(final ChannelHandlerContext ctx, Object msg) throws IOException {
        final Channel inboundChannel = ctx.channel();

       if (msg instanceof SSLRequest) {
            // SSLRequest请求不需要转发，直接回复即可
            ByteArrayOutputStream out = new ByteArrayOutputStream();

            // Notice的回复并不需要原始信息
            NoticeMessage noticeMessage = new NoticeMessage(null);
            noticeMessage.process(ctx, null, out);

            // 发送并刷新返回消息
            PostgresMessage.writeAndFlush(ctx, NoticeMessage.class.getSimpleName(), out, logger);
            out.close();
            return;
        }

        if (msg instanceof StartupRequest startupRequest) {
            // Startup消息要转发回复

            // 获得所有的连接选项
            Map<String, String> connectParameters = startupRequest.getStartupOptions();

            // 连接串里没有指定 database（或指定为空）时无法选路：必须**明确拒绝**并关闭连接。
            //
            // 改造前这里是 `return` —— 既不回复也不关闭，客户端会一直挂到空闲超时，
            // 表现为"连上了但没有任何反应"，极难排查。这里与 dbserver 的行为对齐：
            // 回一个 ErrorResponse(SLACKERDB-00001) 然后关闭连接。
            String requestedDatabase = connectParameters.get("database");
            if (requestedDatabase == null || requestedDatabase.trim().isEmpty())
            {
                // 探活/无库名连接是预期内的正常流量（dbserver 每 10 秒探活一次），
                // 不打印每连接日志以避免刷屏；仍按 PG 协议回错误并关闭连接。
                sendErrorAndClose(ctx, "SLACKERDB-00001", Utils.getMessage("SLACKERDB-00001"));
                return;
            }

            // 根据连接字符串里头的数据库名称决定转发地址
            String aliasName = requestedDatabase.trim();

            // 托管实例存在但没在运行：回明确原因，而不是退化成"库不存在"或静默关连接。
            ObservedInstance managedInstance = this.proxyInstance.instanceStatus(aliasName);
            if (managedInstance != null && !managedInstance.routable())
            {
                sendErrorAndClose(ctx, "SLACKERDB-00022",
                        Utils.getMessage("SLACKERDB-00022", aliasName, managedInstance.state().name()));
                return;
            }

            // 托管实例优先于组播发现的别名（两者同名时以磁盘上的实例目录为准）
            List<ProxyInstance.RouteTarget> candidates = this.proxyInstance.resolveTargets(aliasName);
            if (candidates.isEmpty())
            {
                // 没有指定的服务，直接返回Error
                // 通过统一的 sendErrorAndClose 保证"先写出响应、再关闭连接"
                sendErrorAndClose(ctx, "SLACKERDB-00018",
                        Utils.getMessage("SLACKERDB-00018", aliasName));
                return;
            }
            this.startupRequest = startupRequest;
            this.aliasName = aliasName;
            this.candidates = candidates;
            connectUpstream(ctx, 0);
            return;
        }

        // 处理取消请求：按 pid 查路由表并回送到上游
        if (msg instanceof CancelRequest cancelRequest)
        {
            this.handleCancelRequest(ctx, cancelRequest);
            return;
        }

        // 处理各种管理指令要求
        if (msg instanceof AdminClientRequest adminClientRequest)
        {
            adminClientRequest.process(ctx, null);
            return;
        }

        // 处理各种转发请求
        if (msg instanceof ProxyRequest proxyRequest)
        {
            if (outboundChannel == null || !outboundChannel.isActive()) {
                // 上游还没连上（或已断开）：协议上客户端不应在此时发送数据，丢弃即可；
                // 改造前这里直接解引用 outboundChannel，会以 NPE 的形式走到 exceptionCaught。
                return;
            }
            // 处理代理转发消息
            ByteBuf byteBuf = Unpooled.buffer();
            byteBuf.writeByte(proxyRequest.getMessageType());
            byteBuf.writeBytes(Utils.int32ToBytes(proxyRequest.getRequestContent().length + 4));
            byteBuf.writeBytes(proxyRequest.getRequestContent());
            forwardToBackend(inboundChannel, byteBuf);
            return;
        }

        if (outboundChannel != null && outboundChannel.isActive()) {
            // 转发后续的消息
            forwardToBackend(inboundChannel, msg);
        }
        else {
            io.netty.util.ReferenceCountUtil.release(msg);
        }
    }

    /**
     * 客户端 → 后端方向的转发（带背压）。
     *
     * <p>后端读得慢（例如大批量 COPY IN 时后端正忙着写库）时，暂停读取客户端 socket，
     * 等后端连接重新可写（{@link OutboundHandler#channelWritabilityChanged}）再恢复。
     * 否则客户端灌进来的数据会全部堆在代理的出站缓冲里。</p>
     */
    private void forwardToBackend(Channel inboundChannel, Object msg) {
        outboundChannel.writeAndFlush(msg);
        if (!outboundChannel.isWritable()) {
            inboundChannel.config().setAutoRead(false);
        }
    }

    /**
     * 后端 → 客户端方向的背压恢复：客户端连接重新可写时，恢复读取后端。
     * 暂停发生在 {@link OutboundHandler#channelRead}。
     */
    @Override
    public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
        if (ctx.channel().isWritable() && outboundChannel != null && outboundChannel.isActive()) {
            outboundChannel.config().setAutoRead(true);
        }
        super.channelWritabilityChanged(ctx);
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) {
        ctx.flush();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        // 注意：不要在这里改线程名 —— 事件循环线程被很多连接共享，改名只会误导排查的人。
        logger.trace("[PROXY] Connection {} (session {}) disconnected.",
                ctx.channel().remoteAddress(), currentSessionId(ctx));

        // 客户端断开 = 这条会话结束：上游连接必须跟着关掉。
        // 改造前这里只关了入向连接，后端会话会一直挂着（持有 DuckDB 连接、未提交事务的锁、
        // 甚至还在跑的长查询），直到后端自己的空闲超时（默认 600 秒）才被回收。
        closeOutbound();

        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception {
        logger.trace("[PROXY] Connection {} (session {}) error.",
                ctx.channel().remoteAddress(), currentSessionId(ctx), cause);
        closeOutbound();
        ctx.close();
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (!(evt instanceof IdleStateEvent event)) {
            super.userEventTriggered(ctx, evt);
            return;
        }
        // 已经接上后端的会话，空闲判定交给后端：后端知道这条连接上是否有查询正在执行，代理不知道。
        // 改造前代理按"两个方向都没有字节"判空闲，长查询（> client_timeout）执行期间恰好两边都没字节，
        // 于是代理会在查询中途把客户端断开，而后端的查询照跑不误。
        // 后端超时断开时 OutboundHandler#channelInactive 会把客户端一并关掉。
        if (outboundChannel != null && outboundChannel.isActive()) {
            return;
        }
        logger.trace("[PROXY] Connection {} idle timeout ({}). Closing.", ctx.channel().remoteAddress(), event.state());
        ctx.close();
    }

    private void closeOutbound() {
        Channel upstream = this.outboundChannel;
        if (upstream != null && upstream.isActive()) {
            upstream.close();
        }
    }

    /**
     * 握手期嗅探器（方案 A：只作用于握手阶段的轻量帧状态机）。
     *
     * <p>代理需要知道后端分配给客户端的会话号（BackendKeyData 的 pid），才能把之后到达的
     * CancelRequest 送回正确的上游。这里的做法是：**在握手期按 PG 报文框架逐帧切分**
     * （类型字节 + Int32 长度），遇到 'K' 就取出 pid/secret，遇到 ReadyForQuery('Z') 或
     * ErrorResponse('E') 就停止解析、回到纯透传。</p>
     *
     * <p><b>为什么不能简单扫描字节</b>：'K'(0x4B) 作为字节可能出现在任何数据里，盲扫会误判；
     * 握手期的帧是明确的，按长度切分零歧义。</p>
     *
     * <p><b>降级保证</b>：解析失败、帧不合法、缓冲区超限，一律停止解析并记日志，
     * <b>绝不影响任何转发行为</b> —— 取消是增强功能，不能拖垮主链路。</p>
     */
    static final class BackendHandshakeSniffer {
        // 握手期允许的最大累积字节数（正常握手远小于此值）
        private static final int MAX_BUFFER_BYTES = 64 * 1024;

        private final Logger logger;
        private final PostgresProxyServerHandler owner;

        private byte[] pending = new byte[0];
        private boolean finished = false;
        private boolean failed = false;

        BackendHandshakeSniffer(PostgresProxyServerHandler owner, Logger logger) {
            this.owner = owner;
            this.logger = logger;
        }

        boolean isFinished() {
            return finished || failed;
        }

        /**
         * 处理一段后端回包。只读不改，调用方照常把数据透传给客户端。
         */
        void process(ByteBuf msg) {
            if (isFinished() || msg == null || msg.readableBytes() == 0) {
                return;
            }
            try {
                int readable = msg.readableBytes();
                if (pending.length + readable > MAX_BUFFER_BYTES) {
                    this.failed = true;
                    logger.warn("[PROXY][CANCEL     ] Handshake buffer exceeded {} bytes. Stop parsing backend key data; cancel will not work for this session.", MAX_BUFFER_BYTES);
                    return;
                }

                // 追加到待解析缓冲（不消费入参，保证透传不受影响）
                byte[] merged = new byte[pending.length + readable];
                System.arraycopy(pending, 0, merged, 0, pending.length);
                msg.getBytes(msg.readerIndex(), merged, pending.length, readable);

                parse(merged);
            }
            catch (Exception e) {
                this.failed = true;
                logger.warn("[PROXY][CANCEL     ] Unexpected error while sniffing backend key data, parsing disabled for this session: {}", e.getMessage());
            }
        }

        private void parse(byte[] buffer) {
            int pos = 0;
            while (!finished && pos + 5 <= buffer.length) {
                char messageType = (char) (buffer[pos] & 0xFF);
                int messageLen = ((buffer[pos + 1] & 0xFF) << 24)
                        | ((buffer[pos + 2] & 0xFF) << 16)
                        | ((buffer[pos + 3] & 0xFF) << 8)
                        | (buffer[pos + 4] & 0xFF);

                // 长度域非法：说明当前偏移已经不是帧边界，停止解析（降级）
                if (messageLen < 4) {
                    this.failed = true;
                    logger.warn("[PROXY][CANCEL     ] Invalid frame length {} during handshake sniffing (type='{}'). Stop parsing; cancel will not work for this session.", messageLen, messageType);
                    return;
                }

                int frameTotal = messageLen + 1;
                if (pos + frameTotal > buffer.length) {
                    // 帧尚未收全，保留剩余字节等待下一批
                    break;
                }

                if (messageType == 'K') {
                    // BackendKeyData: Int32 长度(12) + Int32 pid + Int32 secret
                    if (messageLen != 12) {
                        this.failed = true;
                        logger.warn("[PROXY][CANCEL     ] Unexpected BackendKeyData length {}. Stop parsing; cancel will not work for this session.", messageLen);
                        return;
                    }
                    int pid = ((buffer[pos + 5] & 0xFF) << 24)
                            | ((buffer[pos + 6] & 0xFF) << 16)
                            | ((buffer[pos + 7] & 0xFF) << 8)
                            | (buffer[pos + 8] & 0xFF);
                    int secret = ((buffer[pos + 9] & 0xFF) << 24)
                            | ((buffer[pos + 10] & 0xFF) << 16)
                            | ((buffer[pos + 11] & 0xFF) << 8)
                            | (buffer[pos + 12] & 0xFF);

                    owner.registerRouteFromBackendKeyData(pid, secret);
                    pos += frameTotal;
                    continue;
                }

                pos += frameTotal;

                // 握手结束：ReadyForQuery 或 首次错误响应
                if (messageType == 'Z' || messageType == 'E') {
                    this.finished = true;
                    return;
                }
            }

            // 保留未消费的尾部，等待下一批数据补齐
            if (pos < buffer.length) {
                byte[] rest = new byte[buffer.length - pos];
                System.arraycopy(buffer, pos, rest, 0, rest.length);
                this.pending = rest;
            }
            else {
                this.pending = new byte[0];
            }
        }
    }

    private static class OutboundHandler extends ChannelInboundHandlerAdapter {
        /** 第一个回复超过这个长度就不再拦截检查（正常的首个回复只有几十字节）。 */
        private static final int MAX_FIRST_REPLY_BYTES = 64 * 1024;

        private final Channel inboundChannel;
        private final Logger logger;
        private final PostgresProxyServerHandler owner;
        private final BackendHandshakeSniffer handshakeSniffer;
        /** 还有下一个候选后端时非空：第一个回复到达之前，本连接失败可以换下一台。 */
        private final Runnable tryNext;
        /** 第一个完整回复到达之前暂存的后端字节（只在 tryNext 非空时使用）。 */
        private ByteBuf firstReply;
        private boolean firstReplySeen;
        /** 已放弃本后端、改连下一台：本连接关闭时不能连带关闭客户端。 */
        private boolean abandoned;

        private void closeOnFlush(Channel ch) {
            if (ch.isActive()) {
                ch.writeAndFlush(Unpooled.EMPTY_BUFFER).addListener(ChannelFutureListener.CLOSE);
            }
        }

        public OutboundHandler(Channel inboundChannel, Logger logger, PostgresProxyServerHandler owner) {
            this(inboundChannel, logger, owner, null);
        }

        OutboundHandler(Channel inboundChannel, Logger logger, PostgresProxyServerHandler owner, Runnable tryNext) {
            this.inboundChannel = inboundChannel;
            this.logger = logger;
            this.owner = owner;
            this.handshakeSniffer = owner == null ? null : new BackendHandshakeSniffer(owner, logger);
            this.tryNext = tryNext;
            this.firstReplySeen = tryNext == null;
        }

        /** 放弃本后端、改连下一台。 */
        private void retryNext(ChannelHandlerContext ctx, String why) {
            abandoned = true;
            logger.info("[PROXY][STARTUP    ] Backend {} {}; trying the next backend.", ctx.channel().remoteAddress(), why);
            ctx.close();
            tryNext.run();
        }

        /**
         * 第一个回复是否是 SQLSTATE 57P03 的 ErrorResponse。
         * ErrorResponse 正文是若干「1 字节字段类型 + 以 0 结尾的字符串」，以单个 0 结束；'C' 是 SQLSTATE。
         */
        static boolean isCannotConnectNow(ByteBuf buf, int length) {
            if (buf.getByte(buf.readerIndex()) != 'E') {
                return false;
            }
            int pos = buf.readerIndex() + 5, end = buf.readerIndex() + 1 + length;
            while (pos < end && buf.getByte(pos) != 0) {
                byte field = buf.getByte(pos++);
                int zero = buf.indexOf(pos, end, (byte) 0);
                if (zero < 0) {
                    return false;
                }
                if (field == 'C') {
                    return "57P03".equals(buf.toString(pos, zero - pos, StandardCharsets.US_ASCII));
                }
                pos = zero + 1;
            }
            return false;
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (abandoned) {
                io.netty.util.ReferenceCountUtil.release(msg);
                return;
            }
            if (!firstReplySeen && msg instanceof ByteBuf chunk) {
                // 还能换下一台：先收齐第一个回复，确认它不是 57P03 再交给客户端
                if (firstReply == null) {
                    firstReply = ctx.alloc().buffer();
                }
                firstReply.writeBytes(chunk);
                chunk.release();
                if (firstReply.readableBytes() < 5) {
                    return;
                }
                int length = firstReply.getInt(firstReply.readerIndex() + 1);
                if (length >= 4 && length <= MAX_FIRST_REPLY_BYTES && firstReply.readableBytes() < length + 1) {
                    return;
                }
                firstReplySeen = true;
                ByteBuf whole = firstReply;
                firstReply = null;
                if (length >= 4 && length <= MAX_FIRST_REPLY_BYTES && isCannotConnectNow(whole, length)) {
                    whole.release();
                    retryNext(ctx, "cannot serve now (57P03)");
                    return;
                }
                msg = whole;
            }

            // 握手期嗅探 BackendKeyData，用于登记取消路由。
            // 只读不改：无论解析成功或失败，下面都原样透传给客户端。
            if (handshakeSniffer != null && !handshakeSniffer.isFinished() && msg instanceof ByteBuf) {
                handshakeSniffer.process((ByteBuf) msg);
            }

            if (logger.getLevel() != null && logger.getLevel().levelStr.equals("TRACE")
                    && msg instanceof ByteBuf byteBuf && byteBuf.isReadable()) {
                // 打印发送日志。只读不消费：不能用 copy()（拷贝出的 ByteBuf 没人释放，TRACE 下每个包泄漏一份）
                byte[] data = io.netty.buffer.ByteBufUtil.getBytes(byteBuf);
                logger.trace("[PROXY][TX CONTENT ]: {},{} {} {}->{}",
                        (char)data[0], data.length,
                        ProxyResponse.getMessageClass(data[0]),
                        ctx.channel().remoteAddress().toString(),
                        inboundChannel.remoteAddress().toString());
                    for (String dumpMessage : Utils.bytesToHexList(data)) {
                        logger.trace("[PROXY][TX CONTENT ]: {}", dumpMessage);
                    }
            }
            inboundChannel.writeAndFlush(msg);
            // 客户端读得慢：暂停读取后端，等客户端连接可写后由 channelWritabilityChanged 恢复。
            // 否则后端吐出的整个结果集都会堆在代理内存里。
            if (!inboundChannel.isWritable()) {
                ctx.channel().config().setAutoRead(false);
            }
        }

        @Override
        public void channelWritabilityChanged(ChannelHandlerContext ctx) throws Exception {
            // 后端连接重新可写：恢复读取客户端（暂停发生在 forwardToBackend）
            if (ctx.channel().isWritable() && inboundChannel.isActive()) {
                inboundChannel.config().setAutoRead(true);
            }
            super.channelWritabilityChanged(ctx);
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            if (firstReply != null) {
                firstReply.release();
                firstReply = null;
            }
            if (abandoned) {
                return;
            }
            if (!firstReplySeen && inboundChannel.isActive()) {
                // 后端在回复任何报文之前就断开（例如正在关闭的节点）：客户端什么都没收到，换下一台
                retryNext(ctx, "closed before replying");
                return;
            }
            // 出向连接结束 = 该会话结束，摘除它的取消路由
            if (owner != null) {
                owner.unregisterRoute();
            }
            closeOnFlush(inboundChannel);
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            logger.debug("[PROXY] Upstream connection error: {}", cause.toString());
            ctx.close();
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) {
            ctx.flush();
        }
    }
}
