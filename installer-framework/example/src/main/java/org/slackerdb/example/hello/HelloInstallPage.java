package org.slackerdb.example.hello;

import org.slackerdb.installer.InstallFilesAction;
import org.slackerdb.installer.InstallPage;

/** 安装页：按顺序列出安装动作。进度、日志、失败回滚都由框架负责。 */
public class HelloInstallPage extends InstallPage {

    @Override
    public void init() {
        addAction(InstallFilesAction.class);   // 1. 复制程序文件（框架提供）
        addAction(HelloConfigAction.class);    // 2. 生成配置文件
        addAction(HelloService.class);         // 3. 注册系统服务并启动
    }
}
