package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.InstallerPage;
import org.slackerdb.installer.Result;

/** 页面与用户的交互方式：Web 弹对话框，终端按 {@code --yes} 自动回答并打印消息。 */
public interface Interaction {

    /** 问一个“是/否”问题；Web 中阻塞到用户回答为止。 */
    boolean confirm(String message);

    /** 页面上的一条消息（info/warn/error）。 */
    void message(InstallerPage page, Result.Level level, String message);
}
