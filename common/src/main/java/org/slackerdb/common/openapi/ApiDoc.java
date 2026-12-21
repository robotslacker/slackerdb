package org.slackerdb.common.openapi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 管理口接口说明的收集器：每个接口一条 {@link Op}，最后由 {@link ManagementOpenApi} 合并进
 * Javalin OpenAPI 插件生成的文档（paths / tags / components）。
 *
 * <p>说明文字一律用英文。示例 JSON 在登记时就解析，写错会立即抛异常（测试里能发现）。
 */
public final class ApiDoc {

    static final ObjectMapper MAPPER = new ObjectMapper();

    private final Map<String, String> tags = new LinkedHashMap<>();
    private final List<Op> operations = new ArrayList<>();
    private final ObjectNode schemas = MAPPER.createObjectNode();

    /** 登记一个分组（Swagger UI 里的一节），按登记顺序显示。 */
    public ApiDoc tag(String name, String description) {
        tags.put(name, description);
        return this;
    }

    /** 登记一个可复用的 schema，用 {@code "#/components/schemas/<name>"} 引用。 */
    public ApiDoc schema(String name, String schemaJson) {
        schemas.set(name, parse(schemaJson));
        return this;
    }

    public Op get(String path, String tag, String summary) {
        return add("get", path, tag, summary);
    }

    public Op post(String path, String tag, String summary) {
        return add("post", path, tag, summary);
    }

    public Op put(String path, String tag, String summary) {
        return add("put", path, tag, summary);
    }

    public Op delete(String path, String tag, String summary) {
        return add("delete", path, tag, summary);
    }

    public Op patch(String path, String tag, String summary) {
        return add("patch", path, tag, summary);
    }

    private Op add(String method, String path, String tag, String summary) {
        Op op = new Op(method, path, tag, summary);
        operations.add(op);
        return op;
    }

    Map<String, String> tags() {
        return tags;
    }

    List<Op> operations() {
        return operations;
    }

    ObjectNode schemas() {
        return schemas;
    }

    /** 把文字写成 JSON 字符串字面量（带引号、已转义），用于拼进 schema 模板。 */
    public static String quote(String text) {
        try {
            return MAPPER.writeValueAsString(text);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    static JsonNode parse(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Invalid JSON in API documentation: " + json, e);
        }
    }

    /** 一个接口（方法 + 路径）。 */
    public static final class Op {
        final String method;
        final String path;
        /** 实际注册的路由；默认与 path 相同。只有它注册了，这个接口才出现在文档里。 */
        String route;
        /** 实际注册的方法；默认与 method 相同。 */
        String routeMethod;
        final ObjectNode node = MAPPER.createObjectNode();
        private final ArrayNode parameters = MAPPER.createArrayNode();
        private final ObjectNode responses = MAPPER.createObjectNode();

        Op(String method, String path, String tag, String summary) {
            this.method = method;
            this.path = path;
            this.route = path;
            this.routeMethod = method;
            node.putArray("tags").add(tag);
            node.put("summary", summary);
            node.put("operationId", operationId(method, path));
        }

        /** 详细说明（支持 CommonMark）。 */
        public Op description(String text) {
            node.put("description", text);
            return this;
        }

        /** 文档路径与注册的路由不同时（例如代理的通配转发），指明实际的路由。 */
        public Op route(String routeMethod, String routePath) {
            this.routeMethod = routeMethod.toLowerCase(Locale.ROOT);
            this.route = routePath;
            return this;
        }

        public Op pathParam(String name, String description) {
            return param(name, "path", true, "{\"type\":\"string\"}", description);
        }

        public Op query(String name, String type, boolean required, String description) {
            return param(name, "query", required, "{\"type\":\"" + type + "\"}", description);
        }

        /** 带取值范围的查询参数。 */
        public Op queryEnum(String name, boolean required, String description, String... values) {
            ObjectNode schema = MAPPER.createObjectNode().put("type", "string");
            ArrayNode e = schema.putArray("enum");
            for (String v : values) {
                e.add(v);
            }
            return param(name, "query", required, schema.toString(), description);
        }

        public Op header(String name, boolean required, String description) {
            return param(name, "header", required, "{\"type\":\"string\"}", description);
        }

        private Op param(String name, String in, boolean required, String schemaJson, String description) {
            ObjectNode p = parameters.addObject();
            p.put("name", name);
            p.put("in", in);
            p.put("required", required);
            p.put("description", description);
            p.set("schema", parse(schemaJson));
            return this;
        }

        /** JSON 请求体：schema 与示例。 */
        public Op jsonBody(String schemaJson, String exampleJson) {
            return body("application/json", schemaJson, exampleJson, true);
        }

        /** 可以不带的 JSON 请求体。 */
        public Op optionalJsonBody(String schemaJson, String exampleJson) {
            return body("application/json", schemaJson, exampleJson, false);
        }

        /** 任意内容类型的请求体（例如 multipart/form-data）。 */
        public Op body(String contentType, String schemaJson, String exampleJson, boolean required) {
            ObjectNode rb = node.putObject("requestBody");
            rb.put("required", required);
            ObjectNode media = rb.putObject("content").putObject(contentType);
            media.set("schema", parse(schemaJson));
            if (exampleJson != null) {
                media.set("example", parse(exampleJson));
            }
            return this;
        }

        /** JSON 响应：说明与示例（schema 由示例推断，不另写）。 */
        public Op json(int status, String description, String exampleJson) {
            ObjectNode media = response(status, description).putObject("content").putObject("application/json");
            media.set("schema", MAPPER.createObjectNode().put("type", "object"));
            if (exampleJson != null) {
                media.set("example", parse(exampleJson));
            }
            return this;
        }

        /** JSON 响应，schema 引用 components 里登记的 schema。 */
        public Op jsonRef(int status, String description, String schemaName, String exampleJson) {
            ObjectNode media = response(status, description).putObject("content").putObject("application/json");
            media.putObject("schema").put("$ref", "#/components/schemas/" + schemaName);
            if (exampleJson != null) {
                media.set("example", parse(exampleJson));
            }
            return this;
        }

        /** 纯文本响应。 */
        public Op text(int status, String description) {
            response(status, description).putObject("content").putObject("text/plain")
                    .putObject("schema").put("type", "string");
            return this;
        }

        /** 文件下载（二进制）响应。 */
        public Op file(int status, String description) {
            response(status, description).putObject("content").putObject("application/octet-stream")
                    .putObject("schema").put("type", "string").put("format", "binary");
            return this;
        }

        /** 无响应体。 */
        public Op status(int status, String description) {
            response(status, description);
            return this;
        }

        /** 需要的认证方式（components.securitySchemes 里的名字）。 */
        public Op security(String scheme) {
            node.putArray("security").addObject().putArray(scheme);
            return this;
        }

        private ObjectNode response(int status, String description) {
            ObjectNode r = responses.putObject(String.valueOf(status));
            r.put("description", description);
            return r;
        }

        ObjectNode build() {
            if (!parameters.isEmpty()) {
                node.set("parameters", parameters);
            }
            if (responses.isEmpty()) {
                responses.putObject("200").put("description", "OK");
            }
            node.set("responses", responses);
            return node;
        }

        private static String operationId(String method, String path) {
            StringBuilder sb = new StringBuilder(method);
            boolean upper = true;
            for (char c : path.toCharArray()) {
                if (Character.isLetterOrDigit(c)) {
                    sb.append(upper ? Character.toUpperCase(c) : c);
                    upper = false;
                } else {
                    upper = true;
                }
            }
            return sb.toString();
        }
    }
}
