package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.Test;
import org.slackerdb.common.utils.Utils;
import org.slackerdb.dbserver.message.request.CancelRequest;
import org.slackerdb.dbserver.message.request.SSLRequest;
import org.slackerdb.dbserver.message.response.BackendKeyData;

import java.util.Arrays;

/**
 * CancelRequest 帧格式的单元测试（不启服务、不开 socket）。
 *
 * <p>背景：真实客户端（psql 的 Ctrl+C、pgjdbc 的 {@code Statement.cancel()}）把取消请求作为
 * <b>新连接上的第一个报文</b>发送，形态是"没有消息类型字节"的 16 字节前导报文：</p>
 *
 * <pre>
 *   Int32(16) | Int32(80877102) | Int32(pid) | Int32(secret)
 * </pre>
 *
 * <p>改造前解码器只识别 SSLRequest 与 AdminClient 两种前导报文，取消码 80877102 没有任何分支，
 * 于是 16 字节被回退成 StartupMessage 解析、因缺少 database 参数而被拒绝关连接，
 * 取消功能<b>整体失效</b>。这里锁死修复后的帧解析契约；解码分支本身由
 * {@link CancelProtocolEndToEndTest} 用真实 socket 覆盖。</p>
 */
public class CancelRequestFrameTest {

    /** 构造真实的 16 字节取消前导报文。 */
    static byte[] cancelFrame(int processId, int secretKey) {
        byte[] frame = new byte[16];
        System.arraycopy(Utils.int32ToBytes(16), 0, frame, 0, 4);          // 报文总长
        System.arraycopy(Utils.int32ToBytes(80877102), 0, frame, 4, 4);    // 取消码 1234<<16 | 5678
        System.arraycopy(Utils.int32ToBytes(processId), 0, frame, 8, 4);
        System.arraycopy(Utils.int32ToBytes(secretKey), 0, frame, 12, 4);
        return frame;
    }

    /**
     * 取消前导报文的固定首 8 字节必须与协议一致（长度 16 + 取消码 80877102）。
     * 这个常量是解码器分支的判据，写错就会静默退回原来的 bug。
     */
    @Test
    void cancelRequestHeaderMatchesProtocol() {
        byte[] expected = new byte[8];
        System.arraycopy(Utils.int32ToBytes(16), 0, expected, 0, 4);
        System.arraycopy(Utils.int32ToBytes(80877102), 0, expected, 4, 4);

        assert Arrays.equals(expected, CancelRequest.CancelRequestHeader)
                : "CancelRequestHeader 与协议字节不一致：" + Arrays.toString(CancelRequest.CancelRequestHeader);
        assert Arrays.equals(expected, Arrays.copyOf(cancelFrame(1, 2), 8))
                : "CancelRequestHeader 与测试构造的真实报文首 8 字节不一致";

        // 不能与另外两种前导报文冲突
        assert !Arrays.equals(CancelRequest.CancelRequestHeader, SSLRequest.SSLRequestHeader)
                : "CancelRequestHeader 与 SSLRequestHeader 冲突";
    }

    /** decodeTail 必须从尾 8 字节正确取出 pid 与 secret。 */
    @Test
    void decodeTailParsesProcessIdAndSecret() {
        byte[] frame = cancelFrame(100001, BackendKeyData.FIXED_SECRET);

        CancelRequest request = new CancelRequest(null);
        request.decodeTail(Arrays.copyOfRange(frame, 8, 16));

        assert request.processId == 100001 : "processId 解析错误：" + request.processId;
        assert request.secretKey == BackendKeyData.FIXED_SECRET
                : "secretKey 解析错误：" + request.secretKey;
    }

    /** pid/secret 为负数边界值时也必须按 32 位有符号整数解析（不能抛异常）。 */
    @Test
    void decodeTailHandlesNegativeValues() {
        byte[] tail = new byte[8];
        System.arraycopy(Utils.int32ToBytes(-1), 0, tail, 0, 4);
        System.arraycopy(Utils.int32ToBytes(Integer.MIN_VALUE), 0, tail, 4, 4);

        CancelRequest request = new CancelRequest(null);
        request.decodeTail(tail);

        assert request.processId == -1;
        assert request.secretKey == Integer.MIN_VALUE;
    }
}

