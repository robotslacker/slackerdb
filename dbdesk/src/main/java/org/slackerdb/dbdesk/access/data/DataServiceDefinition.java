package org.slackerdb.dbdesk.access.data;

import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

/**
 * 一条已注册的数据服务定义。
 *
 * <p>服务端列表接口历史上有两个键名：{@code parameter}（对象）和 {@code parameters}
 * （数组）。这里统一成 {@code parameters}，客户端两种都读，避免把服务端历史包袱带进 UI。</p>
 *
 * <p>{@code filter} 是服务级结果集过滤表达式（可选），注册时由服务端校验语法；
 * 它属于服务定义，不是调用参数。</p>
 */
public record DataServiceDefinition(
        String serviceName,
        String serviceVersion,
        String category,
        String serviceType,
        String sql,
        String description,
        String searchPath,
        String filter,
        String snapshotLimit,
        String maxExecutionTime,
        List<Parameter> parameters) {

    /**
     * 一个参数声明。{@code type}（string/integer/number/boolean/date）与 {@code description} 可选；
     * 为 {@code null} 时不写出，服务端按字符串、无说明处理。
     */
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    public record Parameter(String name, String defaultValue, String type, String description) {
        public Parameter(String name, String defaultValue) {
            this(name, defaultValue, null, null);
        }
    }

    public DataServiceDefinition {
        parameters = parameters == null ? List.of() : List.copyOf(parameters);
    }

    public String key() {
        return (serviceType == null ? "" : serviceType) + "#" + serviceName + "#" + serviceVersion;
    }

    public static DataServiceDefinition fromJson(JsonNode node) {
        List<Parameter> parameters = new ArrayList<>();
        JsonNode array = node.path("parameters");
        if (array.isArray()) {
            for (JsonNode item : array) {
                parameters.add(new Parameter(text(item, "name"), text(item, "defaultValue"),
                        text(item, "type"), text(item, "description")));
            }
        }
        // 新服务端两种都给：数组是完整声明，对象只有默认值，只在没有数组时用
        JsonNode object = node.path("parameter");
        if (!array.isArray() && object.isObject()) {
            object.properties().forEach(entry ->
                    parameters.add(new Parameter(entry.getKey(), entry.getValue().asString())));
        }
        return new DataServiceDefinition(
                text(node, "serviceName"),
                text(node, "serviceVersion"),
                text(node, "category"),
                text(node, "serviceType"),
                text(node, "sql"),
                text(node, "description"),
                text(node, "searchPath"),
                text(node, "filter"),
                text(node, "snapshotLimit"),
                text(node, "maxExecutionTime"),
                parameters);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value.asString();
    }
}
