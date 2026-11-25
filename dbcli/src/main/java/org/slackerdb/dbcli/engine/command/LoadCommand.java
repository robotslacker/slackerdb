package org.slackerdb.dbcli.engine.command;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.slackerdb.dbcli.common.PathArguments;
import org.slackerdb.dbcli.engine.ConnectionCatalog;
import org.slackerdb.dbcli.engine.ScriptOutput;
import org.slackerdb.dbcli.sql.JdbcDriverLoader;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * {@code _LOAD}：把一个外部资源装进当前进程。
 *
 * <p>目前两个目标：</p>
 * <ul>
 *   <li>{@code _LOAD JDBCDRIVER <jar>}：把 jar 里的 JDBC 驱动装进当前进程，之后 {@code _CONNECT}
 *       就能用该驱动（见 {@link JdbcDriverLoader}）。相对路径按**脚本工作目录**解析。</li>
 *   <li>{@code _LOAD RDBMS <dir|file>}：读取 Hop 的 {@code metadata/rdbms/*.json}，把其中的
 *       命名连接登记进 {@link ConnectionCatalog}，供 {@code _USE <name>} 使用。相对路径按
 *       WORK → 调用脚本目录 → HOME 查找（目录也算命中）。JSON 里的 {@code ${...}} 不在这里解析，
 *       留给 {@code _USE} 用当时的变量解析。</li>
 * </ul>
 *
 * <p>目标不认识（例如历史上的 {@code _LOAD MAP}）报"不支持的目标"——{@code _LOAD} 本身是认识的命令，
 * 不该说成"未知命令"。</p>
 */
public final class LoadCommand implements ScriptCommand {

    /** JDBC 驱动目标。 */
    private static final String JDBC_DRIVER_TARGET = "JDBCDRIVER";

    /** Hop 连接元数据目标。 */
    private static final String RDBMS_TARGET = "RDBMS";

    /** 从一个 rdbms JSON 里取出的字段（顺序固定，便于日志/测试）。 */
    private static final List<String> RDBMS_FIELDS = List.of(
            "manualUrl", "hostname", "port", "databaseName", "username", "password", "pluginId");

    @Override
    public Set<String> names() {
        return Set.of("LOAD");
    }

    @Override
    public void execute(CommandCall call, Map<String, Object> ir) {
        String target = text(ir.get("target"));
        if (target.isEmpty()) {
            call.reportError("Load needs a target: '_LOAD JDBCDRIVER <jar>' or "
                    + "'_LOAD RDBMS <dir|file>'.");
            return;
        }
        String file = text(ir.get("file"));
        if (RDBMS_TARGET.equalsIgnoreCase(target)) {
            loadRdbms(call, file);
            return;
        }
        if (!JDBC_DRIVER_TARGET.equalsIgnoreCase(target)) {
            call.reportError("Unsupported _LOAD target [" + target
                    + "]: use '_LOAD JDBCDRIVER <jar>' or '_LOAD RDBMS <dir|file>'.");
            return;
        }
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

    // ------------------------------------------------------------------ RDBMS

    /** 读取一个 metadata 目录（或单个 JSON），把命名连接登记进会话的连接目录。 */
    private static void loadRdbms(CommandCall call, String file) {
        if (file.isEmpty()) {
            call.reportError("_LOAD RDBMS needs a metadata file or directory.");
            return;
        }
        Path path;
        try {
            path = call.context().paths().findPath(file, call.context().currentScriptDirectory());
        } catch (IllegalArgumentException invalidPath) {
            call.reportError(invalidPath.getMessage());
            return;
        }
        if (path == null || !Files.exists(path)) {
            call.reportError("RDBMS metadata [" + file + "] does not exist.");
            return;
        }
        List<Path> files;
        try {
            files = rdbmsFiles(path);
        } catch (RuntimeException listFailed) {
            call.reportError(listFailed.getMessage() == null
                    ? "Cannot list RDBMS metadata [" + path + "]."
                    : listFailed.getMessage());
            return;
        }
        if (files.isEmpty()) {
            call.reportError("No RDBMS metadata (*.json) under [" + path + "].");
            return;
        }
        ScriptOutput output = call.context().output();
        ConnectionCatalog catalog = call.context().connections();
        Set<String> loaded = new LinkedHashSet<>();
        List<String> ignored = new ArrayList<>();
        for (Path metadata : files) {
            try {
                ConnectionCatalog.Definition definition = parseRdbms(metadata);
                catalog.add(definition);
                loaded.add(definition.name());
            } catch (RuntimeException invalid) {
                String message = invalid.getMessage();
                ignored.add(metadata.getFileName() + ": "
                        + (message == null || message.isBlank() ? invalid.getClass().getSimpleName() : message));
            }
        }
        if (loaded.isEmpty()) {
            call.reportError("No RDBMS connection loaded from [" + path + "]: "
                    + String.join("; ", ignored));
            return;
        }
        output.printStatus("Loaded " + loaded.size() + " RDBMS connection"
                + (loaded.size() > 1 ? "s" : "") + " from [" + path + "]: "
                + String.join(", ", loaded) + ".");
        for (String skipped : ignored) {
            output.printStatus("Ignored RDBMS metadata [" + skipped + "].");
        }
    }

    /** 目录 → 其中的 {@code *.json}（按文件名排序）；单个文件 → 它自己。 */
    private static List<Path> rdbmsFiles(Path path) {
        if (!Files.isDirectory(path)) {
            return List.of(path);
        }
        try (Stream<Path> stream = Files.list(path)) {
            return stream
                    .filter(candidate -> candidate.getFileName().toString()
                            .toLowerCase(Locale.ROOT).endsWith(".json"))
                    .sorted()
                    .toList();
        } catch (java.io.IOException listFailed) {
            throw new IllegalStateException("Cannot list RDBMS metadata [" + path + "]: "
                    + listFailed.getMessage(), listFailed);
        }
    }

    /** 解析一个 Hop rdbms JSON：{@code name} + {@code rdbms.<PLUGIN>.{...}}。 */
    private static ConnectionCatalog.Definition parseRdbms(Path metadata) {
        String text;
        try {
            text = Files.readString(metadata, StandardCharsets.UTF_8);
        } catch (java.io.IOException readFailed) {
            throw new IllegalArgumentException("Cannot read [" + metadata + "]: "
                    + readFailed.getMessage(), readFailed);
        }
        JSONObject root;
        try {
            root = JSON.parseObject(text);
        } catch (RuntimeException invalidJson) {
            throw new IllegalArgumentException("Invalid JSON: " + invalidJson.getMessage(), invalidJson);
        }
        if (root == null) {
            throw new IllegalArgumentException("empty JSON");
        }
        String name = root.getString("name");
        if (name == null || name.isBlank()) {
            name = stripExtension(metadata.getFileName().toString());
        }
        JSONObject rdbms = root.getJSONObject("rdbms");
        if (rdbms == null || rdbms.isEmpty()) {
            throw new IllegalArgumentException("no 'rdbms' block");
        }
        JSONObject entry = rdbms.getJSONObject("GENERIC");
        if (entry == null) {
            for (Object value : rdbms.values()) {
                if (value instanceof JSONObject candidate) {
                    entry = candidate;
                    break;
                }
            }
        }
        if (entry == null) {
            throw new IllegalArgumentException("no connection entry under 'rdbms'");
        }
        Map<String, String> fields = new LinkedHashMap<>();
        for (String key : RDBMS_FIELDS) {
            fields.put(key, entry.getString(key));
        }
        return new ConnectionCatalog.Definition(name.strip(), fields);
    }

    /** 去掉文件名最后一个扩展名。 */
    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    /** IR 字段 → 去掉首尾空白的文本（null 按空串）。 */
    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }
}
