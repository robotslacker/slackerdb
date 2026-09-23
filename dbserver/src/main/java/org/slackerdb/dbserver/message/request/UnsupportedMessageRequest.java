package org.slackerdb.dbserver.message.request;

import io.netty.channel.ChannelHandlerContext;
import org.slackerdb.dbserver.message.PostgresMessage;
import org.slackerdb.dbserver.message.PostgresRequest;
import org.slackerdb.dbserver.message.response.ErrorResponse;
import org.slackerdb.dbserver.server.DBInstance;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * 未识别的前端报文：回一个明确的错误并关闭连接。
 *
 * <p><b>为什么需要它</b>：解码器遇到不认识的消息类型时，改造前只记一条
 * "Unknown message type" 日志，<b>既不回应答也不关闭连接</b>。客户端因此永远等不到
 * 期待的下一条报文，只能挂到空闲超时（默认 600s）——这是最难排查的一类故障。</p>
 *
 * <p><b>为什么是"回错误 + 关闭"而不是"回错误后继续"</b>：能走到这里说明客户端与服务端的
 * 协议状态机已经脱节（我们不知道对端把什么当成了什么），继续通信只会产生更难定位的错位。
 * 关闭连接让客户端立刻得到明确失败，并由上层重连恢复。</p>
 *
 * <p>典型来源：{@code 'p'}（PasswordMessage，服务端从未要求密码却收到）、
 * {@code 'v'}（GSSResponse / NegotiateProtocolVersion，未协商却收到），
 * 以及真正的未知类型字节。</p>
 */
public class UnsupportedMessageRequest extends PostgresRequest {
    private final String description;

    public UnsupportedMessageRequest(DBInstance pDbInstance, String description) {
        super(pDbInstance);
        this.description = description;
    }

    public String getDescription() {
        return description;
    }

    @Override
    public void process(ChannelHandlerContext ctx, Object request) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        ErrorResponse errorResponse = new ErrorResponse(this.dbInstance);
        // 08P01 = protocol_violation
        errorResponse.setErrorResponse("08P01", description);
        errorResponse.setErrorSeverity("FATAL");
        errorResponse.process(ctx, request, out);
        PostgresMessage.writeAndFlush(ctx, ErrorResponse.class.getSimpleName(), out, this.dbInstance.logger);

        out.close();

        // 协议状态机已脱节，关闭连接让客户端得到确定性结果（而不是挂住）
        ctx.close();
    }
}
