package org.slackerdb.installer.framework.check;

/**
 * 单项检查结果。
 *
 * @param passed 是否通过
 * @param actual 实测值或结论，如“剩余 12.3 GB”
 * @param hint   未通过时的修复建议
 */
public record CheckResult(boolean passed, String actual, String hint) {

    public static CheckResult pass(String actual) {
        return new CheckResult(true, actual, null);
    }

    public static CheckResult fail(String actual, String hint) {
        return new CheckResult(false, actual, hint);
    }
}
