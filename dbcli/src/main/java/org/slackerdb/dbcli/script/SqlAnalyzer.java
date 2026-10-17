package org.slackerdb.dbcli.script;

import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.Token;
import org.slackerdb.dbcli.antlr.SQLLexer;
import org.slackerdb.dbcli.antlr.SQLParser;

import java.util.Map;

/**
 * SQL 分析入口：把一段脚本文本分析成"是否完成 + IR + 错误码/错误信息"。
 *
 * <p>三类错误源的合并顺序**已冻结**（改顺序会改变文案，因此不能动）：</p>
 * <ol>
 *   <li>{@code isFinished}：访问器先给，词法监听器与语法监听器只能把它压成 false；</li>
 *   <li>{@code errorCode}/{@code errorMsg}：先取访问器，再被词法监听器覆盖，最后被语法监听器覆盖；</li>
 *   <li>访问器若有非空 {@code errorMsg}，则以 {@code "<访问器消息> < <前面的消息>"} 前置拼接。</li>
 * </ol>
 *
 * <p>解析前必须先 {@code strip()} 首尾空白：否则累积缓冲末尾的换行会变成 CRLF token，
 * 让 {@code prog : command EOF} 报 "extraneous input"。
 * 内部换行必须保留。</p>
 */
public final class SqlAnalyzer {

    private SqlAnalyzer() {
    }

    /**
     * 分析结果四元组（{@code isFinished} / {@code parsedObject} / {@code errorCode} / {@code errorMsg}）。
     *
     * @param isFinished   解析是否正常完成（false 表示"语句还没写完"或报错）
     * @param parsedObject IR 结果（{@code dict} 等价物），空输入时为 null
     * @param errorCode    0 成功 / 1 有错 / -1 访问器异常
     * @param errorMsg     错误提示（成功为 null）
     */
    public record Result(boolean isFinished, Map<String, Object> parsedObject, int errorCode, String errorMsg) {
    }

    /** 默认命名空间是 SQL（命名空间只有这一个取值）。 */
    public static Result analyze(String sqlCommandPlainText) {
        return analyze(sqlCommandPlainText, "SQL");
    }

    public static Result analyze(String sqlCommandPlainText, String defaultNameSpace) {
        // 去除语句可能的前导换行或者空格
        String sqlText = sqlCommandPlainText == null ? "" : sqlCommandPlainText.strip();

        // 调用 Antlr 进行语法解析，并自定义错误监听
        IrErrorListener lexerListener = new IrErrorListener();
        SQLLexer lexer = new SQLLexer(CharStreams.fromString(sqlText));
        lexer.removeErrorListeners();
        lexer.addErrorListener(lexerListener);

        IrErrorListener parserListener = new IrErrorListener();
        CommonTokenStream tokenStream = new CommonTokenStream(lexer);
        SQLParser parser = new SQLParser(tokenStream);
        parser.removeErrorListeners();
        parser.addErrorListener(parserListener);

        SQLParser.ProgContext tree = parser.prog();

        SqlIrVisitor visitor = new SqlIrVisitor(tokenStream, defaultNameSpace);
        visitor.visit(tree);

        // 词法和语法解析，任何一个失败，都认为失败
        boolean isFinished = visitor.isFinished();
        if (!lexerListener.isFinished()) {
            isFinished = false;
        }
        if (!parserListener.isFinished()) {
            isFinished = false;
        }

        int errorCode = visitor.getErrorCode();
        String errorMsg = null;
        if (lexerListener.getErrorCode() != 0) {
            errorCode = lexerListener.getErrorCode();
            errorMsg = lexerListener.getErrorMsg();
        }
        if (parserListener.getErrorCode() != 0) {
            errorCode = parserListener.getErrorCode();
            errorMsg = parserListener.getErrorMsg();
        }
        String parseErrorMsg = visitor.getErrorMsg();
        if (parseErrorMsg != null && !parseErrorMsg.strip().isEmpty()) {
            if (errorMsg != null) {
                // 如果访问器有错误信息，则把访问器的错误消息前置
                errorMsg = parseErrorMsg + " < " + errorMsg;
            } else {
                errorMsg = parseErrorMsg;
            }
        }

        // 未闭合的美元引号：词法把落单的 '$$' 归成 SQL_DOLLAR_OPEN（成对的整块由 SQL_DOLLAR_QUOTE 吃下），
        // 说明函数体/脚本块还没写完，后面的 ';' 属于正文，不能当语句终结符。
        // 放在最后：它比 "missing SQL_END" 更贴近根因（差的是闭合的 $$，不是终结符），
        // 因此这里覆盖文案；没有落单 '$$' 的输入完全不受影响。
        if (hasUnclosedDollarQuote(tokenStream)) {
            isFinished = false;
            errorCode = 1;
            errorMsg = "unclosed dollar-quoted string";
        }
        return new Result(isFinished, visitor.getParsedObject(), errorCode, errorMsg);
    }

    /** 词法流里是否出现过"落单的 '$$'"（= 美元引号体没写完）。 */
    private static boolean hasUnclosedDollarQuote(CommonTokenStream tokenStream) {
        for (Token token : tokenStream.getTokens()) {
            if (token.getType() == SQLLexer.SQL_DOLLAR_OPEN) {
                return true;
            }
        }
        return false;
    }
}
