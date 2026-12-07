package org.slackerdb.dbinstall.actions;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.installer.InstallFilesAction;

/** 复制程序文件（框架动作，按组件裁剪）：只在全新安装和添加节点时执行。 */
public class ProgramFilesAction extends InstallFilesAction {

    @Override
    public boolean isEnabled() {
        return Operation.of(getString(Keys.OPERATION)).installsProgram();
    }
}
