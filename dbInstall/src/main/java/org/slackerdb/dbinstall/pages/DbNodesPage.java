package org.slackerdb.dbinstall.pages;

import org.slackerdb.installer.NodesPage;

/** 节点页：每个节点单独选择操作系统，所以允许 Linux 与 Windows、x64 与 aarch64 混合（安装包里要有各自的程序）。 */
public class DbNodesPage extends NodesPage {

    @Override
    public void init() {
        setRequireSamePlatform(false);
    }
}
