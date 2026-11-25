package org.slackerdb.dbcli.engine.command;

import org.slackerdb.dbcli.engine.ConnectionCatalog;
import org.slackerdb.dbcli.engine.ScriptContext;

import java.util.Map;
import java.util.Set;

/**
 * {@code _USE <name>}：把当前连接切换到一个**命名连接**。
 *
 * <p>两种来源，先到先得：</p>
 * <ol>
 *   <li>已经活着的命名会话（{@code _CONNECT ... AS <name>} 建的，或 {@code _SESSION SAVE} 引用的）：
 *       直接切换（{@code SAVEURL} 记录的会按 URL 重连，与 {@code _SESSION RESTORE} 同语义）；</li>
 *   <li>没有活会话，但 {@code _LOAD RDBMS <metadata/rdbms>} 载入过同名定义：按定义现连一条并登记。</li>
 * </ol>
 *
 * <p>都没有时报可读错误；错误计数与 {@code _WHENEVER} 走统一通道。</p>
 */
public final class UseCommand implements ScriptCommand {

    @Override
    public Set<String> names() {
        return Set.of("USE");
    }

    @Override
    public void execute(CommandCall call, Map<String, Object> ir) {
        String name = text(ir.get("sessionName"));
        if (name.isEmpty()) {
            call.reportError("Connection name is missing for _USE.");
            return;
        }
        ScriptContext context = call.context();
        String error = context.sqlExecutor().useSession(name);
        if (error == null) {
            context.output().printStatus("Using connection [" + name + "].");
            return;
        }
        ConnectionCatalog.Definition definition = context.connections().get(name);
        if (definition == null) {
            call.reportError(error);
            return;
        }
        try {
            context.sqlExecutor().connectAs(
                    context.connections().connectIr(name, context.variables()), name);
            context.output().printStatus("Using connection [" + name + "].");
        } catch (RuntimeException failure) {
            String message = failure.getMessage();
            call.reportError(message == null || message.isBlank()
                    ? failure.getClass().getSimpleName() : message);
        }
    }

    /** IR 字段 → 去首尾空白的文本（null 按空串）。 */
    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
