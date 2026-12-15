package org.slackerdb.example.hello;

import org.slackerdb.installer.Host;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SelectSoftwareTargetPage;

/**
 * 程序目录页：在默认页面的基础上
 * <ul>
 *   <li>设置默认目录；</li>
 *   <li>checkUid：不建议用 root 安装（只是警告，可以继续）；</li>
 *   <li>checkAccess：在框架默认检查之外，再要求路径里没有空格；</li>
 *   <li>onNext：目录里已经装过时，问一下是否覆盖。</li>
 * </ul>
 * 这些方法在 Web 向导和终端安装（install.sh -f）中都会执行。
 */
public class HelloTargetPage extends SelectSoftwareTargetPage {

    @Override
    public void init() {
        setDefaultTargetDirectory(isWindows() ? "C:\\hello" : "/opt/hello");
    }

    @Override
    public Result checkUid(Host host) {
        if (host.isRoot()) {
            return Result.warn(msg("hello.target.rootWarning"));
        }
        return Result.ok();
    }

    @Override
    public Result checkAccess(Host host, String dir) {
        Result r = super.checkAccess(host, dir);   // 先做框架的默认检查
        if (!r.isOk()) {
            return r;
        }
        if (dir.contains(" ")) {
            return Result.error(DIR, msg("hello.target.noSpaces"));
        }
        return Result.ok();
    }

    @Override
    public boolean onNext() {
        if (host().exists(getTargetDirectory() + "/.installed")) {
            return confirm(msg("hello.target.overwrite"));
        }
        return true;
    }
}
