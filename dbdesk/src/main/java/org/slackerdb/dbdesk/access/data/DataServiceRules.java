package org.slackerdb.dbdesk.access.data;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 数据服务定义的客户端规则：与 dbserver 注册接口同一套校验（先在表单里拦下，不用等服务端拒绝），
 * 从 SQL 识别 {@code ${参数}}，以及拼出调用示例。不依赖 Vaadin，单测直接调用。
 *
 * <p>校验方法返回 {@code null} 表示合法，否则返回 i18n key（由界面层翻译）。</p>
 */
public final class DataServiceRules {

    /** 与服务端一致：名字和版本组成调用路径，这些字符会让路径访问不到。 */
    private static final Pattern ILLEGAL_PATH_CHARS = Pattern.compile("[/\\\\?#\\p{Cntrl}]");
    /** 与服务端一致：分类会作为文件名保存。 */
    private static final Pattern ILLEGAL_CATEGORY_CHARS = Pattern.compile("[\\\\/:*?\"<>|]");
    /** 与服务端一致：一个或多个"数字 + second(s)/minute(s)/hour(s)"。 */
    private static final Pattern SNAPSHOT_LIMIT = Pattern.compile(
            "(?i)\\s*(\\d+\\s*(seconds?|minutes?|hours?)\\s*)+");
    /** 与服务端一致：SQL 模板里的 {@code ${name}}。 */
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^}]+)}");

    private static final ObjectMapper JSON = new ObjectMapper();

    private DataServiceRules() {
    }

    public static String checkName(String value) {
        if (value == null || value.isBlank()) {
            return "dataService.validate.nameRequired";
        }
        return ILLEGAL_PATH_CHARS.matcher(value).find() ? "dataService.validate.nameChars" : null;
    }

    public static String checkVersion(String value) {
        if (value == null || value.isBlank()) {
            return "dataService.validate.versionRequired";
        }
        return ILLEGAL_PATH_CHARS.matcher(value).find() ? "dataService.validate.nameChars" : null;
    }

    public static String checkCategory(String value) {
        return value != null && ILLEGAL_CATEGORY_CHARS.matcher(value).find()
                ? "dataService.validate.categoryChars" : null;
    }

    public static String checkSql(String value) {
        return value == null || value.isBlank() ? "dataService.validate.sqlRequired" : null;
    }

    public static String checkSnapshotLimit(String value) {
        if (value == null || value.isBlank() || value.strip().equals("0")) {
            return null;
        }
        return SNAPSHOT_LIMIT.matcher(value).matches() ? null : "dataService.validate.snapshotLimit";
    }

    public static String checkMaxExecutionTime(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.strip()) >= 0 ? null : "dataService.validate.maxExecutionTime";
        } catch (NumberFormatException e) {
            return "dataService.validate.maxExecutionTime";
        }
    }

    /** SQL 里出现的 {@code ${参数}}，按出现顺序去重。 */
    public static List<String> placeholders(String sql) {
        Set<String> names = new LinkedHashSet<>();
        if (sql != null) {
            Matcher matcher = PLACEHOLDER.matcher(sql);
            while (matcher.find()) {
                names.add(matcher.group(1).strip());
            }
        }
        return List.copyOf(names);
    }

    /**
     * 把 SQL 里识别到的参数合并进参数 JSON：已有的保留（包括默认值），新出现的追加，默认值为空串。
     *
     * @param sql           SQL 模板
     * @param parametersJson 当前参数 JSON（可空）
     * @return 合并后的 JSON 数组文本（缩进格式）
     * @throws IllegalArgumentException 当前参数 JSON 不是数组
     */
    public static String mergeDetectedParameters(String sql, String parametersJson) {
        ArrayNode array;
        if (parametersJson == null || parametersJson.isBlank()) {
            array = JSON.createArrayNode();
        } else {
            JsonNode parsed = JSON.readTree(parametersJson);
            if (!parsed.isArray()) {
                throw new IllegalArgumentException("not an array");
            }
            array = (ArrayNode) parsed;
        }
        Set<String> declared = new LinkedHashSet<>();
        for (JsonNode item : array) {
            declared.add(item.path("name").asString(""));
        }
        for (String name : placeholders(sql)) {
            if (declared.add(name)) {
                ObjectNode item = JSON.createObjectNode();
                item.put("name", name);
                item.put("defaultValue", "");
                array.add(item);
            }
        }
        return array.isEmpty() ? "" : JSON.writerWithDefaultPrettyPrinter().writeValueAsString(array);
    }

    /** 调用时可填的参数：SQL 里的占位符在前，再加只在参数列表里声明的；值为默认值（可空）。 */
    public static Map<String, String> callParameters(DataServiceDefinition service) {
        Map<String, String> result = new LinkedHashMap<>();
        Map<String, String> defaults = new LinkedHashMap<>();
        for (DataServiceDefinition.Parameter parameter : service.parameters()) {
            if (parameter.name() != null) {
                defaults.put(parameter.name(), parameter.defaultValue());
            }
        }
        for (String name : placeholders(service.sql())) {
            result.put(name, defaults.get(name));
        }
        defaults.forEach(result::putIfAbsent);
        return result;
    }

    /**
     * 等价的 curl 命令：GET 把参数放在查询串里，POST 放在 JSON 请求体里；只带非空参数。
     */
    public static String curl(String baseUrl, DataServiceDefinition service, Map<String, String> values,
                              boolean bypassCache) {
        String base = baseUrl == null ? "" : baseUrl.replaceAll("/+$", "");
        boolean post = "POST".equalsIgnoreCase(service.serviceType());
        Map<String, String> nonBlank = new LinkedHashMap<>();
        values.forEach((k, v) -> {
            if (v != null && !v.isBlank()) {
                nonBlank.put(k, v);
            }
        });
        List<String> parts = new ArrayList<>();
        parts.add("curl -s");
        if (bypassCache) {
            parts.add("-H 'snapshotLimit: 0'");
        }
        String url = base + ApiForwarder.callPath(service.serviceVersion(), service.serviceName());
        if (post) {
            parts.add("-X POST -H 'Content-Type: application/json'");
            parts.add("-d " + shellQuote(JSON.writeValueAsString(nonBlank)));
        } else if (!nonBlank.isEmpty()) {
            url += "?" + nonBlank.entrySet().stream()
                    .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
                    .collect(Collectors.joining("&"));
        }
        parts.add(shellQuote(url));
        return String.join(" ", parts);
    }

    private static String encode(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }

    private static String shellQuote(String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }
}
