package org.slackerdb.dbserver.server;

import ch.qos.logback.classic.Logger;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.unix.DomainSocketAddress;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.AttributeKey;
import org.slackerdb.common.utils.SessionId;
import org.slackerdb.dbserver.message.PostgresMessage;
import org.slackerdb.dbserver.message.PostgresRequest;
import org.slackerdb.dbserver.message.request.SyncRequest;
import org.slackerdb.dbserver.message.request.TerminateRequest;
import org.slackerdb.dbserver.message.response.ErrorResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;

public class PostgresServerHandler extends ChannelInboundHandlerAdapter {
    private final DBInstance dbInstance;
    private final Logger logger;

    public PostgresServerHandler(DBInstance pDbInstance, Logger pLogger)
    {
        super();
        logger = pLogger;
        dbInstance = pDbInstance;
    }

    /**
     * 获取远程地址的字符串表示，兼容 TCP (InetSocketAddress) 和 UDS (DomainSocketAddress)
     */
    private String getRemoteAddressString(ChannelHandlerContext ctx) {
        SocketAddress remoteAddress = ctx.channel().remoteAddress();
        if (remoteAddress instanceof InetSocketAddress) {
            return ((InetSocketAddress) remoteAddress).toString();
        } else if (remoteAddress instanceof DomainSocketAddress) {
            return ((DomainSocketAddress) remoteAddress).path();
        } else if (remoteAddress != null) {
            return remoteAddress.toString();
        } else {
            return "unknown";
        }
    }

    /**
     * 安全地获取 SessionId，如果未设置则返回 0
     */
    /**
     * 集群闸门只拦截会开始执行语句（或建立会话）的报文；见 channelRead 中的说明。
     * 不执行任何语句的报文放行：Sync、Flush、Describe、Close、CopyFail（放弃 COPY）、Terminate。
     */
    static boolean startsExecution(Object msg) {
        return !(msg instanceof TerminateRequest
                || msg instanceof org.slackerdb.dbserver.message.request.SyncRequest
                || msg instanceof org.slackerdb.dbserver.message.request.FlushRequest
                || msg instanceof org.slackerdb.dbserver.message.request.DescribeRequest
                || msg instanceof org.slackerdb.dbserver.message.request.CloseRequest
                || msg instanceof org.slackerdb.dbserver.message.request.CopyFailRequest);
    }

    private int getSessionIdSafe(ChannelHandlerContext ctx) {
        AttributeKey<Integer> sessionKey = AttributeKey.valueOf("SessionId");
        if (ctx.channel().hasAttr(sessionKey)) {
            Integer sessionId = ctx.channel().attr(sessionKey).get();
            return sessionId != null ? sessionId : 0;
        }
        return 0;
    }

    @Override
    public void channelRegistered(ChannelHandlerContext ctx) throws Exception{
        // 获取远端的地址信息（兼容 TCP 和 UDS）
        String remoteAddressStr = getRemoteAddressString(ctx);

        // 创建一个初始会话，并在ctx的信息中进行记录
        DBSession dbSession = new DBSession(dbInstance);
        dbSession.connectedTime = LocalDateTime.now();
        dbSession.status = "connected";
        dbSession.clientAddress = remoteAddressStr;
        // 绑定连接：让 CancelRequest / KILL SESSION 能从别的线程安全地关闭本会话。
        // 必须在 newSession()（把会话发布到 dbSessions）之前完成，保证发布时字段已就绪。
        dbSession.channel = ctx.channel();

        // 将SessionId信息记录到CTX中
        int sessionId = dbInstance.newSession(dbSession);
        ctx.channel().attr(AttributeKey.valueOf("SessionId")).set(sessionId);

        // 注意：这里**不能**再去 Thread.currentThread().setName("Session-" + sessionId)。
        // 启用业务线程组后，channelRegistered 跑在业务线程上，而一个业务线程会被多个连接复用，
        // 重命名会把共享线程的名字改来改去（日志格式本来也不打印线程名，改了只会误导排查的人）。
        // 需要在日志里定位会话时，请直接打印 sessionId。
        logger.trace("[SERVER][PG PROTOCOL]: Accepted connection from {} (session {})",
                remoteAddressStr, SessionId.format(sessionId));

        // 传递消息
        super.channelRegistered(ctx);
    }

    @Override
    public void channelActive(ChannelHandlerContext ctx) throws Exception{
        logger.trace("[SERVER][PG PROTOCOL]: Connection has been activated.");
        super.channelActive(ctx);
    }

