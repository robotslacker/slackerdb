package org.slackerdb.dbcli.engine;

/**
 * 变量替换的可读错误（决策 3：不支持表达式，写错了要**明确报错**而不是静默留原文）。
 *
 * <p>触发场景：{@code {{a+b}}} 这类含运算符/函数调用的替换目标、空变量名、map 规则文件缺失或正则非法。
 * 消息一行、可直接打印到 stderr。</p>
 */
public class VariableExpressionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public VariableExpressionException(String message) {
        super(message);
    }

    public VariableExpressionException(String message, Throwable cause) {
        super(message, cause);
    }
}
