package org.slackerdb.installer.framework.engine;

/**
 * 节点日志。消息支持 {@code {}} 占位符；敏感值会被自动打码。
 * 日志同时进入终端/Web 进度、安装器本机日志和节点上的 {@code .install/run-*.log}。
 */
public interface NodeLog {

    void info(String message, Object... args);

    void warn(String message, Object... args);

    void error(String message, Object... args);

    static String format(String message, Object... args) {
        if (args == null || args.length == 0) {
            return message;
        }
        StringBuilder sb = new StringBuilder();
        int argIdx = 0;
        int i = 0;
        while (i < message.length()) {
            if (i + 1 < message.length() && message.charAt(i) == '{' && message.charAt(i + 1) == '}'
                    && argIdx < args.length) {
                sb.append(args[argIdx++]);
                i += 2;
            } else {
                sb.append(message.charAt(i++));
            }
        }
        return sb.toString();
    }
}
