package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import java.util.List;

/**
 * 数据目录页：选择数据存放位置。变量：{@code data.dir}（数据目录，红线保护：安装时创建，任何情况下都不会被删除）。
 *
 * <p>下一步前在每台目标机上调用 {@link #checkDataDirectory(Host, String)}：默认检查可写；目录里已有内容时
 * 提示“将保留并继续使用”。</p>
 */
public class DataDirectoryPage extends InstallerPage {

    public static final String DIR = "data.dir";

    private final Field dir;

    public DataDirectoryPage() {
        setMessage(I18n.t("page.dataDir.message"));
        dir = addDirectoryField(DIR, I18n.t("page.dataDir.field")).dataDirectory()
                .defaultValueFrom(() -> isWindows() ? "C:\\" + getProductId() + "-data" : "/var/lib/" + getProductId());
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.dataDir.title");
    }

    protected final void setDefaultDataDirectory(String path) {
        dir.defaultValue(path);
    }

    public final String getDataDirectory() {
        return getString(DIR);
    }

    /** 检查数据目录。重载时建议先调用 super。 */
    public Result checkDataDirectory(Host host, String dir) {
        if (host.exists(dir) && !host.isDirectory(dir)) {
            return Result.error(DIR, I18n.t("common.notDirectory", dir));
        }
        if (!host.isWritable(dir)) {
            return Result.error(DIR, I18n.t("page.dataDir.notWritable", dir, host.user()));
        }
        if (host.isDirectory(dir) && !host.list(dir).isEmpty()) {
            return Result.warn(I18n.t("page.dataDir.notEmpty", dir));
        }
        return Result.ok();
    }

    @Override
    public List<Result> frameworkChecks() {
        String d = getDataDirectory();
        Result r = onEachHost(h -> checkDataDirectory(h, d));
        return r.isOk() ? List.of() : List.of(r);
    }
}
