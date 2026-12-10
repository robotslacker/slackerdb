package org.slackerdb.dbserver.sql;

import java.util.Locale;

/**
 * 自动提交模式下，把一条普通查询的 prepare 与 execute 放进同一个 DuckDB 事务（"隐式事务"）。
 *
 * <p><b>为什么</b>：dbserver 对每条语句都先 {@code prepareStatement} 再 {@code execute}。自动提交时 DuckDB
 * 给这两步各开一个事务；DuckLake 每个事务都要重新取快照、重新取文件列表。REST 模式的成员上这些都是发往
 * 主节点的 HTTP 请求，于是每条查询的元数据请求做了两遍（E24 诊断：点查 4 次请求，事务内 1 次，
 * 成员多出的延迟 17 ms → 8 ms）。本地 DuckLake 上同样做两遍，只是便宜些。</p>
 *
 * <p><b>语义</b>：与 PostgreSQL 一致 —— 扩展协议从第一条消息到 Sync 本来就是一个隐式事务块，
 * 简单协议的一条查询也是。客户端看到的事务状态不变（ReadyForQuery 仍回 'I'）。</p>
 *
 * <p><b>范围刻意收窄</b>：只对单条普通查询（SELECT / WITH / FROM / TABLE / VALUES 开头、不含分号、
 * 不调用 ducklake_* / moraine_* 函数）开启。遇到任何其他语句（BEGIN / COMMIT、DML、DDL、COPY、
 * 维护函数、脚本……）之前先提交隐式事务，那些语句的行为与改动前完全一样。
 * 隐式事务里只有只读查询，提交不会冲突。</p>
 *
 * <p>可用 {@code -Dslackerdb.implicitQueryTransaction=false} 关闭。</p>
 */
public final class ImplicitTransaction {

    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("slackerdb.implicitQueryTransaction", "true"));

    private ImplicitTransaction() {
    }

    private static boolean hasSemicolonOutsideQuotes(String s) {
        char quote = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    quote = 0; // 转义的 '' / "" 相当于先出后进，结果一样
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '$' && !(i + 1 < s.length() && Character.isDigit(s.charAt(i + 1)))) {
                return true; // $$ / $tag$ 字符串：只出现在脚本、函数体里，按"不是普通查询"处理；$1 是参数
            } else if (c == ';') {
                return true;
            }
        }
        return false;
    }

    /** 能否放进隐式事务：单条、只读的普通查询。拿不准的一律返回 false。 */
    public static boolean isPlainQuery(String sql) {
        if (!ENABLED || sql == null) {
            return false;
        }
        String s = SqlCommentStripper.stripComments(sql).strip();
        while (s.endsWith(";")) {
            s = s.substring(0, s.length() - 1).strip();
        }
        if (s.isEmpty() || hasSemicolonOutsideQuotes(s)) {
            return false;
        }
        int i = 0;
        while (i < s.length() && (s.charAt(i) == '(' || Character.isWhitespace(s.charAt(i)))) {
            i++;
        }
        int j = i;
        while (j < s.length() && Character.isLetter(s.charAt(j))) {
            j++;
        }
        String first = s.substring(i, j).toUpperCase(Locale.ROOT);
        if (!(first.equals("SELECT") || first.equals("WITH") || first.equals("FROM")
                || first.equals("TABLE") || first.equals("VALUES"))) {
            return false;
        }
        String lower = s.toLowerCase(Locale.ROOT);
        return !lower.contains("ducklake_") && !lower.contains("moraine_");
    }
}
