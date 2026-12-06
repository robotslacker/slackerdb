package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.engine.RunReport;

import java.util.ArrayList;
import java.util.List;

/**
 * 系统检查页：连接全部目标机，执行安装前检查（不做任何改动），列出结果。ERROR 必须解决；WARN 可以继续，
 * 也可以在响应文件 {@code checks.override.<检查id>: ignore} 中豁免。
 *
 * <p>框架总会检查：目标平台在安装包中、权限（无 root 时提示会生成 root 脚本）、安装目录规则、数据目录可写。
 * 你在 {@link #init()} 中再加产品需要的检查：</p>
 * <pre>
 * public class MyCheckPage extends SystemCheckPage {
 *     public void init() {
 *         addCheck(Checks.diskSpace("install.dir", "2GB"));
 *         addCheck(Checks.portFree("db.port"));
 *         addCheck(Checks.memory("8GB"));
 *         addCheck(MyCustomCheck.class);
 *     }
 * }
 * </pre>
 *
 * <p>终端模式下检查由安装过程统一执行（结果打印在终端）。</p>
 */
public class SystemCheckPage extends InstallerPage {

    private final List<SystemCheck> checks = new ArrayList<>();

    public SystemCheckPage() {
        setMessage(I18n.t("page.checks.message"));
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.checks.title");
    }

    protected final void addCheck(SystemCheck check) {
        checks.add(check);
    }

    protected final void addCheck(Class<? extends SystemCheck> type) {
        SystemCheck c;
        try {
            c = type.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(I18n.t("app.cannotCreateCheck", type.getName(), e), e);
        }
        c.init();
        checks.add(c);
    }

    public final List<SystemCheck> getChecks() {
        return List.copyOf(checks);
    }

    /** 最近一次检查的结果（配置改变后为 null）。 */
    public final RunReport getReport() {
        return flow().checkReport();
    }

    @Override
    public void onEnter() {
        if (!isHeadless()) {
            flow().runChecks();
        }
    }

    @Override
    public List<Result> frameworkChecks() {
        if (isHeadless()) {
            return List.of();
        }
        RunReport r = flow().checkReport();
        if (r == null) {
            r = flow().runChecks();
        }
        if (r.exitCode() != RunReport.OK) {
            return List.of(Result.error(I18n.t("page.checks.failed")));
        }
        return List.of();
    }
}
