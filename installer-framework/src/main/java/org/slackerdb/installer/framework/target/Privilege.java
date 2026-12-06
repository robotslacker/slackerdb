package org.slackerdb.installer.framework.target;

/** 目标机上的权限级别；连接后探测得到。 */
public enum Privilege {
    /** 以 root 登录。 */
    ROOT("root"),
    /** 普通用户，但可以免密 sudo。 */
    SUDO_NOPASSWD("免密 sudo"),
    /** 普通用户，不能提权：需要特权的操作写入 root 脚本。 */
    USER("普通用户"),
    /** Windows 管理员。 */
    WINDOWS_ADMIN("管理员"),
    /** Windows 非管理员：需要特权的操作写入 .bat 脚本。 */
    WINDOWS_USER("普通用户");

    private final String label;

    Privilege(String label) {
        this.label = label;
    }

    public String label() {
        return label;
    }

    /** 是否能直接执行特权命令；否则框架把它们写入脚本交给用户执行。 */
    public boolean canElevate() {
        return this == ROOT || this == SUDO_NOPASSWD || this == WINDOWS_ADMIN;
    }
}
