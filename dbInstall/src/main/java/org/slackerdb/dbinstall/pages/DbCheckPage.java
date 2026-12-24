package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.checks.ConsolePortCheck;
import org.slackerdb.dbinstall.checks.DbPortsCheck;
import org.slackerdb.dbinstall.checks.OpCheck;
import org.slackerdb.dbinstall.checks.SiloCheck;
import org.slackerdb.dbinstall.checks.TmpExecCheck;
import org.slackerdb.installer.Checks;
import org.slackerdb.installer.SystemCheckPage;

/**
 * 安装前检查（设计第 10 节）。框架另外总会检查平台、权限、安装目录（或已有安装）和数据目录。
 * 共享存储探针 {@code shared.probe} 要用安装好的 JDK 和 DuckDB 执行，所以放在安装动作里（失败时回滚该节点）。
 */
public class DbCheckPage extends SystemCheckPage {

    @Override
    public void init() {
        addCheck(new OpCheck(Operation::installsProgram, Checks.diskSpace("install.dir", "2GB")));
        addCheck(new OpCheck(Operation::installsProgram, Checks.glibc("2.28")));
        addCheck(new OpCheck(Operation::installsProgram, Checks.memory("8GB").warnOnly()));
        addCheck(new OpCheck(Operation::installsProgram, Checks.ulimitNofile(65535).warnOnly()));
        addCheck(new OpCheck(Operation::installsProgram, Checks.selinux().warnOnly()));
        addCheck(TmpExecCheck.class);
        addCheck(SiloCheck.class);
        addCheck(ConsolePortCheck.class);
        addCheck(DbPortsCheck.class);
    }
}
