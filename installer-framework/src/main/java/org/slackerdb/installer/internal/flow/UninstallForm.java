package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.DeploymentModePage;
import org.slackerdb.installer.internal.InstallerRuntime;
import org.slackerdb.installer.internal.engine.UninstallSpec;
import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.response.DeploymentSpec;
import org.slackerdb.installer.internal.response.EnvRefs;
import org.slackerdb.installer.internal.response.Mode;
import org.slackerdb.installer.internal.response.SshSpec;

import java.util.ArrayList;
import java.util.List;

/**
 * 卸载要填的内容：部署模式、程序目录、（集群时）节点与 SSH 登录、是否删除数据。
 *
 * <p>终端的 {@code --uninstall -f} 和 Web 向导的卸载页都用它：从安装变量（加载的响应文件或向导里填的值）
 * 取初值，再换算成 {@link UninstallSpec}。口令可以写成 {@code ${env:变量名}}，换算时才展开。</p>
 */
public final class UninstallForm {

    private boolean cluster;
    private boolean clusterAllowed;
    private String dir = "";
    private List<String> nodes = new ArrayList<>();
    private String user = "";
    private int port = 22;
    private String keyFile = "";
    private String password = "";
    private String passphrase = "";
    private boolean removeData;

    /** 由当前的安装变量得到初值。 */
    public static UninstallForm from(PageFlow flow) {
        VariableStore v = flow.vars();
        UninstallForm f = new UninstallForm();
        f.clusterAllowed = flow.page(DeploymentModePage.class) != null;
        f.cluster = flow.isCluster();
        f.dir = text(v.raw(PageFlow.DIR));
        f.nodes = new ArrayList<>(v.getList(PageFlow.NODES));
        f.user = text(v.raw(PageFlow.SSH_USER));
        Integer p = v.getInt(PageFlow.SSH_PORT);
        f.port = p == null ? 22 : p;
        f.keyFile = text(v.raw(PageFlow.SSH_KEY));
        // 口令保留原样：${env:变量名} 到换算时才展开，界面上也不显示展开后的值
        f.password = text(v.raw(PageFlow.SSH_PASSWORD));
        f.passphrase = text(v.raw(PageFlow.SSH_PASSPHRASE));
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
        if (dir == null || dir.isBlank()) {
            out.add(I18n.t("uninstall.noDir"));
        }
        if (cluster) {
            if (nodes.isEmpty()) {
                out.add(I18n.t("uninstall.noNodes"));
            }
            if (user == null || user.isBlank()) {
                out.add(I18n.t("uninstall.noUser"));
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
        d.setInstallDir(dir == null ? null : dir.trim());
        d.getOptions().setParallelism(runtime.parallelism());
        if (cluster) {
            d.setMode(Mode.CLUSTER);
            SshSpec ssh = new SshSpec();
            ssh.setUser(blankToNull(EnvRefs.resolve(user, runtime.env())));
            ssh.setPort(port);
            ssh.setPrivateKey(blankToNull(EnvRefs.resolve(keyFile, runtime.env())));
            ssh.setPassword(blankToNull(EnvRefs.resolve(password, runtime.env())));
            ssh.setPassphrase(blankToNull(EnvRefs.resolve(passphrase, runtime.env())));
            d.setSsh(ssh);
            d.setNodes(new ArrayList<>(nodes));
            // 不设统一平台：每个节点按连接时识别的平台卸载
        } else {
            d.setMode(Mode.LOCAL);
            d.setPlatform(runtime.localPlatform().id());
        }
        return spec;
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s;
    }

    /** 节点列表的文本写法（逗号、空白或换行分隔）。 */
    public static List<String> parseNodes(String text) {
        List<String> out = new ArrayList<>();
        if (text != null) {
            for (String s : text.split("[,\\s]+")) {
                if (!s.isBlank() && !out.contains(s.trim())) {
                    out.add(s.trim());
                }
            }
        }
        return out;
    }

    public boolean isCluster() {
        return cluster;
    }

    public UninstallForm cluster(boolean c) {
        this.cluster = c && clusterAllowed;
        return this;
    }

    /** 产品是否提供集群部署（有部署模式页）。 */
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

    public List<String> nodes() {
        return List.copyOf(nodes);
    }

    public UninstallForm nodes(List<String> n) {
        this.nodes = new ArrayList<>(n);
        return this;
    }

    public String user() {
        return user;
    }

    public UninstallForm user(String u) {
        this.user = u == null ? "" : u;
        return this;
    }

    public int port() {
        return port;
    }

    public UninstallForm port(int p) {
        this.port = p;
        return this;
    }

    public String keyFile() {
        return keyFile;
    }

    public UninstallForm keyFile(String k) {
        this.keyFile = k == null ? "" : k;
        return this;
    }

    public String password() {
        return password;
    }

    public UninstallForm password(String p) {
        this.password = p == null ? "" : p;
        return this;
    }

    public String passphrase() {
        return passphrase;
    }

    public UninstallForm passphrase(String p) {
        this.passphrase = p == null ? "" : p;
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
