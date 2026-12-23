package org.slackerdb.dbproxy.message.request;

import io.netty.channel.ChannelHandlerContext;
import org.slackerdb.dbproxy.message.PostgresMessage;
import org.slackerdb.dbproxy.message.PostgresRequest;
import org.slackerdb.dbproxy.message.response.NoticeMessage;
import org.slackerdb.dbproxy.server.ProxyInstance;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

public class SSLRequest extends PostgresRequest {
    public static final byte[] SSLRequestHeader = {0x00, 0x00, 0x00, 0x08, 0x04, (byte)0xd2, 0x16, 0x2F};

    /** GSSENCRequest（80877104）：询问能否用 GSSAPI 加密。同样不支持，回答也是单个字节 'N'。 */
    public static final byte[] GSSENCRequestHeader = {0x00, 0x00, 0x00, 0x08, 0x04, (byte)0xd2, 0x16, 0x30};

    public SSLRequest(ProxyInstance pProxyInstance) {
        super(pProxyInstance);
    }

    @Override
    public void process(ChannelHandlerContext ctx, Object request) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        NoticeMessage noticeMessage = new NoticeMessage(this.proxyInstance);
        noticeMessage.process(ctx, request, out);

        // 发送并刷新返回消息
        PostgresMessage.writeAndFlush(ctx, NoticeMessage.class.getSimpleName(), out, this.proxyInstance.logger);
        out.close();
    }
}
