package org.slackerdb.dbinstall.checks;

import org.slackerdb.installer.Host;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SystemCheck;

/**
 * {@code tmp.noexec}：DuckDB 的 JDBC 驱动把本地库解压到临时目录再加载，/tmp 以 noexec 挂载时 dbserver 无法启动。
 * 只是警告：可以在 JVM 参数里用 -Djava.io.tmpdir 指定别的目录。
 */
public class TmpExecCheck extends SystemCheck {

    @Override
    public void init() {
        setId("tmp.noexec");
        setDescription(msg("check.tmp.title"));
        setHint(msg("check.tmp.hint"));
        setWarnOnly(true);
    }

    @Override
    public Result check(Host host) {
        if (!host.isLinux() || !host.exists("/proc/mounts")) {
            return Result.ok();
        }
        for (String line : host.readText("/proc/mounts").split("\n")) {
            String[] f = line.trim().split("\\s+");
            if (f.length >= 4 && "/tmp".equals(f[1]) && ("," + f[3] + ",").contains(",noexec,")) {
                return Result.warn(msg("check.tmp.noexec"));
            }
        }
        return Result.ok();
    }
}
