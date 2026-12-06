package org.slackerdb.installer.internal.target;

import org.slackerdb.installer.internal.i18n.I18n;

/** 目标机上的权限级别；连接后探测得到。 */
public enum Privilege {
    /** 以 root 登录。 */
    ROOT,
    /** 普通用户，但可以免密 sudo。 */
    SUDO_NOPASSWD,
    /** 普通用户，不能提权：需要特权的操作写入 root 脚本。 */
    USER,
    /** Windows 管理员。 */
    WINDOWS_ADMIN,
    /** Windows 非管理员：需要特权的操作写入 .bat 脚本。 */
    WINDOWS_USER;

    public String label() {
        return I18n.t("enum.privilege." + name());
    }

    /** 是否能直接执行特权命令；否则框架把它们写入脚本交给用户执行。 */
    public boolean canElevate() {
        return this == ROOT || this == SUDO_NOPASSWD || this == WINDOWS_ADMIN;
    }
}
