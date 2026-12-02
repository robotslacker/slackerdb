package org.slackerdb.common.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 会话号短写的往返：展示用十六进制、解析接受可选的 {@code 0x} 前缀。
 *
 * <p>会话号是随机 31 位正数，十进制最多 10 位；十六进制最多 8 位，KILL 里手输明显更省事。</p>
 */
class SessionIdTest {

    @Test
    @DisplayName("format 输出小写十六进制、不带前缀")
    void formatIsLowercaseHex() {
        assertEquals("1a2b3c4d", SessionId.format(0x1A2B3C4D));
        assertEquals("7fffffff", SessionId.format(Integer.MAX_VALUE));
        assertEquals("1", SessionId.format(1));
        assertEquals("0", SessionId.format(0));
    }

    @Test
    @DisplayName("parseHex 同时接受裸十六进制与 0x 前缀，大小写都可以")
    void parseAcceptsBothForms() {
        assertEquals(0x1A2B3C4D, SessionId.parseHex("1a2b3c4d"));
        assertEquals(0x1A2B3C4D, SessionId.parseHex("1A2B3C4D"));
        assertEquals(0x1A2B3C4D, SessionId.parseHex("0x1a2b3c4d"));
        assertEquals(0x1A2B3C4D, SessionId.parseHex("0X1A2B3C4D"));
        assertEquals(0x1A2B3C4D, SessionId.parseHex("  1a2b3c4d  "));
    }

    @Test
    @DisplayName("format 与 parseHex 往返一致")
    void roundTrip() {
        int[] samples = {1, 42, 0x1A2B3C4D, 0x7FFFFFFF, 0x0000ABCD};
        for (int sample : samples) {
            assertEquals(sample, SessionId.parseHex(SessionId.format(sample)),
                    "round trip failed for " + sample);
            assertEquals(sample, SessionId.parseHex(SessionId.formatPrefixed(sample)),
                    "round trip failed for prefixed " + sample);
        }
    }

    @Test
    @DisplayName("非法/越界的会话号返回 null，不抛异常")
    void rejectsInvalidValues() {
        assertNull(SessionId.parseHex(null));
        assertNull(SessionId.parseHex(""));
        assertNull(SessionId.parseHex("   "));
        assertNull(SessionId.parseHex("0x"));
        assertNull(SessionId.parseHex("hello"));
        assertNull(SessionId.parseHex("-1"));
        // 31 位正数的上限是 0x7fffffff；再大在 int 上会变负数
        assertNull(SessionId.parseHex("80000000"));
        assertNull(SessionId.parseHex("ffffffffff"));
    }

    @Test
    @DisplayName("parseDecimal 只接受十进制，用于十进制输入的兼容回退")
    void parsesDecimalAsFallback() {
        assertEquals(123456789, SessionId.parseDecimal("123456789"));
        assertEquals(2147483647, SessionId.parseDecimal("2147483647"));
        assertNull(SessionId.parseDecimal("1a2b3c4d"));
        assertNull(SessionId.parseDecimal("2147483648"));
        assertNull(SessionId.parseDecimal(""));
        assertNull(SessionId.parseDecimal(null));
    }
}
