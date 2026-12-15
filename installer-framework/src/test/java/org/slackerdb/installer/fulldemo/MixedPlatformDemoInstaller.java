package org.slackerdb.installer.fulldemo;

import org.slackerdb.installer.NodesPage;

/** 与 {@link FullDemoInstaller} 相同，但节点页允许集群节点是不同平台。 */
public class MixedPlatformDemoInstaller extends FullDemoInstaller {

    @Override
    protected Class<? extends NodesPage> nodesPage() {
        return MixedNodesPage.class;
    }

    public static class MixedNodesPage extends NodesPage {
        @Override
        public void init() {
            setRequireSamePlatform(false);
        }
    }
}
