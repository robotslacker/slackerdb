package org.slackerdb.dbcli.script;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code _CONNECT ... AS <name>} 的**分析前**文本切分。
 *
 * <p>为什么不把别名写进 ANTLR 连接语法：别名只是连接命令末尾的可选后缀，做成 token 会让
 * 连接解析失败时的 "expected token" 集合多一项，而错误文案是**冻结契约**（见
 * {@code IrErrorTextTest}）；这里在进解析器之前把后缀摘掉，解析器看到的仍是原来的连接串，
 * 分析结果上再补一个 {@code sessionName}。</p>
 *
 * <p>切分规则：先按空白切 token（引号里的空白不切），只有**倒数第二个 token 是 {@code AS}**
 * 且至少三个 token 时才认作别名；别名可加引号（因此可含空格）。这样 URL/参数里孤立的
 * {@code AS} 不会被误拆。切出来的 {@code body} 仍是完整的 {@code _connect ...} 文本
 * （含原来的结尾 {@code ;}），只是去掉了 {@code AS <name>}。</p>
 */
final class ConnectAlias {

    /** 切分结果：{@code body} 是去掉别名后的完整命令文本。 */
    record Split(String body, String alias) {
    }

    private static final String COMMAND = "_connect";

    private ConnectAlias() {
    }

    /**
     * 识别 {@code _CONNECT ... AS <name>}。
     *
     * @param text 分析器拿到的原文（可以带结尾 {@code ;}）
     * @return 切分结果；没有别名时返回 null
     */
    static Split split(String text) {
        String stripped = text == null ? "" : text.strip();
        if (!stripped.regionMatches(true, 0, COMMAND, 0, COMMAND.length())) {
            return null;
        }
        // 命令字必须是整词：`_connectx` 不是 _connect
        if (stripped.length() > COMMAND.length()
                && !Character.isWhitespace(stripped.charAt(COMMAND.length()))) {
            return null;
        }
        String connectText = stripped.substring(COMMAND.length()).strip();
        boolean semicolon = connectText.endsWith(";");
        if (semicolon) {
            connectText = connectText.substring(0, connectText.length() - 1).strip();
        }
        if (connectText.isEmpty() || connectText.indexOf('\n') >= 0) {
            return null;
        }
        List<String> tokens = tokenize(connectText);
        if (tokens.size() < 3 || !tokens.get(tokens.size() - 2).equalsIgnoreCase("AS")) {
            return null;
        }
        String alias = stripOuterQuotes(tokens.get(tokens.size() - 1));
        if (alias.isEmpty()) {
            return null;
        }
        String body = COMMAND + " " + String.join(" ", tokens.subList(0, tokens.size() - 2));
        if (semicolon) {
            body += ";";
        }
        return new Split(body, alias);
    }

    /** 按空白切 token：引号里的空白不切；引号保留在 token 里（后续去引号）。 */
    private static List<String> tokenize(String text) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        char quote = 0;
        for (int index = 0; index < text.length(); index++) {
            char character = text.charAt(index);
            if (quote != 0) {
                current.append(character);
                if (character == quote) {
                    quote = 0;
                }
            } else if (character == '"' || character == '\'') {
                quote = character;
                current.append(character);
            } else if (Character.isWhitespace(character)) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(character);
            }
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /** 去掉整段外层成对的单/双引号（没有引号就原样返回）。 */
    private static String stripOuterQuotes(String value) {
        String text = value == null ? "" : value.strip();
        if (text.length() >= 2) {
            char first = text.charAt(0);
            char last = text.charAt(text.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return text.substring(1, text.length() - 1).strip();
            }
        }
        return text;
    }
}
