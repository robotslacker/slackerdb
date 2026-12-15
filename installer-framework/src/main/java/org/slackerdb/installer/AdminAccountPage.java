package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
/**
 * 管理员账号页：用户名与密码（输入两次）。变量：{@code admin.user}、{@code admin.password}（敏感值）。
 *
 * <p>密码规则由 {@link #checkPassword(String)} 决定，默认至少 8 位；终端模式下不需要“确认密码”。</p>
 */
public class AdminAccountPage extends InstallerPage {

    public static final String USER = "admin.user";
    public static final String PASSWORD = "admin.password";
    static final String CONFIRM = "admin.passwordConfirm";

    private final Field user;
    private int minLength = 8;

    public AdminAccountPage() {
        setMessage(I18n.t("page.admin.message"));
        user = addTextField(USER, I18n.t("page.admin.user")).defaultValue("admin");
        addPasswordField(PASSWORD, I18n.t("page.admin.password"));
        addPasswordField(CONFIRM, I18n.t("page.admin.passwordConfirm")).optional().notSaved();
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.admin.title");
    }

    protected final void setDefaultUser(String name) {
        user.defaultValue(name);
    }

    /** 用户名固定，不允许修改。 */
    protected final void setUserEditable(boolean editable) {
        if (!editable) {
            user.readOnly();
        }
    }

    protected final void setMinPasswordLength(int n) {
        this.minLength = n;
    }

    /** 密码规则。默认：至少 {@code setMinPasswordLength} 位。 */
    public Result checkPassword(String password) {
        if (password.length() < minLength) {
            return Result.error(PASSWORD, I18n.t("page.admin.passwordTooShort", minLength));
        }
        return Result.ok();
    }

    @Override
    public Result validate() {
        String pw = getString(PASSWORD);
        if (pw == null) {
            return Result.error(PASSWORD, I18n.t("page.admin.passwordRequired"));
        }
        Result r = checkPassword(pw);
        if (r != null && !r.isOk()) {
            return r;
        }
        if (!isHeadless() && vars().isSet(PASSWORD) && !pw.equals(getString(CONFIRM))
                && !String.valueOf(flowRaw(PASSWORD)).startsWith("${env:")) {
            return Result.error(CONFIRM, I18n.t("page.admin.passwordMismatch"));
        }
        return Result.ok();
    }

    private Object flowRaw(String key) {
        return flow().vars().raw(key);
    }
}
