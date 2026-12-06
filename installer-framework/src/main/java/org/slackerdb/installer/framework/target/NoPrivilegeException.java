package org.slackerdb.installer.framework.target;

/** 目标机没有执行特权命令的权限。步骤不应自己捕获它，应改用 {@code StepContext.privileged(...)}。 */
public class NoPrivilegeException extends TargetException {

    public NoPrivilegeException(String message) {
        super(message);
    }
}
