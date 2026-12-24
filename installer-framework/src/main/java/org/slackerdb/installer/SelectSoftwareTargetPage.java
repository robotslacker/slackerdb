package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.check.CheckResult;
import org.slackerdb.installer.internal.check.Checks;
import org.slackerdb.installer.internal.flow.HostImpl;
import org.slackerdb.installer.internal.target.TargetPaths;

import java.util.List;

/**
 * 程序目录页：选择程序安装目录。变量：{@code install.dir}，用于没有自己程序目录的节点（{@link Node#dir()}）；
 * 每个节点都有自己的目录时不显示这个字段，只执行检查。
 *
 * <p>下一步前，在<b>每台</b>目标机上依次调用 {@link #checkUid(Host)} 与 {@link #checkAccess(Host, String)}。
 * 默认的 checkAccess 检查：</p>
 * <ul>
 *   <li>不是根目录；目录不存在时上级可写（会新建）；</li>
 *   <li>已存在时：必须是空目录，或是本产品以前的安装（会覆盖程序文件，保留数据）；</li>
 *   <li>不能放在数据目录里面。</li>
 * </ul>
 *
 * <pre>
 * public class MyTargetPage extends SelectSoftwareTargetPage {
 *     public void init() { setDefaultTargetDirectory("/opt/demo"); }
 *     public Result checkUid(Host host) {
 *         return host.isRoot() ? Result.warn("以 root 运行：服务将以 root 身份注册") : Result.ok();
 *     }
 *     public Result checkAccess(Host host, String dir) {
 *         Result r = super.checkAccess(host, dir);
 *         if (!r.isOk()) return r;
 *         return dir.contains(" ") ? Result.error("路径不能包含空格") : Result.ok();
 *     }
 * }
 * </pre>
 */
public class SelectSoftwareTargetPage extends InstallerPage {

    public static final String DIR = "install.dir";

    private final Field dir;

    public SelectSoftwareTargetPage() {
        setMessage(I18n.t("page.target.message"));
        dir = addDirectoryField(DIR, I18n.t("page.target.dir")).defaultValueFrom(() -> isWindows() ? "C:\\" + getProductId() : "/opt/" + getProductId())
                .visibleWhen(v -> flow().nodeList().isEmpty() || flow().nodeList().stream().anyMatch(n -> n.dir() == null));
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.target.title");
    }

    protected final void setDefaultTargetDirectory(String path) {
        dir.defaultValue(path);
    }

    public final String getTargetDirectory() {
        return getString(DIR);
    }

    /** 检查运行用户。默认通过（不是 root 也可以安装：需要 root 的操作会写入脚本）。 */
    public Result checkUid(Host host) {
        return Result.ok();
    }

    /** 检查目录能否安装。重载时建议先调用 {@code super.checkAccess(host, dir)}。 */
    public Result checkAccess(Host host, String dir) {
        if (!host.isWindows() && dir.matches("[A-Za-z]:.*")) {
            return Result.error(DIR, I18n.t("page.target.windowsPath", dir));
        }
        CheckResult r = Checks.checkInstallDir(((HostImpl) host).target(), TargetPaths.normalize(dir), host.platform(), getProductId());
        if (!r.passed()) {
            return Result.error(DIR, r.actual() + (r.hint() == null ? "" : I18n.t("common.hintSuffix", r.hint())));
        }
        for (String data : flow().dataDirectories(host.name())) {
            if (TargetPaths.isSameOrUnder(dir, data)) {
                return Result.error(DIR, I18n.t("page.target.insideData", data));
            }
        }
        return Result.ok();
    }

    @Override
    public List<Result> frameworkChecks() {
        Result r = onEachHost(h -> {
            Result uid = checkUid(h);
            if (uid != null && uid.isError()) {
                return uid;
            }
            Result access = checkAccess(h, h.installDir());
            if (access != null && !access.isOk()) {
                return access;
            }
            return uid == null ? Result.ok() : uid;
        });
        return r.isOk() ? List.of() : List.of(r);
    }
}
