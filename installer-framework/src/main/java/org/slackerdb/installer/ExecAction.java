package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import java.util.List;

/**
 * 执行一条命令，失败即安装失败。参数中可以用 {@code ${变量}}。
 *
 * <pre>
 * public class InitSchemaAction extends ExecAction {
 *     public void init() {
 *         setDisplayName("初始化元数据");
 *         setCommand("${installDir}/bin/admin", "init", "--port", "${db.port}");
 *     }
 * }
 * </pre>
 *
 * <p>{@code setPrivileged(true)} 时以 root/管理员执行；没有权限时写入 root 脚本。
 * {@code setUndoCommand(...)} 给出失败回滚时执行的撤销命令。</p>
 */
public class ExecAction extends InstallAction {

    private List<String> command = List.of();
    private List<String> undo = List.of();
    private boolean privileged;

    protected final void setCommand(String... command) {
        this.command = List.of(command);
    }

    protected final void setUndoCommand(String... command) {
        this.undo = List.of(command);
    }

    protected final void setPrivileged(boolean privileged) {
        this.privileged = privileged;
    }

    @Override
    public String describe() {
        return super.describe().equals(getId()) && !command.isEmpty() ? I18n.t("action.exec.describe", String.join(" ", command)) : super.describe();
    }

    @Override
    public void execute(ActionContext ctx) {
        if (command.isEmpty()) {
            throw new IllegalStateException(I18n.t("action.exec.noCommand", getId()));
        }
        String[] cmd = command.toArray(String[]::new);
        if (!undo.isEmpty()) {
            String[] u = undo.toArray(String[]::new);
            ctx.onRollback(I18n.t("action.exec.undo", describe()), () -> ctx.tryExec(u));
        }
        if (privileged) {
            ctx.execPrivileged(describe(), cmd);
        } else {
            String out = ctx.exec(cmd);
            if (!out.isBlank()) {
                ctx.log(out.strip());
            }
        }
    }
}
