package org.slackerdb.dbcli.engine;

import java.util.ArrayList;
import java.util.List;

/**
 * 累积缓冲的**顶层 {@code ;} 切分**：把"一行多条语句"（{@code select 1; select 2;}）拆成可逐条分析执行的片段。
 *
 * <h2>什么算"顶层"</h2>
 * <p>下面这些位置上的 {@code ;} <b>不算</b>语句分隔符：</p>
 * <ol>
 *   <li>单引号 / 双引号字符串内部（{@code insert into t values ('a;b')}）；反斜杠转义也算在字符串内；</li>
 *   <li>行注释内部：{@code --} 到行尾（SQL 惯例，任意位置生效）、{@code #} 到行尾（本引擎只把**行首**的
 *       {@code #} 当注释，与既有"注释行"判定一致）；</li>
 *   <li>{@code {% ... %}} 断言外观内部（它的 {@code ;} 是断言正文的一部分）。</li>
 * </ol>
 *
 * <h2>只给"切分点"，不替调用方决定哪一段能执行</h2>
 * <p>本类只做词法层面的定位。{@code select 1;} 与 {@code create procedure p() begin … } 里的
 * {@code select 2;} 在词法上长得一样，只有 {@code SqlAnalyzer} 知道后者"还没写完"
 * （{@code isFinished=false}）。因此调用方（{@link ScriptSession}）的用法是：
 * 依次尝试"到第 i 个切分点为止的前缀"，第一个被分析器接受的前缀才被消费；
 * 一个都不接受时退回"整段当一条语句"（即切换前的既有行为）。</p>
 */
public final class StatementSplitter {

    private StatementSplitter() {
    }

    /**
     * 顶层 {@code ;} 的位置（**独占式**下标：{@code end} 指向分号之后一位，可直接做 {@code substring} 的右边界）。
     *
     * <p>按出现顺序返回；调用方对第 i 个位置取前缀 {@code text.substring(0, end)} 即为"第 i 条候选语句"。</p>
     */
    public static List<Integer> topLevelSemicolons(String text) {
        return scan(text).semicolons();
    }

    /**
     * 这段文本是否"只有空白与注释"。
     *
     * <p>用途：消费掉一条语句后，缓冲里可能只剩 {@code " -- 注释"} 这类残渣；若不当成空，
     * 交互式控制台会一直显示续行提示、脚本末尾还会误报 "Incomplete statement"。</p>
     */
    public static boolean isBlankOrCommentOnly(String text) {
        return !scan(text).hasCode();
    }

    /** 一次扫描的结果：切分点 + "是否出现过有效代码"。 */
    private record Scan(List<Integer> semicolons, boolean hasCode) {
    }

    /**
     * 单遍字符扫描（引号 / 注释 / 花括号三态）。
     *
     * <p>换行<b>原样保留在文本里</b>（只跳过注释正文），这样调用方的行号换算不受影响。</p>
     */
    private static Scan scan(String text) {
        List<Integer> semicolons = new ArrayList<>();
        boolean hasCode = false;
        String body = text == null ? "" : text;
        int length = body.length();
        int index = 0;
        boolean inSingleQuote = false;
        boolean inDoubleQuote = false;
        boolean inAssertBraces = false;
        boolean atLineStart = true;
        while (index < length) {
            char character = body.charAt(index);
            if (inSingleQuote || inDoubleQuote) {
                char quote = inSingleQuote ? '\'' : '"';
                if (character == '\\' && index + 1 < length) {
                    index += 2;
                    continue;
                }
                if (character == quote) {
                    inSingleQuote = false;
                    inDoubleQuote = false;
                }
                index++;
                continue;
            }
            if (inAssertBraces) {
                if (character == '%' && index + 1 < length && body.charAt(index + 1) == '}') {
                    inAssertBraces = false;
                    index += 2;
                    continue;
                }
                index++;
                continue;
            }
            if (character == '\n') {
                atLineStart = true;
                index++;
                continue;
            }
            if (character == '-' && index + 1 < length && body.charAt(index + 1) == '-') {
                index = endOfLine(body, index);
                continue;
            }
            if (character == '#' && atLineStart) {
                index = endOfLine(body, index);
                continue;
            }
            if (character == '{' && index + 1 < length && body.charAt(index + 1) == '%') {
                inAssertBraces = true;
                hasCode = true;
                atLineStart = false;
                index += 2;
                continue;
            }
            if (character == '\'') {
                inSingleQuote = true;
                hasCode = true;
                atLineStart = false;
                index++;
                continue;
            }
            if (character == '"') {
                inDoubleQuote = true;
                hasCode = true;
                atLineStart = false;
                index++;
                continue;
            }
            if (character == ';') {
                semicolons.add(index + 1);
                hasCode = true;
                atLineStart = false;
                index++;
                continue;
            }
            if (!Character.isWhitespace(character)) {
                hasCode = true;
                atLineStart = false;
            }
            index++;
        }
        return new Scan(semicolons, hasCode);
    }

    /** 注释起点 → 行尾（不吞掉换行本身）。 */
    private static int endOfLine(String text, int from) {
        int index = from;
        while (index < text.length() && text.charAt(index) != '\n') {
            index++;
        }
        return index;
    }
}
