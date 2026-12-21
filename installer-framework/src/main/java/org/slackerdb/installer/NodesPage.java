package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.target.Platforms;
import java.util.ArrayList;
import java.util.List;

/**
 * 节点页（仅集群模式显示）：节点列表与登录凭据。下一步前框架会连接并验证全部节点：
 * <ul>
 *   <li>能登录（凭据错误、连不上都会按节点报错）；</li>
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
 * <p>认证方式：SSH 密钥（可带口令）或密码，两者都给时先试密钥。不校验主机指纹。变量：{@code install.nodes}、
 * {@code install.ssh.user}、{@code install.ssh.port}、{@code install.ssh.keyFile}、{@code install.ssh.keyPassphrase}、
 * {@code install.ssh.password}（后两个是敏感值：不写进响应文件，响应文件里可以写 {@code ${env:NAME}}）；
 * 节点角色写在响应文件 {@code install.roles.<节点>: [角色]}。</p>
 */
public class NodesPage extends InstallerPage {

    public static final String NODES = "install.nodes";
    public static final String SSH_USER = "install.ssh.user";
    public static final String SSH_PORT = "install.ssh.port";
    public static final String SSH_KEY = "install.ssh.keyFile";
    public static final String SSH_PASSPHRASE = "install.ssh.keyPassphrase";
    public static final String SSH_PASSWORD = "install.ssh.password";

    private boolean requireSamePlatform = true;

    public NodesPage() {
        setMessage(I18n.t("page.nodes.message"));
        addListField(NODES, I18n.t("page.nodes.nodes"));
        addTextField(SSH_USER, I18n.t("page.nodes.sshUser")).defaultValue(System.getProperty("user.name"))
                .help(I18n.t("page.nodes.sshUserHelp"));
        addPortField(SSH_PORT, I18n.t("page.nodes.sshPort")).defaultValue(22);
        addPasswordField(SSH_PASSWORD, I18n.t("page.nodes.password")).optional()
                .help(I18n.t("page.nodes.passwordHelp"));
        addFileField(SSH_KEY, I18n.t("page.nodes.keyFile")).optional()
                .help(I18n.t("page.nodes.keyFileHelp"));
        addPasswordField(SSH_PASSPHRASE, I18n.t("page.nodes.passphrase")).optional()
                .help(I18n.t("page.nodes.passphraseHelp"));
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.nodes.title");
    }

    @Override
    public boolean isVisible() {
        return isCluster();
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
        List<String> nodes = getList(NODES);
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
