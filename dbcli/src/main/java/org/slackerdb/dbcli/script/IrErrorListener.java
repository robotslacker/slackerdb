package org.slackerdb.dbcli.script;

import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;

/**
 * 词法/语法错误监听器：把 ANTLR 的报错归一成"一条错误码 + 一条冻结文案"。
 *
 * <p>三条契约（字节级，被生产控制流依赖，改不得）：</p>
 * <ol>
 *   <li>报错信息以 {@code "missing SQL_END"} 开头 ⇒ 只是"语句还没写完"：
 *       {@code isFinished=false}、{@code errorCode=1}、{@code errorMsg=msg}（原文，不加前后缀）；</li>
 *   <li>其余报错 ⇒ {@code errorCode=1}、{@code errorMsg="line"+line+":"+column+"  "+msg+" "}
 *       （**冒号后两个空格、结尾一个空格**）；</li>
 *   <li>多次报错时**后一次覆盖前一次**，因此取到的是"最后一个错"。</li>
 * </ol>
 */
public class IrErrorListener extends BaseErrorListener {

    /** 如果成功，返回 0；如果失败，返回 1。 */
    private int errorCode = 0;

    /** 解析是否正常完成。 */
    private boolean isFinished = true;

    /** 如果成功，返回空串；如果失败，返回解析的错误提示信息。 */
    private String errorMsg = "";

    public int getErrorCode() {
        return this.errorCode;
    }

    public boolean isFinished() {
        return this.isFinished;
    }

    public String getErrorMsg() {
        return this.errorMsg;
    }

    @Override
    public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line, int charPositionInLine,
                            String msg, RecognitionException e) {
        if (msg != null && msg.startsWith("missing SQL_END")) {
            // 语句还没结束，继续读下一行
            this.isFinished = false;
            this.errorCode = 1;
            this.errorMsg = msg;
        } else {
            // 冻结文案：冒号后两个空格、结尾一个空格
            this.errorCode = 1;
            this.errorMsg = "line" + line + ":" + charPositionInLine + "  " + msg + " ";
        }
        super.syntaxError(recognizer, offendingSymbol, line, charPositionInLine, msg, e);
    }
}
