package org.slackerdb.dbinstall.pages;

import org.slackerdb.installer.Host;
import org.slackerdb.installer.NodesPage;
import org.slackerdb.installer.Result;

/**
 * 节点页：SlackerDB 的集群只支持 Linux 节点。
 *
 * <p>installer-framework 本身不限制节点平台（Linux、Windows 10+ 都可以）；这个限制是产品自己的：
 * 集群依赖的共享存储探针、组播发现等只在 Linux 上验证过。Windows 仍可做本机单机安装。</p>
 */
public class DbNodesPage extends NodesPage {

    @Override
    public Result checkNode(Host host) {
        if (!host.isLinux()) {
            return Result.error(NODES, msg("page.nodes.linuxOnly", host.name(), host.platform()));
        }
        return Result.ok();
    }
}
