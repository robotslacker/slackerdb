package org.slackerdb.installer.internal.target;

import org.slackerdb.installer.internal.i18n.I18n;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** 特权执行的公共实现：按 {@link Privilege} 决定直接执行、加 sudo，还是拒绝。 */
public abstract class AbstractTarget implements Target {

    @Override
    public ExecResult execPrivileged(List<String> command, Duration timeout) {
        return switch (privilege()) {
            case ROOT, WINDOWS_ADMIN -> exec(command, timeout);
            case SUDO_NOPASSWD -> {
                List<String> cmd = new ArrayList<>(command.size() + 2);
                cmd.add("sudo");
                cmd.add("-n");
                cmd.addAll(command);
                yield exec(cmd, timeout);
            }
            default -> throw new NoPrivilegeException(I18n.t("target.noPrivilege", name(), command));
        };
    }

    @Override
    public ExecResult execPrivilegedShell(String script, Duration timeout) {
        return switch (privilege()) {
            case ROOT, WINDOWS_ADMIN -> execShell(script, timeout);
            case SUDO_NOPASSWD -> exec(List.of("sudo", "-n", "sh", "-c", script), timeout);
            default -> throw new NoPrivilegeException(I18n.t("target.noPrivilege", name(), script));
        };
    }

    protected static void refuseRoot(String path) {
        if (path == null || path.isBlank() || TargetPaths.isRoot(path)) {
            throw new TargetException(I18n.t("target.refuseDeleteRoot", path));
        }
    }

    @Override
    public String toString() {
        return name();
    }
}
