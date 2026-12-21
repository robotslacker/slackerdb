package org.slackerdb.common.openapi;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.javalin.Javalin;
import io.javalin.config.JavalinConfig;
import io.javalin.http.HandlerType;
import io.javalin.openapi.plugin.OpenApiPlugin;
import io.javalin.openapi.plugin.swagger.SwaggerPlugin;
import io.javalin.router.Endpoint;
import io.javalin.router.ParsedEndpoint;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 管理口的 OpenAPI 文档（配置 {@code openapi=ON} 时启用，默认关闭）。
 *
 * <p>用 Javalin 官方 OpenAPI 插件提供 {@value #SPEC_PATH}（OpenAPI 3 JSON），用 Swagger 插件提供
 * {@value #UI_PATH}（Swagger UI）。接口说明在运行时由 {@link ApiDoc} 收集，经插件的
 * definitionProcessor 合并进文档。不用注解处理器：要按运行时实际注册的路由取舍；而且 dbproxy 的测试
 * classpath 上同时有 dbserver，两份编译期生成的 openapi-plugin/.index 会互相覆盖。
 *
 * <p>只有实际注册了的路由才出现在文档里（调度、同步、/aichat 等是可选能力）；
 * 注册了却没有说明的路由（例如第三方插件加的）以 "Undocumented" 分组列出，不会漏掉。
 * 文档在第一次请求 {@value #SPEC_PATH} 时生成并缓存：之后才注册的路由不会出现。
 */
public final class ManagementOpenApi {

    public static final String SPEC_PATH = "/openapi";
    public static final String UI_PATH = "/swagger";
    static final String UNDOCUMENTED_TAG = "Undocumented";

    private ManagementOpenApi() {
    }

    /** 文档的标题、版本与说明。 */
    public record Info(String title, String version, String description) {
    }

    /**
     * 在 {@code Javalin.create(config -> ...)} 里调用。
     *
     * @param app      创建好的 Javalin 实例（生成文档时用来列出已注册的路由）
     * @param describe 登记接口说明
     */
    public static void register(JavalinConfig config, Info info, Supplier<Javalin> app, Consumer<ApiDoc> describe) {
        config.registerPlugin(new OpenApiPlugin(openapi -> openapi
                .withDocumentationPath(SPEC_PATH)
                .withPrettyOutput(true)
                .withDefinitionConfiguration((version, definition) -> definition
                        .openApiVersion("3.0.3")
                        .info(i -> i.title(info.title()).version(info.version()).description(info.description())))
                .withDefinitionProcessor(root -> {
                    merge(root, app.get(), describe);
                    return root.toPrettyString();
                })));
        config.registerPlugin(new SwaggerPlugin(swagger -> swagger
                .withDocumentationPath(SPEC_PATH)
                .withUiPath(UI_PATH)
                .withTitle(info.title())
                // 按文档里的顺序显示（分组已经按重要程度排好），不按字母
                .withTagsSorter("undefined")
                .withOperationsSorter("undefined")
                // 不把文档发给 validator.swagger.io：内网/离线环境访问不到，也不该外泄接口说明
                .withValidatorUrl("none")));
    }

    /** 把接口说明合并进插件生成的文档；测试也直接用它。 */
    public static void merge(ObjectNode root, Javalin app, Consumer<ApiDoc> describe) {
        ApiDoc doc = new ApiDoc();
        describe.accept(doc);
        Set<String> registered = registeredRoutes(app);

        ObjectNode paths = root.has("paths") && root.get("paths").isObject()
                ? (ObjectNode) root.get("paths") : root.putObject("paths");
        Set<String> usedTags = new LinkedHashSet<>();
        Set<String> documented = new TreeSet<>();
        for (ApiDoc.Op op : doc.operations()) {
            String key = key(op.routeMethod, op.route);
            if (!registered.contains(key)) {
                continue;
            }
            documented.add(key);
            ObjectNode item = paths.has(op.path) ? (ObjectNode) paths.get(op.path) : paths.putObject(op.path);
            item.set(op.method, op.build());
            usedTags.add(op.node.get("tags").get(0).asText());
        }

        // 注册了但没有说明的路由：照样列出，免得调用方以为不存在
        Set<String> undocumented = new TreeSet<>(registered);
        undocumented.removeAll(documented);
        for (String key : undocumented) {
            int space = key.indexOf(' ');
            String method = key.substring(0, space);
            String path = key.substring(space + 1);
            ObjectNode item = paths.has(path) ? (ObjectNode) paths.get(path) : paths.putObject(path);
            ObjectNode op = item.putObject(method);
            op.putArray("tags").add(UNDOCUMENTED_TAG);
            op.put("summary", "Registered at runtime; no description available");
            op.put("description", "This route exists on the server (for example it was added by a plugin) "
                    + "but has no API description.");
            op.putObject("responses").putObject("200").put("description", "OK");
            usedTags.add(UNDOCUMENTED_TAG);
        }

        ArrayNode tags = root.putArray("tags");
        for (var tag : doc.tags().entrySet()) {
            if (usedTags.contains(tag.getKey())) {
                tags.addObject().put("name", tag.getKey()).put("description", tag.getValue());
            }
        }
        if (usedTags.contains(UNDOCUMENTED_TAG)) {
            tags.addObject().put("name", UNDOCUMENTED_TAG)
                    .put("description", "Routes registered at runtime without an API description.");
        }
        if (!doc.schemas().isEmpty()) {
            ObjectNode components = root.has("components") && root.get("components").isObject()
                    ? (ObjectNode) root.get("components") : root.putObject("components");
            components.set("schemas", doc.schemas());
        }
    }

    /** 已注册的 HTTP 路由，形如 {@code "get /status"}；文档自己和 Swagger UI 的路由除外。 */
    public static Set<String> registeredRoutes(Javalin app) {
        Set<String> routes = new TreeSet<>();
        List<ParsedEndpoint> endpoints = app.unsafe.internalRouter.allHttpHandlers();
        for (ParsedEndpoint parsed : endpoints) {
            Endpoint endpoint = parsed.endpoint;
            if (!HandlerType.commonHttp().contains(endpoint.method)
                    || endpoint.method == HandlerType.HEAD || endpoint.method == HandlerType.OPTIONS) {
                continue;
            }
            String path = endpoint.path;
            if (path.equals(SPEC_PATH) || path.equals(UI_PATH) || path.startsWith("/webjars")) {
                continue;
            }
            routes.add(key(endpoint.method.toString(), path));
        }
        return routes;
    }

    private static String key(String method, String path) {
        return method.toLowerCase(Locale.ROOT) + " " + path;
    }
}
