package org.slackerdb.dbinstall.pages;

import org.slackerdb.installer.ComponentsPage;

/** 组件只在安装程序时选择；管理类操作沿用响应文件里的组件（与当初安装时一致）。 */
public class DbComponentsPage extends ComponentsPage {

    @Override
    public boolean isVisible() {
        return super.isVisible() && OperationPage.op(this::getString).installsProgram();
    }
}
