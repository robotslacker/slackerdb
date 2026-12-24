package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.flow.PageFlow;

import java.util.List;

/**
 * 服务选项页：是否注册为系统服务（开机自启）、安装后是否立即启动、以哪个用户运行。
 * 变量：{@code service.register}、{@code service.start}、{@code service.user}。
 *
 * <p>流程中有这一页时，所有 {@link ServiceAction} 都遵从这里的选择。没有 root/管理员权限时提示：
 * 注册命令会写入 root 脚本，需要安装后手工执行。</p>
 */
public class ServiceOptionsPage extends InstallerPage {

    public static final String REGISTER = "service.register";
    public static final String START = "service.start";
    public static final String USER = "service.user";

    public ServiceOptionsPage() {
        setMessage(I18n.t("page.service.message"));
        addCheckbox(REGISTER, I18n.t("page.service.register")).defaultValue(true);
        addCheckbox(START, I18n.t("page.service.start")).defaultValue(true).visibleWhen(v -> v.getBool(REGISTER));
        Field user = addTextField(USER, I18n.t("page.service.user")).optional().visibleWhen(v -> v.getBool(REGISTER))
                .help(I18n.t("page.service.userHelp"));
        if (isWindows()) {
            user.readOnly().help(I18n.t("page.service.userHelpWindows"));
        }
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.service.title");
    }

    /** 用户是否选择安装后启动服务（本页或 {@link SummaryPage#addStartOption}）；没有显示这个选项时为 true。 */
    static boolean isStartChosen() {
        PageFlow f = PageFlow.current();
        Field start = f.vars().def(START);
        return start == null || !f.included(start) || f.vars().getBool(START);
    }

    /** 流程中有这一页且可见。 */
    static boolean isActive() {
        PageFlow f = PageFlow.current();
        ServiceOptionsPage p = f.page(ServiceOptionsPage.class);
        return p != null && f.isVisible(p);
    }

    @Override
    public List<Result> frameworkChecks() {
        if (!getBool(REGISTER)) {
            return List.of();
        }
        String user = getString(USER);
        Result r = onEachHost(h -> {
            if (user != null && !h.isWindows() && !h.exec("id", user).ok()) {
                return Result.error(USER, I18n.t("page.service.noSuchUser", user));
            }
            if (!h.canElevate()) {
                return Result.warn(I18n.t("page.service.noRoot"));
            }
            return Result.ok();
        });
        return r.isOk() ? List.of() : List.of(r);
    }
}
