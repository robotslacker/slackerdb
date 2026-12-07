package org.slackerdb.dbserver.message;

import ch.qos.logback.classic.Logger;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.AttributeKey;
import org.slackerdb.dbserver.server.DBInstance;
import org.slackerdb.common.utils.Utils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;
import java.text.MessageFormat;
import java.util.MissingResourceException;

public abstract class PostgresMessage {
    // 数据库实例
    protected final DBInstance dbInstance;


    public  PostgresMessage(DBInstance pDbInstance)
    {
        this.dbInstance = pDbInstance;
    }

    public  int getCurrentSessionId(ChannelHandlerContext ctx)
    {
        if (ctx.channel().hasAttr(AttributeKey.valueOf("SessionId")))
        {
            return (int) ctx.channel().attr(AttributeKey.valueOf("SessionId")).get();
        }
        else
        {
            return 0;
        }
    }

    public abstract void process(ChannelHandlerContext ctx, Object request, ByteArrayOutputStream out)
        throws IOException;

    public String getMessage(String code, Object... contents) {
        StringBuilder content;
        String pattern;
        try {
            pattern = this.dbInstance.resourceBundle.getString(code);
            content = new StringBuilder(MessageFormat.format(pattern, contents));
        } catch (MissingResourceException me)
        {
            content = new StringBuilder("MSG-" + code + ":");
            for (Object object : contents) {
                if (object != null) {
                    content.append(object).append("|");
                }
                else {
                    content.append("null|");
                }
            }
        }
        return content.toString();
    }

    public static void writeAndFlush(ChannelHandlerContext ctx,
                                     String messageTag,
                                     ByteArrayOutputStream out,
                                     Logger logger)
    {
        byte[] data = out.toByteArray();
        if (logger.getLevel() != null && logger.getLevel().levelStr.equals("TRACE")) {
            logger.trace("[SERVER][TX CONTENT ]: {},{}", messageTag, data.length);
            for (String dumpMessage : Utils.bytesToHexList(data)) {
                logger.trace("[SERVER][TX CONTENT ]: {}", dumpMessage);
            }
        }

        ByteBuffer byteBuffer = ByteBuffer.wrap(data);
        ctx.writeAndFlush(byteBuffer);
        out.reset();
    }

    /**
     * 批量发送结果集数据行时的刷出阈值（单位：字节）。
     *
     * <p>结果集行循环里不再逐行 flush，而是累计写入量达到该阈值后再调用一次
     * {@link ChannelHandlerContext#flush()}。这样可以同时避免两个问题：</p>
     * <ul>
     *   <li>逐行 flush：每一行都触发一次 TCP 写系统调用（配合 TCP_NODELAY 就是一行一个网络包）；</li>
     *   <li>完全不 flush：整个结果集都堆在 Netty 出站缓冲区里，大结果集会撑爆内存。</li>
     * </ul>
     */
    public static final int FLUSH_THRESHOLD_BYTES = 64 * 1024;

    /**
     * 出站缓冲的高/低水位（字节）。由 {@code PostgresServer} 设到每条客户端连接上
     * （{@code ChannelOption.WRITE_BUFFER_WATER_MARK}），{@link #flushWithBackpressure} 据此判断是否要等客户端。
     *
     * <p>取 1MB/256KB 而不是 Netty 默认的 64KB/32KB：默认值比一次 {@link #FLUSH_THRESHOLD_BYTES} 还小，
     * 会让几乎每次刷出都进入等待，正常速度的客户端也被拖成"写一块等一块"。</p>
     */
    public static final int WRITE_BUFFER_HIGH_WATER_MARK = 1024 * 1024;
    public static final int WRITE_BUFFER_LOW_WATER_MARK = 256 * 1024;

    /**
     * 刷出已写入的数据，并在客户端读得比服务端产出慢时<b>阻塞等待</b>出站缓冲回落（背压）。
     *
     * <p><b>为什么只 flush 不够</b>：flush 只是把数据交给 Netty 的出站队列；客户端读得慢（或干脆停读）时，
     * socket 写不出去，整张结果集会全部堆在 {@code ChannelOutboundBuffer} 里（堆外内存），
     * 一条慢连接上的大查询就能把整个进程打到 OOM。这里在出站缓冲越过高水位后停下来，
     * 等它回落再继续从 ResultSet 取数，内存占用被限制在"高水位 + 一个刷出块"以内。</p>
     *
     * <p><b>线程</b>：只在业务线程上等待（结果集循环本来就跑在业务线程组上）。
     * 若调用发生在 I/O 线程上则只 flush 不等待 —— 在 I/O 线程上阻塞会让这条线程上的所有连接一起停摆。</p>
     *
     * @param maxWaitMillis 客户端持续不读的最长容忍时间；超时后关闭连接并抛出异常，
     *                      避免业务线程被一个"死"客户端永久占住。
     * @throws UncheckedIOException 连接已断开，或客户端超过 {@code maxWaitMillis} 未读取任何数据
     */
    public static void flushWithBackpressure(ChannelHandlerContext ctx, long maxWaitMillis) {
        ctx.flush();
        Channel channel = ctx.channel();
        if (channel.isWritable() || channel.eventLoop().inEventLoop()) {
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1, maxWaitMillis));
        while (!channel.isWritable()) {
            if (!channel.isActive()) {
                throw new UncheckedIOException(new IOException(
                        "Client connection closed while results were being sent."));
            }
            long remainingNanos = deadline - System.nanoTime();
            if (remainingNanos <= 0) {
                channel.close();
                throw new UncheckedIOException(new IOException(
                        "Client did not read results for " + maxWaitMillis + " ms; connection closed."));
            }
            // 空写的 future 在它之前排队的数据全部写进 socket 后才完成，正好用作"缓冲已排空"的信号。
            // 按 1 秒切片等待，期间连接断开或超时都能及时退出。
            // future 必须绑定在通道的 I/O 线程上（channel.newPromise()）：ctx.writeAndFlush 默认给的 future
            // 绑定在处理器所在的业务线程，而等待正发生在这个线程上，Netty 会判定为死锁并抛 BlockingOperationException。
            ChannelFuture drained = ctx.writeAndFlush(Unpooled.EMPTY_BUFFER, channel.newPromise());
            drained.awaitUninterruptibly(Math.min(TimeUnit.NANOSECONDS.toMillis(remainingNanos) + 1, 1000L));
        }
    }

    /**
     * 仅写入缓冲区但不刷新，用于批量发送多个消息时减少 TCP 系统调用。
     * 调用者需要在合适的时机（累计字节数达到 {@link #FLUSH_THRESHOLD_BYTES} 时，
     * 以及整批消息写完时）手动调用 {@code ctx.flush()}。
     *
     * @return 本次实际写入的字节数，调用者用它累计待刷出的数据量。
     */
    public static int write(ChannelHandlerContext ctx,
                            String messageTag,
                            ByteArrayOutputStream out,
                            Logger logger)
    {
        byte[] data = out.toByteArray();
        if (logger.getLevel() != null && logger.getLevel().levelStr.equals("TRACE")) {
            logger.trace("[SERVER][TX CONTENT ]: {},{}", messageTag, data.length);
            for (String dumpMessage : Utils.bytesToHexList(data)) {
                logger.trace("[SERVER][TX CONTENT ]: {}", dumpMessage);
            }
        }

        ByteBuffer byteBuffer = ByteBuffer.wrap(data);
        ctx.write(byteBuffer);
        out.reset();
        return data.length;
    }
}