    @Override
    public void channelRead(ChannelHandlerContext ctx, Object msg) {
        // 提到 try 之外：兜底的 catch 里要靠它把错误应答发出去
        PostgresRequest postgresRequest = null;
        try {
            // 开始处理，标记活跃会话数加一
            dbInstance.activeSessions.incrementAndGet();
            postgresRequest = (PostgresRequest) msg;

            // PG 语义：扩展协议（Parse/Bind/Describe/Execute/Close）出错之后，
            // 后端必须**丢弃**后续前端报文直到 Sync，期间不应答任何东西。
            //
            // 拦截必须放在"处理"这一侧而不是解码器里：Netty 的解码器可能已经把同一个
            // TCP 段里的 Parse/Bind/Execute/Sync 全部解出来排队，只有逐条处理时才能看到
            // "上一条已经失败"这个会话状态。
            int sessionId = getSessionIdSafe(ctx);
            DBSession session = sessionId > 0 ? dbInstance.getSession(sessionId) : null;
            if (session != null) {
                session.touchActivity();
            }
            if (session != null && session.isSkipUntilSync()) {
                if (msg instanceof SyncRequest) {
                    // Sync 是同步点：恢复正常处理，由 SyncRequest 自己回 ReadyForQuery
                    session.clearSkipUntilSync();
                } else if (!(msg instanceof TerminateRequest)) {
                    logger.debug("[SERVER][PG PROTOCOL]: Discarding {} (session {} is in error state, waiting for Sync).",
                            msg.getClass().getSimpleName(), SessionId.format(sessionId));
                    return;
                }
            }

            // 集群模式：本节点不再是有效主节点（租约未及时续上、已降级）时，不再开始执行任何语句，
            // 以 FATAL 57P03 断开。客户端用多主机串重连到新主。
            // 正确性不靠这里（靠 moraine 的写者 fencing），这里只减少注定被 fence 的提交。
            //
            // 57P03 对客户端的含义是「这条语句没有执行」，所以只拦截会开始执行的报文。
            // Sync / Flush / Describe / Close 不执行任何语句，必须放行：JDBC 把 COMMIT 作为
            // Parse/Bind/Execute/Sync 一次发出，主节点若在执行 COMMIT 时被暂停、恢复后租约已过期，
            // Execute 早已执行（提交已生效），此时再拦下 Sync 回 57P03，客户端会把已生效的提交当成确定失败
            // （M5 对账中的两条 PHANTOM）。放行后客户端收到 COMMIT 的正常应答，下一条报文再被拦下。
            java.util.function.BooleanSupplier clusterGate = dbInstance.getClusterGate();
            if (clusterGate != null && startsExecution(msg) && !clusterGate.getAsBoolean()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ErrorResponse errorResponse = new ErrorResponse(dbInstance);
                errorResponse.setErrorFile("PostgresServerHandler");
                errorResponse.setErrorResponse("57P03", "this node is no longer the primary; reconnect");
                errorResponse.setErrorSeverity("FATAL");
                errorResponse.process(ctx, msg, out);
                PostgresMessage.writeAndFlush(ctx, ErrorResponse.class.getSimpleName(), out, dbInstance.logger);
                out.close();
                ctx.close();
                return;
            }

            postgresRequest.process(ctx, msg);
        } catch (Exception e) {
            logger.error("[SERVER][PG PROTOCOL]: Error processing request", e);
            // 兜底：**绝不静默丢弃请求**。
            //
            // 任何从 process() 逃出来的异常都意味着应答是不完整的（通常只发到了 RowDescription），
            // 原先这里只记日志、什么都不回，客户端就会一直等一条永不到来的报文，
            // 表现为"查询永久挂起"直到空闲超时，且没有任何错误码可查 —— 这是最难排查的一类故障。
            // 这正是 DECIMAL[] 查询挂起的成因：行编码抛的 NumberFormatException 从这里被吞掉。
            //
            // 各请求自身应当先把自己的异常收尾成 ErrorResponse（见 QueryRequest 的
            // catch (SQLException) / catch (RuntimeException)）。能走到这里，说明协议状态机
            // 已经无法判断"该补什么报文"，因此按本项目既定约定统一"回错误 + 关闭连接"：
            // 先尽量让客户端拿到一个明确的错误，再断开，让它立刻失败而不是无限等待。
            try {
                if (postgresRequest != null) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    ErrorResponse errorResponse = new ErrorResponse(dbInstance);
                    errorResponse.setErrorFile("PostgresServerHandler");
                    errorResponse.setErrorResponse("XX000",
                            e.getMessage() == null ? e.toString() : e.getMessage());
                    errorResponse.setErrorSeverity("ERROR");
                    errorResponse.process(ctx, msg, out);
                    PostgresMessage.writeAndFlush(ctx, ErrorResponse.class.getSimpleName(), out,
                            dbInstance.logger);
                    out.close();
                }
            } catch (Exception ignored) {
                // 连错误都发不出去（通道已断等）：下面直接关闭连接即可
            } finally {
                ctx.close();
            }
        }
        finally {
            // 请求处理完成也算一次活动：长查询结束时刻才是"客户端最后一次有动静"的时刻
            DBSession finishedSession = dbInstance.getSession(getSessionIdSafe(ctx));
            if (finishedSession != null) {
                finishedSession.touchActivity();
            }
            // 结束处理，标记活跃会话数减一
            dbInstance.activeSessions.decrementAndGet();
        }
    }

    @Override
    public void channelReadComplete(ChannelHandlerContext ctx) {
        ctx.flush();
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        // 关闭会话
        int sessionId = getSessionIdSafe(ctx);
        if (sessionId > 0) {
            dbInstance.abortSession(sessionId);
        }

        // 获取远端的地址信息
        logger.trace("[SERVER][PG PROTOCOL]: Connection {} disconnected.", getRemoteAddressString(ctx));

        // 释放资源
        super.channelInactive(ctx);
    }

    @Override
    public void channelUnregistered(ChannelHandlerContext ctx) throws Exception
    {
        logger.trace("[SERVER][PG PROTOCOL]: Connection channel has been unregistered.");

        // 释放资源
        super.channelUnregistered(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) throws Exception{
        // 关闭会话
        int sessionId = getSessionIdSafe(ctx);
        if (sessionId > 0) {
            dbInstance.abortSession(sessionId);
        }

        // 获取远端的地址信息
        // 网络 I/O 异常（Connection reset 等）只是客户端没有正常告别就断开了，属于常态，记 trace；
        // 其余异常是服务端处理出错，客户端即将看到"连接没了"，必须在默认日志级别下可见。
        if (cause instanceof IOException) {
            logger.trace("[SERVER][PG PROTOCOL]: Connection {} error: {}",
                    getRemoteAddressString(ctx), cause.toString());
        } else {
            logger.warn("[SERVER][PG PROTOCOL]: Connection {} error: {}",
                    getRemoteAddressString(ctx), cause.toString());
        }

        // **关闭之前先尽力回一个错误**。
        //
        // 改造前这里只 close()，客户端拿到的是 EOF/连接重置 —— pgjdbc 会包装成
        // "An I/O error occurred while sending to the backend"，既没有 SQLSTATE 也没有行号，
        // 用户与运维都无从下手（这正是线上"批处理突然变 I/O 错误"的观感来源）。
        // 现在补一条 XX000，客户端至少能拿到明确错误；发不出去（通道已断）就算了。
        if (ctx.channel().isActive()) {
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                ErrorResponse errorResponse = new ErrorResponse(dbInstance);
                errorResponse.setErrorFile("PostgresServerHandler");
                errorResponse.setErrorResponse("XX000",
                        cause.getMessage() == null ? cause.toString() : cause.getMessage());
                errorResponse.setErrorSeverity("ERROR");
                errorResponse.process(ctx, null, out);
                PostgresMessage.writeAndFlush(ctx, ErrorResponse.class.getSimpleName(), out,
                        dbInstance.logger);
                out.close();
            } catch (Exception ignored) {
                // 连错误都发不出去（通道已断等）：下面直接关闭连接即可
            }
        }

        // 释放资源
        super.exceptionCaught(ctx, cause);

        // 清理会话
        ctx.close();
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        // 只处理空闲检测事件；其它用户事件（半关闭、TLS 握手等）原样往后传，绝不能顺手终止会话。
        // 改造前这里对**任何**事件都先 abortSession()：会话被回滚、连接被还回连接池，
        // 而客户端连接还开着 —— 后续请求会落在一个已被注销的会话上。
        if (!(evt instanceof IdleStateEvent event)) {
            super.userEventTriggered(ctx, evt);
            return;
        }

        // 空闲事件由 I/O 线程产生，但本 handler 跑在业务线程上：长查询执行期间（没有读也没有写），
        // 事件会排在这条查询后面，等查询结束才被处理。若此时直接断开，刚跑完 client_timeout 以上的
        // 查询会在返回结果后立刻被断开、事务被回滚。所以要以"最近一次活动"为准重新判定一次。
        int sessionId = getSessionIdSafe(ctx);
        DBSession dbSession = sessionId > 0 ? dbInstance.getSession(sessionId) : null;
        //
        // 阈值取超时的一半而不是整个超时：IdleStateHandler 从"最后一次读"开始计时，而活动时刻记在请求
        // **处理完成**时（晚了一个处理耗时）。普通空闲连接的事件到达时距上次活动约等于整个超时，
        // 会被正常断开；被长查询压住的陈旧事件则是在查询刚结束时处理的，距上次活动接近 0。
        long recentNanos = TimeUnit.MILLISECONDS.toNanos(dbInstance.clientWriteStallMillis()) / 2;
        if (dbSession != null && dbSession.nanosSinceLastActivity() < recentNanos) {
            logger.trace("[SERVER][PG PROTOCOL]: Ignore stale idle event ({}) for session {}: it was active recently.",
                    event.state(), SessionId.format(sessionId));
            return;
        }

        logger.trace("[SERVER][PG PROTOCOL]: Connection {} idle timeout ({}). Closing.",
                ctx.channel().remoteAddress(), event.state());
        // 关闭连接即可：channelInactive 会在本线程上完成 abortSession（回滚 + 归还连接）
        ctx.close();
    }
}
