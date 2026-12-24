package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
/**
 * 部署方式页：单机，或集群。变量：{@code install.mode}（standalone / cluster；旧写法 local 等同 standalone）。
 *
 * <ul>
 *   <li>单机：各节点相互独立，只是把软件部署过去。节点缺省只有本机（{@code local}），可以加上其他节点，也可以去掉本机；</li>
 *   <li>集群：各节点组成一个整体，由产品决定需要哪些共用的设置（{@link InstallerPage#isCluster()}）。</li>
 * </ul>
 *
 * <p>装到哪些节点由 {@link NodesPage} 决定，两种方式都一样；没有节点页时只安装本机。
 * 不加这一页、或 {@code setAllowCluster(false)} 时就是单机。</p>
 */
public class DeploymentModePage extends InstallerPage {

    public static final String MODE = "install.mode";
    public static final String STANDALONE = "standalone";
    public static final String CLUSTER = "cluster";

    private boolean allowCluster = true;
    private final Field mode;

    public DeploymentModePage() {
        setMessage(I18n.t("page.mode.message"));
        mode = addChoice(MODE, I18n.t("page.mode.field"))
                .choice(STANDALONE, I18n.t("page.mode.standalone"))
                .choice(CLUSTER, I18n.t("page.mode.cluster"))
                .alias("local", STANDALONE)
                .defaultValue(STANDALONE);
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.mode.title");
    }

    /** 默认选项：{@code standalone} 或 {@code cluster}。 */
    protected final void setDefaultMode(String value) {
        mode.defaultValue(value);
    }

    /** 不允许集群时本页不显示。 */
    protected final void setAllowCluster(boolean allow) {
        this.allowCluster = allow;
    }

    @Override
    public boolean isVisible() {
        return allowCluster;
    }
}
