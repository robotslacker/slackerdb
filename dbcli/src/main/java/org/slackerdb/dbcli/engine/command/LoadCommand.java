package org.slackerdb.dbcli.engine.command;

import org.slackerdb.dbcli.common.PathArguments;
import org.slackerdb.dbcli.engine.ScriptOutput;
import org.slackerdb.dbcli.sql.JdbcDriverLoader;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * {@code _LOAD}：把一个外部资源装进当前进程。
 *
 * <p>目前只有 {@code _LOAD JDBCDRIVER <jar>}：把 jar 里的 JDBC 驱动装进当前进程，之后
 * {@code _CONNECT} 就能用该驱动（见 {@link JdbcDriverLoader}）。相对路径按**脚本工作目录**解析。</p>
 *
 * <p>RDBMS 元数据由 {@code _USE} 自动读取；REST API 元数据由 {@code _API USING} 自动读取，
 * 两者都不再需要显式 {@code _LOAD}。</p>
 */
public final class LoadCommand implements ScriptCommand {

    /** JDBC 驱动目标。 */
    private static final String JDBC_DRIVER_TARGET = "JDBCDRIVER";

    @Override
    public Set<String> names() {
        return Set.of("LOAD");
    }

    @Override
    public void execute(CommandCall call, Map<String, Object> ir) {
        String target = text(ir.get("target"));
        if (target.isEmpty()) {
            call.reportError("Load needs a target: '_LOAD JDBCDRIVER <jar>'.");
            return;
        }
        if (target.equalsIgnoreCase("RDBMS")
                || target.regionMatches(true, 0, "RDBMS ", 0, "RDBMS ".length())) {
            call.reportError("_LOAD RDBMS was removed: _USE reads metadata/rdbms automatically.");
            return;
        }
        if (target.equalsIgnoreCase("API")
                || target.regionMatches(true, 0, "API ", 0, "API ".length())) {
            call.reportError("_LOAD API was removed: _API USING reads metadata/api automatically.");
            return;
        }
        if (!JDBC_DRIVER_TARGET.equalsIgnoreCase(target)) {
            call.reportError("Unsupported _LOAD target [" + target
                    + "]: use '_LOAD JDBCDRIVER <jar>'.");
            return;
        }
        String file = text(ir.get("file"));
        if (file.isEmpty()) {
            call.reportError("_LOAD JDBCDRIVER needs a jar file.");
            return;
        }
        Path jar;
        try {
            jar = call.resolvePath(file);
        } catch (PathArguments.InvalidPathException invalidPath) {
            call.reportError(invalidPath.getMessage());
            return;
        }
        if (!Files.isRegularFile(jar)) {
            call.reportError(Files.exists(jar)
                    ? "JDBC driver jar [" + jar + "] is not a file."
                    : "JDBC driver jar [" + jar + "] does not exist.");
            return;
        }
        ScriptOutput output = call.context().output();
        try {
            JdbcDriverLoader.Loaded loaded = JdbcDriverLoader.load(jar);
            if (loaded.alreadyLoaded()) {
                output.printStatus("JDBC driver [" + jar + "] is already loaded: "
                        + String.join(", ", loaded.drivers()) + ".");
                return;
            }
            output.printStatus("Loaded JDBC driver" + (loaded.drivers().size() > 1 ? "s" : "")
                    + " from [" + jar + "]: " + String.join(", ", loaded.drivers()) + ".");
        } catch (JdbcDriverLoader.LoadException loadFailed) {
            call.reportError(loadFailed.getMessage());
        }
    }

    /** IR 字段 → 去掉首尾空白的文本（null 按空串）。 */
    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
