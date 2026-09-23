package org.slackerdb.dbserver.message.request;

import io.netty.channel.ChannelHandlerContext;
import org.slackerdb.dbserver.message.PostgresRequest;
import org.slackerdb.dbserver.server.DBInstance;

/**
 * Flush ('H') —— 客户端要求把服务端已缓冲的输出立刻推出。
 *
 * <pre>
 *   Byte1('H')
 *   Int32(4)
 * </pre>
 *
 * <p><b>协议语义</b>：这是一个<b>没有响应</b>的报文。服务端只需要把出站缓冲刷出去。</p>
 *
 * <p><b>改造前的行为</b>：'H' 落进解码器的 {@code default} 分支，只记一条
 * "Unknown message type" 的 ERROR 日志，连 flush 都没做。虽然本实现每条消息都
 * {@code writeAndFlush}（数据通常已经出去了），但这个报文不该被当成"未知"丢弃。</p>
 *
 * <p><b>注意</b>：本报文不参与协议阶段推进，因此<b>不能</b>修改
 * {@code SessionLastRequestCommand} —— 改了会影响依赖该属性的分支（例如取消报文的判定）。</p>
 */
public class FlushRequest extends PostgresRequest {

    public FlushRequest(DBInstance pDbInstance) {
        super(pDbInstance);
    }

    @Override
    public void process(ChannelHandlerContext ctx, Object request) {
        // 唯一动作：把已排队但未刷出的数据推出去。不产生任何响应报文。
        ctx.flush();
    }
}
