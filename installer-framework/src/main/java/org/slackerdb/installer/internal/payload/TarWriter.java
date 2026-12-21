package org.slackerdb.installer.internal.payload;

import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPOutputStream;

/**
 * 生成 tar.gz（ustar，超长路径用 GNU 'L' 扩展）。供测试构造 payload、以及分发目录（{@code ActionContext.distribute}）时打包；
 * 正式安装包由 {@code pack.sh} 调用系统 tar。
 */
public final class TarWriter implements Closeable {

    private final OutputStream out;

    public TarWriter(Path tarGz) throws IOException {
        this.out = new GZIPOutputStream(Files.newOutputStream(tarGz));
    }

    public TarWriter directory(String path) throws IOException {
        entry(path.endsWith("/") ? path : path + "/", new byte[0], 0755, '5');
        return this;
    }

    public TarWriter file(String path, String content) throws IOException {
        return file(path, content.getBytes(StandardCharsets.UTF_8), 0644);
    }

    public TarWriter file(String path, byte[] content, int mode) throws IOException {
        entry(path, content, mode, '0');
        return this;
    }

    /** 从文件流式写入（不整个读进内存）。 */
    public TarWriter file(String path, Path source, int mode) throws IOException {
        long size = Files.size(source);
        header(path, size, mode, '0');
        try (var in = Files.newInputStream(source)) {
            long n = in.transferTo(out);
            if (n != size) {
                throw new IOException("file changed while packing: " + source);
            }
        }
        pad(size);
        return this;
    }

    private void entry(String path, byte[] content, int mode, char type) throws IOException {
        header(path, content.length, mode, type);
        out.write(content);
        pad(content.length);
    }

    private void header(String path, long size, int mode, char type) throws IOException {
        byte[] name = path.getBytes(StandardCharsets.UTF_8);
        if (name.length > 100) {
            byte[] longName = new byte[name.length + 1];
            System.arraycopy(name, 0, longName, 0, name.length);
            writeHeader("././@LongLink".getBytes(StandardCharsets.US_ASCII), longName.length, 0644, 'L');
            out.write(longName);
            pad(longName.length);
            name = java.util.Arrays.copyOf(name, 100);
        }
        writeHeader(name, size, mode, type);
    }

    private void writeHeader(byte[] name, long size, int mode, char type) throws IOException {
        byte[] h = new byte[512];
        System.arraycopy(name, 0, h, 0, Math.min(100, name.length));
        putOctal(h, 100, 8, mode);
        putOctal(h, 108, 8, 0);
        putOctal(h, 116, 8, 0);
        putOctal(h, 124, 12, size);
        putOctal(h, 136, 12, System.currentTimeMillis() / 1000);
        for (int i = 148; i < 156; i++) {
            h[i] = ' ';
        }
        h[156] = (byte) type;
        byte[] magic = "ustar\u000000".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(magic, 0, h, 257, magic.length);
        long sum = 0;
        for (byte b : h) {
            sum += b & 0xff;
        }
        String chk = String.format("%06o", sum);
        System.arraycopy(chk.getBytes(StandardCharsets.US_ASCII), 0, h, 148, 6);
        h[154] = 0;
        h[155] = ' ';
        out.write(h);
    }

    private static void putOctal(byte[] h, int off, int len, long v) {
        String s = String.format("%0" + (len - 1) + "o", v);
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, h, off, Math.min(b.length, len - 1));
        h[off + len - 1] = 0;
    }

    private void pad(long size) throws IOException {
        long p = (512 - size % 512) % 512;
        out.write(new byte[(int) p]);
    }

    @Override
    public void close() throws IOException {
        out.write(new byte[1024]);
        out.close();
    }
}
