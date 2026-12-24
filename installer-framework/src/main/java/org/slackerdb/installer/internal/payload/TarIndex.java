package org.slackerdb.installer.internal.payload;

import org.slackerdb.installer.internal.i18n.I18n;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;

/**
 * 只读的 tar.gz 目录索引（ustar / GNU 长文件名 / pax 路径）。
 *
 * <p>安装时的解压由目标机上的 {@code tar} 完成；这里用于计算组件大小和裁剪清单，以及在本机取出个别文件（{@link #extract}）。</p>
 */
public final class TarIndex {

    private TarIndex() {
    }

    public static List<TarEntry> read(Path tarGz) throws IOException {
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(tarGz), 1 << 16), 1 << 16)) {
            return read(in);
        }
    }

    static List<TarEntry> read(InputStream in) throws IOException {
        return read(in, null, null);
    }

    /** 把 {@code filter} 选中的普通文件解到 {@code dir}（保持相对路径，不处理链接和权限）。 */
    static void extract(Path tarGz, Predicate<String> filter, Path dir) throws IOException {
        try (InputStream in = new GZIPInputStream(new BufferedInputStream(Files.newInputStream(tarGz), 1 << 16), 1 << 16)) {
            read(in, filter, dir.toAbsolutePath().normalize());
        }
    }

    private static List<TarEntry> read(InputStream in, Predicate<String> filter, Path dest) throws IOException {
        List<TarEntry> out = new ArrayList<>();
        byte[] header = new byte[512];
        String longName = null;
        String paxPath = null;
        while (true) {
            if (!readFully(in, header)) {
                break;
            }
            if (isZero(header)) {
                break;
            }
            String name = cstring(header, 0, 100);
            int mode = (int) octal(header, 100, 8);
            long size = size(header);
            char type = (char) header[156];
            String magic = cstring(header, 257, 6);
            if (magic.startsWith("ustar")) {
                String prefix = cstring(header, 345, 155);
                if (!prefix.isEmpty()) {
                    name = prefix + "/" + name;
                }
            }
            if (type == 'L') {
                longName = cstring(readData(in, size), 0, (int) size);
                continue;
            }
            if (type == 'x') {
                paxPath = paxPath(new String(readData(in, size), StandardCharsets.UTF_8));
                continue;
            }
            if (type == 'g') {
                skip(in, size);
                continue;
            }
            if (longName != null) {
                name = longName;
                longName = null;
            }
            if (paxPath != null) {
                name = paxPath;
                paxPath = null;
            }
            boolean dir = type == '5' || name.endsWith("/");
            boolean link = type == '2';
            String path = clean(name);
            if (!path.isEmpty()) {
                out.add(new TarEntry(path, dir ? 0 : size, dir, link, mode));
            }
            if (dest != null && !dir && (type == '0' || type == '\0' || type == '7') && filter.test(path)) {
                Path file = dest.resolve(path).normalize();
                if (!file.startsWith(dest)) {
                    throw new IOException(path);
                }
                Files.createDirectories(file.getParent());
                try (OutputStream o = Files.newOutputStream(file)) {
                    copyExact(in, o, size);
                }
                skipExact(in, (512 - size % 512) % 512);
            } else if (type == '0' || type == '\0' || type == '7') {
                skip(in, size);
            } else if (!dir && !link && size > 0 && type != '1') {
                skip(in, size);
            }
        }
        return out;
    }

    static String clean(String name) {
        String s = name;
        while (s.startsWith("./")) {
            s = s.substring(2);
        }
        if (s.equals(".")) {
            return "";
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String paxPath(String records) {
        // 每条记录形如 "<len> key=value\n"
        int i = 0;
        String path = null;
        while (i < records.length()) {
            int sp = records.indexOf(' ', i);
            if (sp < 0) {
                break;
            }
            int len;
            try {
                len = Integer.parseInt(records.substring(i, sp));
            } catch (NumberFormatException e) {
                break;
            }
            // len 以字节计；pax 中的路径通常是 ASCII/UTF-8，这里按字符近似并以换行截断
            int nl = records.indexOf('\n', sp);
            String kv = records.substring(sp + 1, nl < 0 ? records.length() : nl);
            if (kv.startsWith("path=")) {
                path = kv.substring(5);
            }
            i = nl < 0 ? records.length() : nl + 1;
            if (len <= 0) {
                break;
            }
        }
        return path;
    }

    private static long size(byte[] h) {
        if ((h[124] & 0x80) != 0) {
            long v = 0;
            for (int i = 125; i < 136; i++) {
                v = (v << 8) | (h[i] & 0xff);
            }
            return v;
        }
        return octal(h, 124, 12);
    }

    private static long octal(byte[] h, int off, int len) {
        long v = 0;
        for (int i = off; i < off + len; i++) {
            byte b = h[i];
            if (b == 0 || b == ' ') {
                if (v != 0) {
                    break;
                }
                continue;
            }
            if (b < '0' || b > '7') {
                break;
            }
            v = (v << 3) + (b - '0');
        }
        return v;
    }

    private static String cstring(byte[] b, int off, int len) {
        int end = off;
        while (end < off + len && end < b.length && b[end] != 0) {
            end++;
        }
        return new String(b, off, end - off, StandardCharsets.UTF_8);
    }

    private static boolean isZero(byte[] b) {
        for (byte x : b) {
            if (x != 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean readFully(InputStream in, byte[] buf) throws IOException {
        int n = 0;
        while (n < buf.length) {
            int r = in.read(buf, n, buf.length - n);
            if (r < 0) {
                return false;
            }
            n += r;
        }
        return true;
    }

    private static byte[] readData(InputStream in, long size) throws IOException {
        if (size > 16 * 1024 * 1024) {
            throw new IOException(I18n.t("tar.headerTooLarge", size));
        }
        byte[] data = new byte[(int) size];
        if (!readFully(in, data)) {
            throw new IOException(I18n.t("tar.truncated"));
        }
        long pad = (512 - size % 512) % 512;
        skipExact(in, pad);
        return data;
    }

    private static void skip(InputStream in, long size) throws IOException {
        long total = size + (512 - size % 512) % 512;
        skipExact(in, total);
    }

    private static void copyExact(InputStream in, OutputStream out, long n) throws IOException {
        byte[] buf = new byte[1 << 16];
        long left = n;
        while (left > 0) {
            int r = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (r < 0) {
                throw new IOException(I18n.t("tar.truncated"));
            }
            out.write(buf, 0, r);
            left -= r;
        }
    }

    private static void skipExact(InputStream in, long n) throws IOException {
        long left = n;
        while (left > 0) {
            long s = in.skip(left);
            if (s <= 0) {
                if (in.read() < 0) {
                    throw new IOException(I18n.t("tar.truncated"));
                }
                s = 1;
            }
            left -= s;
        }
    }
}
