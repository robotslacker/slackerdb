package org.slackerdb.dbcli.engine.command;

import org.slackerdb.dbcli.engine.ConnectionCatalog;
import org.slackerdb.dbcli.engine.ScriptContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * {@code _USE <name>}：把当前连接切换到一个**命名连接**。
 *
 * <p>两种来源，先到先得：</p>
 * <ol>
 *   <li>已经活着的命名会话（{@code _CONNECT ... AS <name>} 建的，或 {@code _SESSION SAVE} 引用的）：
 *       直接切换（{@code SAVEURL} 记录的会按 URL 重连，与 {@code _SESSION RESTORE} 同语义）；</li>
 *   <li>没有活会话，但当前脚本路径解析到的 {@code metadata/rdbms} 里有同名定义：按定义现连一条并登记。</li>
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
        String metadataError = autoLoadRdbms(context);
        if (metadataError != null) {
            call.reportError(metadataError);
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

    /**
     * 没有活会话时，自动读取当前脚本路径解析到的 {@code metadata/rdbms}（WORK → 脚本目录 → HOME）。
     * 目录不存在时静默跳过；解析失败返回一行可读错误。
     */
    private static String autoLoadRdbms(ScriptContext context) {
        Path metadata = context.paths().findPath("metadata/rdbms", context.currentScriptDirectory());
        if (metadata == null || !Files.isDirectory(metadata)) {
            return null;
        }
        Path key = metadata.toAbsolutePath().normalize();
        if (context.loadedRdbmsDirectories().contains(key)) {
            return null;
        }
        RdbmsMetadataLoader.Loaded loaded;
        try {
            loaded = RdbmsMetadataLoader.load(metadata, context.connections());
        } catch (RuntimeException failed) {
            String message = failed.getMessage();
            return message == null || message.isBlank()
                    ? "Cannot load RDBMS metadata [" + metadata + "]." : message;
        }
        context.loadedRdbmsDirectories().add(key);
        if (!loaded.names().isEmpty()) {
            context.output().printStatus("Loaded " + loaded.names().size() + " RDBMS connection"
                    + (loaded.names().size() > 1 ? "s" : "") + " from [" + metadata + "]: "
                    + String.join(", ", loaded.names()) + ".");
        }
        for (String ignored : loaded.ignored()) {
            context.output().printStatus("Ignored RDBMS metadata [" + ignored + "].");
        }
        return null;
    }

    /** IR 字段 → 去首尾空白的文本（null 按空串）。 */
    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
