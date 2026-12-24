package org.slackerdb.dbinstall.checks;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.dbinstall.model.NodeLayout;
import org.slackerdb.dbinstall.model.SiloSettings;
import org.slackerdb.installer.Host;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.SystemCheck;

/**
 * {@code silo}：安装 silo 的节点上端口空闲、目录可用、能注册服务；已经装过 silo 的节点布局没有改变
 * （silo 不支持改变已有集群的节点和目录）。
 */
public class SiloCheck extends SystemCheck {

    @Override
    public void init() {
        setId("silo");
        setDescription(msg("check.silo.title"));
    }

    @Override
    public Result check(Host host) {
        if (Operation.of(getString(Keys.OPERATION)) != Operation.INSTALL) {
            return Result.ok();
        }
        NodeLayout l = new NodeLayout(host.installDir(), host.isWindows());
        SiloSettings silo = isCluster() ? SiloSettings.fromVars(this::getString, this::getNodeDirs) : null;
        boolean here = silo != null && silo.runsOn(host.name());
        boolean installed = host.exists(l.siloLayout());
        if (installed && (!here || !host.readText(l.siloLayout()).endsWith("\n" + silo.layout()))) {
            return Result.error(msg("check.silo.changed", host.readText(l.siloLayout()).lines()
                    .filter(x -> x.startsWith("volumes=")).findFirst().orElse("")));
        }
        if (!here) {
            return Result.ok();
        }
        if (!host.canElevate()) {
            return Result.error(msg("check.silo.privilege", host.user()));
        }
        if (!installed) {
            for (int p : new int[] {silo.port(), silo.consolePort()}) {
                if (host.isPortInUse(p)) {
                    return Result.error(msg("check.port.inUse", p));
                }
            }
        }
        for (String d : silo.dirsOf(host.name())) {
            String dir = l.nativePath(d);
            if (host.exists(dir) && !host.isDirectory(dir)) {
                return Result.error(msg("check.silo.notDirectory", dir));
            }
            if (!host.isWritable(dir)) {
                return Result.error(msg("check.silo.notWritable", dir, host.user()));
            }
            // 新格式化的磁盘根目录有 lost+found；.minio.sys 是以前的 silo 数据，沿用
            if (host.list(dir).stream().anyMatch(f -> !f.equals("lost+found")) && !host.list(dir).contains(".minio.sys")
                    && !host.isDirectory(dir + l.separator() + ".minio.sys")) {
                return Result.error(msg("check.silo.notEmpty", dir));
            }
        }
        return Result.ok();
    }
}
