package org.slackerdb.dbcli.engine.command;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.slackerdb.dbcli.engine.ConnectionCatalog;

import java.io.IOException;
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
 * 自动读取脚本旁边的 Hop {@code metadata/rdbms/*.json}（不再需要 {@code _LOAD RDBMS}）。
 *
 * <p>路径由调用方通过 {@code DbcliPaths.findPath} 解析（WORK → 当前脚本目录 → HOME）；
 * 目录不存在时调用方直接跳过，**不算错误**。JSON 里的 {@code ${...}} 仍然留到 {@code _USE}
 * 时再用当时的变量解析。</p>
 */
final class RdbmsMetadataLoader {

    /** 一次载入的结果：成功登记的名字 + 跳过（解析失败）的文件说明。 */
    record Loaded(Set<String> names, List<String> ignored) {
    }

    private static final List<String> FIELDS = List.of(
            "manualUrl", "hostname", "port", "databaseName", "username", "password", "pluginId");

    private RdbmsMetadataLoader() {
    }

    /**
     * 读取目录下全部 {@code *.json}。
     *
     * @throws IllegalArgumentException 目录里一个连接都没载入（全部文件都坏）
     */
    static Loaded load(Path directory, ConnectionCatalog catalog) {
        List<Path> files = files(directory);
        Set<String> loaded = new LinkedHashSet<>();
        List<String> ignored = new ArrayList<>();
        for (Path metadata : files) {
            try {
                ConnectionCatalog.Definition definition = parse(metadata);
                catalog.add(definition);
                loaded.add(definition.name());
            } catch (RuntimeException invalid) {
                String message = invalid.getMessage();
                ignored.add(metadata.getFileName() + ": "
                        + (message == null || message.isBlank()
                        ? invalid.getClass().getSimpleName() : message));
            }
        }
        if (loaded.isEmpty() && !files.isEmpty()) {
            throw new IllegalArgumentException("No RDBMS connection loaded from [" + directory + "]: "
                    + String.join("; ", ignored));
        }
        return new Loaded(loaded, ignored);
    }

    private static List<Path> files(Path path) {
        if (!Files.isDirectory(path)) {
            return Files.isRegularFile(path) ? List.of(path) : List.of();
        }
        try (Stream<Path> stream = Files.list(path)) {
            return stream
                    .filter(candidate -> candidate.getFileName().toString()
                            .toLowerCase(Locale.ROOT).endsWith(".json"))
                    .sorted()
                    .toList();
        } catch (IOException listFailed) {
            throw new IllegalStateException("Cannot list RDBMS metadata [" + path + "]: "
                    + listFailed.getMessage(), listFailed);
        }
    }

    private static ConnectionCatalog.Definition parse(Path metadata) {
        String text;
        try {
            text = Files.readString(metadata, StandardCharsets.UTF_8);
        } catch (IOException readFailed) {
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
        for (String key : FIELDS) {
            fields.put(key, entry.getString(key));
        }
        return new ConnectionCatalog.Definition(name.strip(), fields);
    }

    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }
}
