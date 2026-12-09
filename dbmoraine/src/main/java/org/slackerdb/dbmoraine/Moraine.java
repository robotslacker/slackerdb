package org.slackerdb.dbmoraine;

import java.util.Locale;

/** 识别 moraine 元数据。 */
public final class Moraine {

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
}
