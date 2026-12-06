package org.slackerdb.installer.framework.target;

/** 访问目标机失败（连接、执行、文件操作）。 */
public class TargetException extends RuntimeException {

    public TargetException(String message) {
        super(message);
    }

    public TargetException(String message, Throwable cause) {
        super(message, cause);
    }
}
