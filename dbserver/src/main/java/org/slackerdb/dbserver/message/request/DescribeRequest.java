package org.slackerdb.dbserver.message.request;

import io.netty.channel.ChannelHandlerContext;
import org.slackerdb.dbserver.entity.ParsedStatement;
import org.slackerdb.dbserver.message.PostgresRequest;
import org.slackerdb.dbserver.server.DBInstance;
import org.slackerdb.dbserver.sql.DescribeHandler;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * Describe ('D') —— 客户端请求语句或门户的元数据。
 *
 * <pre>
 *   Byte1('D')
 *   Int32   长度
 *   Byte1   'S' 描述语句；'P' 描述门户
 *   String  语句名或门户名（空串表示未命名的那一个）
 * </pre>
 *
 * <p><b>协议要求立即应答</b>，与 Execute 无关：</p>
 * <ul>
 *   <li>{@code 'S'} → {@code ParameterDescription('t')} + RowDescription('T') / NoData('n')</li>
 *   <li>{@code 'P'} → RowDescription('T') / NoData('n')</li>
 * </ul>
 *
 * <p><b>改造前</b>这里只置了一个 {@code hasDescribeRequest} 标记，把应答推迟到 Execute，
 * 并且从不发送 ParameterDescription。于是"只 Describe 不 Execute"（协议合法）的客户端
 * 永远等不到回应，驱动也拿不到参数类型。现在由 {@link DescribeHandler} 立即应答。</p>
 *
 * <p><b>名称字段的结尾 0 必须吃掉</b>：PG 的 {@code String} 是 NUL 结尾的，
 * pgjdbc 发 Describe 时会显式写出这个 0（{@code pgStream.sendChar(0)}）。
 * 改造前 {@code decode} 把整段报文体当成 {@code "'S'/'P' + 名称"}，
 * 于是真实驱动下的门户名变成 {@code "C_1\0"}，按 {@code "Portal-C_1\0"} 查不到门户
 * （Parse/Bind 存的是 {@code "Portal-C_1"}），Describe 只能回 NoData；
 * 驱动收到 DataRow 却没有字段结构，抛
 * {@code IllegalStateException: Received resultset tuples, but no field structure for them}。</p>
 */
public class DescribeRequest extends PostgresRequest {

    public DescribeRequest(DBInstance pDbInstance) {
        super(pDbInstance);
    }

    public char describeType;
    public String portalName;

    @Override
    public void decode(byte[] data) {
        //  Describe (F)
        //    Byte1('D')
        //      Identifies the message as a Describe command.
        //    Int32
        //      Length of message contents in bytes, including self.
        //    Byte1
        //      'S' to describe a prepared statement; or 'P' to describe a portal.
        //    String
        //       The name of the prepared statement or portal
        //       (an empty string selects the unnamed prepared statement or portal).

        if (data.length == 0) {
            describeType = 'S';
            portalName = "";
        }
        else {
            describeType = (char) (data[0] & 0xFF);

            // String 以 0 结尾：真实驱动会写出结尾 0，部分手写客户端不写，
            // 两种报文都必须能解析出同一个名称。
            int end = 1;
            while (end < data.length && data[end] != 0) {
                end++;
            }
            portalName = new String(data, 1, end - 1, StandardCharsets.UTF_8);
        }

        super.decode(data);
    }

    @Override
    public void process(ChannelHandlerContext ctx, Object request) throws IOException {
        if (describeType == 'S') {
            // 语句名与 ParseRequest 的存储键保持一致（未命名语句存为 NONAME）
            ParsedStatement parsedStatement = this.dbInstance.getSession(getCurrentSessionId(ctx))
                    .getParsedStatement("PreparedStatement" + "-" + (portalName.isEmpty() ? "NONAME" : portalName));
            int[] declaredOids = parsedStatement == null ? null : parsedStatement.parameterDataTypeIds;
            DescribeHandler.describeStatement(this.dbInstance, ctx, parsedStatement, declaredOids);
        }
        else {
            // 门户名与 BindRequest 的存储键保持一致
            ParsedStatement parsedStatement = this.dbInstance.getSession(getCurrentSessionId(ctx))
                    .getParsedStatement("Portal" + "-" + portalName);
            DescribeHandler.describePortal(this.dbInstance, ctx, parsedStatement, true);
        }
    }
}
