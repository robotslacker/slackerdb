package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.Node;
import org.slackerdb.installer.NodesPage;
import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.engine.UninstallSpec;
import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.response.DeploymentSpec;
import org.slackerdb.installer.internal.response.EnvRefs;
import org.slackerdb.installer.internal.response.Mode;

import java.util.ArrayList;
import java.util.List;

/**
 * 卸载要填的内容：只卸载本机还是按节点列表、程序目录、节点与 SSH 登录、是否删除数据。
 *
 * <p>终端的 {@code --uninstall -f} 和 Web 向导的卸载页都用它：从安装变量（加载的响应文件或向导里填的值）
 * 取初值，再换算成 {@link UninstallSpec}。口令可以写成 {@code ${env:变量名}}，换算时才展开。</p>
 */
public final class UninstallForm {

    /** 按节点列表卸载（单机部署到多个节点，或集群）；否则只卸载本机。 */
    private boolean cluster;
    private boolean clusterAllowed;
    private String dir = "";
    /** 口令保留原样：{@code ${env:变量名}} 到换算时才展开，界面上也不显示展开后的值。 */
    private List<Node> nodes = new ArrayList<>();
    private boolean removeData;

    /** 由当前的安装变量得到初值。 */
    public static UninstallForm from(PageFlow flow) {
        VariableStore v = flow.vars();
        UninstallForm f = new UninstallForm();
        f.clusterAllowed = flow.page(NodesPage.class) != null;
        f.cluster = !flow.localOnly();
        f.dir = text(v.raw(PageFlow.DIR));
        f.nodes = new ArrayList<>(flow.nodeList());
        if (!f.cluster && !f.nodes.isEmpty() && f.nodes.getFirst().dir() != null) {
            f.dir = f.nodes.getFirst().dir();
        }
        return f;
    }

    /**
     * 由安装用的响应文件得到初值（只取部署模式、程序目录、节点和 SSH 登录，其他页面不检查）。
     * 响应文件有格式错误时把错误写进 {@code errors} 并返回 null。
     */
    public static UninstallForm load(org.slackerdb.installer.InstallerApp app, InstallerRuntime runtime, String text,
                                     List<String> errors) {
        PageFlow flow = new PageFlow(app, runtime, HeadlessRunner.interaction(true,
                new java.io.PrintStream(java.io.OutputStream.nullOutputStream())), true);
        try {
            flow.start();
            var e = ResponseFiles.load(text, flow.vars(), runtime.product());
            if (!e.isEmpty()) {
                errors.add(I18n.t("headless.invalidResponse"));
                errors.add(e.render("  "));
                return null;
            }
            return from(flow);
        } finally {
            flow.close();
        }
    }

    private static String text(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /** 还不能执行的原因；为空表示可以执行。 */
    public List<String> problems() {
        List<String> out = new ArrayList<>();
        if ((dir == null || dir.isBlank()) && (!cluster || nodes.stream().anyMatch(n -> n.dir() == null))) {
            out.add(I18n.t("uninstall.noDir"));
        }
        if (cluster) {
            if (nodes.isEmpty()) {
                out.add(I18n.t("uninstall.noNodes"));
            }
        }
        return out;
    }

    /** 换算成引擎的卸载参数；{@code ${env:变量名}} 在这里展开。 */
    public UninstallSpec toSpec(InstallerRuntime runtime) {
        UninstallSpec spec = new UninstallSpec();
        spec.setAction("uninstall");
        spec.setApiVersion(runtime.product().apiVersion());
        spec.setRemoveData(removeData);
        DeploymentSpec d = spec.getDeployment();
        d.setInstallDir(dir == null ? null : EnvRefs.resolve(dir.trim(), runtime.env()));
        d.getOptions().setParallelism(runtime.parallelism());
        if (cluster) {
            d.setMode(Mode.CLUSTER);
            PageFlow.applyNodes(d, nodes, s -> EnvRefs.resolve(s, runtime.env()));
            d.setNodes(new ArrayList<>(nodes.stream().map(Node::host).toList()));
            // 不设统一平台：每个节点按连接时识别的平台卸载
        } else {
            d.setMode(Mode.LOCAL);
            d.setPlatform(runtime.localPlatform().id());
        }
        return spec;
    }

    public boolean isCluster() {
        return cluster;
    }

    public UninstallForm cluster(boolean c) {
        this.cluster = c && clusterAllowed;
        return this;
    }

    /** 产品是否可以装到多个节点（有节点页）。 */
    public boolean isClusterAllowed() {
        return clusterAllowed;
    }

    public String dir() {
        return dir;
    }

    public UninstallForm dir(String d) {
        this.dir = d == null ? "" : d;
        return this;
    }

    /** 全部节点都用这个程序目录（{@code --install-dir}）。 */
    public UninstallForm overrideDir(String d) {
        nodes.replaceAll(n -> new Node(n.host(), n.os(), n.port(), n.user(), n.password(), n.keyFile(), n.keyPassphrase(), null));
        return dir(d);
    }

    public List<Node> nodes() {
        return List.copyOf(nodes);
    }

    public UninstallForm nodes(List<Node> n) {
        this.nodes = new ArrayList<>(n);
        return this;
    }

    public boolean removeData() {
        return removeData;
    }

    public UninstallForm removeData(boolean r) {
        this.removeData = r;
        return this;
    }
}
