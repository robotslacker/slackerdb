package org.slackerdb.dbmoraine;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/** 识别 moraine 元数据。 */
public final class Moraine {

    /**
     * {@code ducklake_meta=moraine:s3://...?rest_port=<port>}：集群主节点 DuckLake REST 服务的端口。
     * 由 slackerdb 使用，不传给 moraine。
     */
    public static final String REST_PORT_OPTION = "rest_port";

    private Moraine() {
    }

    /** {@code ducklake_meta}（可带 {@code ducklake:} 前缀）是否指向 moraine。 */
    public static boolean isMoraine(String ducklakeMeta) {
        if (ducklakeMeta == null) {
            return false;
        }
        return stripDucklakePrefix(ducklakeMeta.trim()).toLowerCase(Locale.ROOT).startsWith("moraine:");
    }

    /** 去掉可选的 {@code ducklake:} 前缀。 */
    public static String stripDucklakePrefix(String ducklakeMeta) {
        String meta = ducklakeMeta.trim();
        return meta.regionMatches(true, 0, "ducklake:", 0, "ducklake:".length())
                ? meta.substring("ducklake:".length()) : meta;
    }

    /** 去掉 {@code ?} 之后的查询串。 */
    public static String withoutQuery(String ducklakeMeta) {
        String meta = stripDucklakePrefix(ducklakeMeta);
        int q = meta.indexOf('?');
        return q < 0 ? meta : meta.substring(0, q);
    }

    /**
     * {@code ducklake_meta} 查询串里的 {@value #REST_PORT_OPTION}。
     *
     * @return 端口；没有写时返回 0，写了但不是 1–65535 的整数时返回 -1
     */
    public static int restPort(String ducklakeMeta) {
        if (ducklakeMeta == null) {
            return 0;
        }
        String meta = stripDucklakePrefix(ducklakeMeta);
        int q = meta.indexOf('?');
        if (q < 0) {
            return 0;
        }
        for (String part : meta.substring(q + 1).split("&")) {
            int eq = part.indexOf('=');
            String key = URLDecoder.decode(eq < 0 ? part : part.substring(0, eq), StandardCharsets.UTF_8)
                    .trim().toLowerCase(Locale.ROOT);
            if (!key.equals(REST_PORT_OPTION)) {
                continue;
            }
            try {
                int port = Integer.parseInt(eq < 0 ? "" : part.substring(eq + 1).trim());
                return port > 0 && port <= 65535 ? port : -1;
            } catch (NumberFormatException e) {
                return -1;
            }
        }
        return 0;
    }
}
