package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SelectSoftwareTargetPage;

/**
 * 程序目录。全新安装时按框架规则检查；管理类操作要求目录里已有 SlackerDB 的安装
 * （addNodes 的新节点除外：它们按全新安装检查）。
 */
public class DbTargetPage extends SelectSoftwareTargetPage {

    public static final String MARKER = ".installed";

    @Override
    public void init() {
        setDefaultTargetDirectory(isWindows() ? "C:\\slackerdb" : "/opt/slackerdb");
    }

    @Override
    public Result checkAccess(Host host, String dir) {
        Operation op = OperationPage.op(this::getString);
        if (op == Operation.INSTALL || (op == Operation.ADD_NODES && getList(Keys.ADD_NODES).contains(host.name()))) {
            return super.checkAccess(host, dir);
        }
        // 框架的路径统一用 / 分隔（Windows 也接受）；按平台拼 \ 会让本机模拟的 Windows 节点找错文件
        if (!host.exists(dir + "/" + MARKER)) {
            return Result.error(DIR, msg("page.target.notInstalled", host.name(), dir));
        }
        return Result.ok();
    }
}
