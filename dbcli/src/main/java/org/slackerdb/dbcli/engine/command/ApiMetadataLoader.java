package org.slackerdb.dbcli.engine.command;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.slackerdb.dbcli.api.ApiConnection;
import org.slackerdb.dbcli.engine.ApiCatalog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

/**
 * {@code _API USING} 的自动 JSON 读取器：支持 Hop 的 {@code metadata/api} 与
 * {@code metadata/restconnection} 两种目录，字段按常见的 `snake_case`/`camelCase` 兼容。
 *
 * <p>只登记定义；{@code base_url} 里的 {@code ${...}} 留到 {@code _API} 调用时解析。</p>
 */
final class ApiMetadataLoader {

    record Loaded(Set<String> names, List<String> ignored) {
    }

    private ApiMetadataLoader() {
    }

    static Loaded load(Path path, ApiCatalog catalog) {
        List<Path> files = files(path);
        Set<String> loaded = new LinkedHashSet<>();
        List<String> ignored = new ArrayList<>();
        for (Path metadata : files) {
            try {
                ApiConnection connection = parse(metadata);
                catalog.add(connection);
                loaded.add(connection.name());
            } catch (RuntimeException invalid) {
                String message = invalid.getMessage();
                ignored.add(metadata.getFileName() + ": "
                        + (message == null || message.isBlank()
                        ? invalid.getClass().getSimpleName() : message));
            }
        }
        if (loaded.isEmpty() && !files.isEmpty()) {
            throw new IllegalArgumentException("No API connection loaded from [" + path + "]: "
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
            throw new IllegalStateException("Cannot list API metadata [" + path + "]: "
                    + listFailed.getMessage(), listFailed);
        }
    }

    private static ApiConnection parse(Path metadata) {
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
        String name = first(root, "name", "alias");
        if (name == null || name.isBlank()) {
            name = stripExtension(metadata.getFileName().toString());
        }
        String baseUrl = first(root, "base_url", "baseUrl", "url", "manualUrl");
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("no base_url");
        }
        String authName = first(root, "auth_header_name", "authHeaderName", "authName");
        String authValue = first(root, "auth_header_value", "authHeaderValue", "authValue");
        String authPrefix = first(root, "auth_header_prefix", "authHeaderPrefix", "authPrefix");
        return new ApiConnection(name, baseUrl, authName, authValue, authPrefix);
    }

    private static String first(JSONObject object, String... keys) {
        for (String key : keys) {
            String value = object.getString(key);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }
}
