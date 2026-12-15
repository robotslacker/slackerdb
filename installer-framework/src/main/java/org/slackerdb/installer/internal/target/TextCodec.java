package org.slackerdb.installer.internal.target;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * 本机文本与命令输出的编码处理。
 *
 * <p>规则：先按严格 UTF-8 解码；不是合法 UTF-8 时按系统本地编码（Windows 中文系统为 GBK）解码。
 * 修改已有文件时沿用文件原来的编码（含 UTF-8 BOM），避免把 GBK 配置里的非 ASCII 内容改坏；
 * 新文件一律用 UTF-8（无 BOM）。</p>
 */
public final class TextCodec {

    private static final byte[] BOM = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};

    private TextCodec() {
    }

    /** 解码结果：文本、检测到的编码、原文件是否带 UTF-8 BOM。 */
    public record Decoded(String text, Charset charset, boolean bom) {
    }

    /** 系统本地编码（JDK 17+ 的 {@code native.encoding}；取不到时用默认编码）。 */
    public static Charset nativeCharset() {
        String name = System.getProperty("native.encoding");
        if (name != null) {
            try {
                return Charset.forName(name);
            } catch (RuntimeException ignored) {
                // 回退到默认编码
            }
        }
        return Charset.defaultCharset();
    }

    public static Decoded decode(byte[] bytes) {
        boolean bom = bytes.length >= 3 && bytes[0] == BOM[0] && bytes[1] == BOM[1] && bytes[2] == BOM[2];
        byte[] body = bom ? Arrays.copyOfRange(bytes, 3, bytes.length) : bytes;
        try {
            String s = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(body)).toString();
            return new Decoded(s, StandardCharsets.UTF_8, bom);
        } catch (CharacterCodingException e) {
            Charset cs = nativeCharset();
            return new Decoded(new String(body, cs), cs, false);
        }
    }

    public static String decodeText(byte[] bytes) {
        return decode(bytes).text();
    }

    /** 按原编码编码；新内容在原编码里无法表示时改用 UTF-8（保证不丢字符）。 */
    public static byte[] encode(String text, Charset charset, boolean bom) {
        Charset cs = charset;
        if (!cs.newEncoder().canEncode(text)) {
            cs = StandardCharsets.UTF_8;
            bom = false;
        }
        byte[] body = text.getBytes(cs);
        if (!bom || !StandardCharsets.UTF_8.equals(cs)) {
            return body;
        }
        byte[] out = new byte[body.length + BOM.length];
        System.arraycopy(BOM, 0, out, 0, BOM.length);
        System.arraycopy(body, 0, out, BOM.length, body.length);
        return out;
    }
}
