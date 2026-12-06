package org.slackerdb.installer.framework.engine;

/** 中止请求（Web 的“中止”按钮、终端的 Ctrl-C）。引擎在步骤之间检查；已开始的步骤会执行完或自行检查。 */
public final class AbortSignal {

    private volatile boolean requested;

    public void request() {
        requested = true;
    }

    public boolean requested() {
        return requested;
    }
}
