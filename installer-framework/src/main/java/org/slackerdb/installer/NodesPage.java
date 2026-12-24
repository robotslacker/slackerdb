package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.target.Platforms;
import org.slackerdb.installer.internal.target.TargetConnector;
import java.util.ArrayList;
import java.util.List;

/**
 * 节点页：逐个添加节点，每个节点有自己的操作系统、登录方式（用户、密码或密钥）和程序目录，见 {@link Node}。
 * 名为 {@code local} 的节点是运行安装程序的这台机器，直接操作，不走 SSH。
 * 单机部署缺省只有 {@code local}，可以加上其他节点，也可以去掉它；集群部署没有缺省值。
 * 有其他节点时，下一步前框架会连接并验证全部节点：
 * <ul>
 *   <li>能登录（凭据错误、连不上都会按节点报错），操作系统与节点上选择的一致；</li>
 *   <li>Windows 节点必须是 Windows 10 / Server 2016 或更高，并且带 {@code tar.exe}（Windows 10 1803 起自带）；</li>
 *   <li>缺省要求全部节点是同一平台（见 {@link #setRequireSamePlatform}）；</li>
 *   <li>不能提权（root / 免密 sudo / 管理员）的节点给出警告：需要特权的操作会写入脚本交给用户执行；</li>
 *   <li>最后对每个节点调用 {@link #checkNode(Host)}。</li>
 * </ul>
 *
 * <p>框架不限制节点的操作系统：Linux 和开启了 OpenSSH Server 的 Windows 10+ 都可以作为节点。
 * 产品只支持某些平台时，在 {@link #checkNode(Host)} 里拒绝其余平台。安装时每个节点使用安装包里自己平台的 payload
 * （打包时用 {@code pack.sh --targets} 把需要的平台都打进去）。</p>
 *
 * <p>认证方式：SSH 密钥（可带口令）或密码，两者都给时先试密钥。不校验主机指纹。变量：{@code install.nodes}。
 * 全部节点的登录相同时，响应文件可以简写：{@code install.nodes} 只列主机名，登录写在 {@code install.ssh.user}、
 * {@code port}、{@code keyFile}、{@code keyPassphrase}、{@code password}；节点自己写了的项优先。界面上只在响应文件用了
 * 这种写法时才显示它们。口令是敏感值：不写进响应文件，响应文件里可以写 {@code ${env:NAME}}。
 * 节点角色写在响应文件 {@code install.roles.<节点>: [角色]}。</p>
 */
public class NodesPage extends InstallerPage {

    public static final String NODES = "install.nodes";
    public static final String SSH_USER = "install.ssh.user";
    public static final String SSH_PORT = "install.ssh.port";
    public static final String SSH_KEY = "install.ssh.keyFile";
    public static final String SSH_PASSPHRASE = "install.ssh.keyPassphrase";
    public static final String SSH_PASSWORD = "install.ssh.password";

    /** 本机的节点名。 */
    public static final String LOCAL = TargetConnector.LOCAL;

    private boolean requireSamePlatform = true;

    public NodesPage() {
        setMessage(I18n.t("page.nodes.message"));
        addNodesField(NODES, I18n.t("page.nodes.nodes")).help(I18n.t("page.nodes.nodesHelp"))
                .defaultValueFrom(() -> isCluster() ? null : List.of(Node.of(LOCAL)));
        // 全部节点共用的登录：只在响应文件用了这种写法时显示
        addTextField(SSH_USER, I18n.t("page.nodes.sshUser")).optional()
                .help(I18n.t("page.nodes.sharedHelp")).visibleWhen(v -> v.isSet(SSH_USER));
        addPortField(SSH_PORT, I18n.t("page.nodes.sshPort")).optional()
                .help(I18n.t("page.nodes.sharedHelp")).visibleWhen(v -> v.isSet(SSH_PORT));
        addPasswordField(SSH_PASSWORD, I18n.t("page.nodes.password")).optional()
                .help(I18n.t("page.nodes.sharedHelp")).visibleWhen(v -> v.isSet(SSH_PASSWORD));
        addFileField(SSH_KEY, I18n.t("page.nodes.keyFile")).optional()
                .help(I18n.t("page.nodes.sharedHelp")).visibleWhen(v -> v.isSet(SSH_KEY));
        addPasswordField(SSH_PASSPHRASE, I18n.t("page.nodes.passphrase")).optional()
                .help(I18n.t("page.nodes.sharedHelp")).visibleWhen(v -> v.isSet(SSH_PASSPHRASE));
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.nodes.title");
    }

    /**
     * 是否要求全部节点是同一平台（如都是 {@code linux-x64}）。缺省 {@code true}；
     * 产品允许混合平台（包括 Linux 与 Windows 混合）时在 {@link #init()} 里调用 {@code setRequireSamePlatform(false)}。
     * 不论是否要求一致，安装包里都要有每个节点平台的 payload。
     */
    protected final void setRequireSamePlatform(boolean requireSamePlatform) {
        this.requireSamePlatform = requireSamePlatform;
    }

    /** 是否要求全部节点是同一平台。 */
    public final boolean isRequireSamePlatform() {
        return requireSamePlatform;
    }

    /** 对每个已连接节点的额外检查（如只允许某些平台、操作系统版本）。默认通过。 */
    public Result checkNode(Host host) {
        return Result.ok();
    }

    @Override
    public List<Result> frameworkChecks() {
        List<String> nodes = getNodes();
        if (nodes.equals(List.of(LOCAL))) {
            return List.of();
        }
        if (nodes.size() != nodes.stream().distinct().count()) {
            return List.of(Result.error(NODES, I18n.t("page.nodes.duplicate")));
        }
        List<Host> hosts;
        try {
            hosts = hosts();
        } catch (RuntimeException e) {
            return List.of(Result.error(NODES, e.getMessage()));
        }
        List<Result> out = new ArrayList<>();
        String first = hosts.getFirst().platform();
        for (Host h : hosts) {
            if (h.isWindows() && !Platforms.isSupportedWindows(h.osVersion())) {
                out.add(Result.error(I18n.t("page.nodes.oldWindows", h.name(), h.osVersion())));
            } else if (h.isWindows() && !h.commandExists("tar.exe")) {
                out.add(Result.error(I18n.t("page.nodes.noTar", h.name())));
            } else if (requireSamePlatform && !h.platform().equals(first)) {
                out.add(Result.error(I18n.t("page.nodes.mixedPlatform", h.name(), h.platform(), hosts.getFirst().name(), first)));
            }
        }
        if (!out.isEmpty()) {
            return out;
        }
        Result r = onEachHost(this::checkNode);
        if (!r.isOk()) {
            out.add(r);
        }
        for (Host h : hosts) {
            if (!h.canElevate()) {
                out.add(Result.warn(I18n.t(h.isWindows() ? "page.nodes.noAdmin" : "page.nodes.noSudo", h.name(), h.user())));
            }
        }
        return out;
    }
}
