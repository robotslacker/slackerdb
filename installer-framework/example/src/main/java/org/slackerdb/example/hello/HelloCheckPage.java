package org.slackerdb.example.hello;

import org.slackerdb.installer.Checks;
import org.slackerdb.installer.SystemCheckPage;

/** 系统检查页：列出要检查的项目。框架另外总会检查平台、权限、安装目录和数据目录。 */
public class HelloCheckPage extends SystemCheckPage {

    @Override
    public void init() {
        addCheck(Checks.diskSpace("install.dir", "100MB"));
        addCheck(Checks.diskSpace("hello.dataDir", "1GB").warnOnly());
    }
}
