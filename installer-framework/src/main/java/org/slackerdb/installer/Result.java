package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
/**
 * 页面回调与检查的结论：通过、警告（提示后可继续）、错误（停在本页）。
 *
 * <pre>
 * return Result.ok();
 * return Result.warn("当前以 root 运行");
 * return Result.error("路径不能包含空格");
 * return Result.error("db.port", "端口已被占用");   // 错误显示在字段 db.port 下方
 * </pre>
 */
public final class Result {

    public enum Level { OK, INFO, WARN, ERROR }

    private static final Result OK = new Result(Level.OK, null, null);

    private final Level level;
    private final String key;
    private final String message;

    private Result(Level level, String key, String message) {
        this.level = level;
        this.key = key;
        this.message = message;
    }

    public static Result ok() {
        return OK;
    }

    /** 只是告知，不影响继续。 */
    public static Result info(String message) {
        return new Result(Level.INFO, null, message);
    }

    public static Result warn(String message) {
        return new Result(Level.WARN, null, message);
    }

    public static Result warn(String key, String message) {
        return new Result(Level.WARN, key, message);
    }

    public static Result error(String message) {
        return new Result(Level.ERROR, null, message);
    }

    /** 与某个字段关联的错误：Web 中显示在该字段下方。 */
    public static Result error(String key, String message) {
        return new Result(Level.ERROR, key, message);
    }

    /** 通过（OK 或 INFO）。 */
    public boolean isOk() {
        return level == Level.OK || level == Level.INFO;
    }

    public boolean isWarn() {
        return level == Level.WARN;
    }

    public boolean isError() {
        return level == Level.ERROR;
    }

    public Level level() {
        return level;
    }

    /** 关联的变量 key，可以为空。 */
    public String key() {
        return key;
    }

    public String message() {
        return message;
    }

    /** 加上前缀（集群模式下框架用节点名做前缀）。 */
    public Result prefixed(String prefix) {
        return message == null ? this : new Result(level, key, prefix + message);
    }

    @Override
    public String toString() {
        return message == null ? "OK" : I18n.t("result.toString", level, (key == null ? "" : " " + key), message);
    }
}
