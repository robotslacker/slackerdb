package org.slackerdb.installer.framework.step;

/** 步骤失败。消息应写清楚“哪里错、怎么修”，会原样显示给用户。 */
public class StepException extends RuntimeException {

    public StepException(String message) {
        super(message);
    }

    public StepException(String message, Throwable cause) {
        super(message, cause);
    }
}
