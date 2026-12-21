package org.slackerdb.dbproxy.server;

import org.slackerdb.common.exceptions.ServerException;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import org.slackerdb.dbproxy.BuildInfo;
import org.slackerdb.dbproxy.configuration.ServerConfiguration;
import org.slackerdb.dbproxy.instance.BackendView;
import org.slackerdb.dbproxy.instance.InstanceController;
import org.slackerdb.dbproxy.instance.InstanceException;
import org.slackerdb.dbproxy.instance.InstanceSpec;
import org.slackerdb.dbproxy.instance.JvmOptions;
import org.slackerdb.dbproxy.instance.ObservedInstance;
import org.slackerdb.common.openapi.ManagementOpenApi;
import org.slf4j.LoggerFactory;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 代理的管理口（{@code port_x}）。
 *
 * <p>路由分三层，注册顺序即优先级：</p>
 * <ol>
 *   <li>代理自身：{@code /status}、{@code /capabilities}；</li>
 *   <li>实例管理：{@code /admin/databases...}（list/create/start/shutdown/restart/destroy/logs）；</li>
 *   <li>透传：{@code /<alias>/**} → 该实例的管理口（{@link ManagementForwarder}）。</li>
 * </ol>
 */
public class ProxyInstanceX {
    private final Logger logger;
    private final ProxyInstance proxyInstance;
    private Javalin managementApp = null;

    /** 管理口的 Javalin 实例（未启动时为 null）。 */
    public Javalin getManagementApp() {
        return this.managementApp;
    }

    /** 进程启动时间，供 {@code /status} 计算运行时长。 */
    private final long startedAt = System.currentTimeMillis();
    /** 管理口 / pgwire 口（{@code start()} 时记录，供能力声明使用）。 */
    private int managementPort = -1;
    private int pgPort = -1;

    public ProxyInstanceX(Logger logger, ProxyInstance proxyInstance) {
        this.logger = logger;
        this.proxyInstance = proxyInstance;
    }

    private String getClientIp(Context ctx) {
        String xff = ctx.header("X-Forwarded-For");
        return (xff != null && !xff.isEmpty())
                ? xff.split(",")[0].trim()
                : ctx.ip();
    }

    // ------------------------------------------------------------------ 状态 / 能力

    private List<BackendView> safeBackends(boolean fresh) {
        try {
            return proxyInstance.listBackends(fresh);
        } catch (RuntimeException runtimeException) {
            logger.warn("[PROXY][INSTANCE   ] Failed to list backends: {}",
                    runtimeException.getMessage());
            return List.of();
        }
    }

    private JSONObject instanceJson(BackendView backend) {
        JSONObject json = new JSONObject();
        json.put("alias", backend.alias());
        json.put("source", backend.source().wireName());
        json.put("manageable", backend.manageable());
        json.put("name", backend.dataName());
        json.put("state", backend.state().name());
        json.put("pid", backend.pid());
        json.put("pgPort", backend.pgPort());
        json.put("mgmtPort", backend.mgmtPort());
        json.put("health", backend.healthText());
        json.put("uptimeSeconds", backend.uptimeSeconds());
        json.put("error", backend.error());
        json.put("dir", backend.dir());
        json.put("target", backend.target());
        // 外部后端可能有多台：target 是代表 endpoint（兼容展示），targets 是完整列表。
        if (!backend.endpoints().isEmpty()) {
            JSONArray targets = new JSONArray();
            for (BackendView.Endpoint endpoint : backend.endpoints()) {
                JSONObject item = new JSONObject();
                item.put("host", endpoint.host());
                item.put("port", endpoint.port());
                item.put("portX", endpoint.portX());
                item.put("database", endpoint.database());
                item.put("leaseRemainingMs", endpoint.leaseRemainingMs());
                targets.add(item);
            }
            json.put("targets", targets);
            json.put("endpointCount", backend.endpoints().size());
        }
        return json;
    }

    private JSONObject instanceJson(ObservedInstance instance) {
        return instanceJson(BackendView.management(instance));
    }

    /**
     * 把实例本次启动会使用的 JVM 参数附到 JSON 上（详情/创建响应）。
     *
     * <p>{@code jvm.options} 写坏时不让整个查询失败：附一条 {@code jvmError}，
     * 实例列表/详情本身仍然可用。</p>
     */
    private void appendJvmInfo(JSONObject json, ObservedInstance instance) {
        if (json == null || instance == null || instance.dir() == null) {
            return;
        }
        try {
            JvmOptions.Resolved resolved = controller().resolveJvmOptions(instance.alias());
            json.put("jvmOptions", resolved.options());
            json.put("jvmSource", resolved.source().wireName());
        } catch (RuntimeException runtimeException) {
            json.put("jvmError", runtimeException.getMessage());
        }
    }

    private JSONObject buildStatusJson() {
        JSONObject status = new JSONObject();
        status.put("role", "proxy");
        status.put("version", readVersion());
        status.put("pid", ProcessHandle.current().pid());
        status.put("uptimeSeconds", (System.currentTimeMillis() - startedAt) / 1000L);
        status.put("managementPort", managementPort);
        status.put("pgPort", pgPort);
        status.put("instanceManagementEnabled", proxyInstance.isInstanceManagementEnabled());

        JSONArray backends = new JSONArray();
        for (Map.Entry<String, ProxyTargetGroup> entry : proxyInstance.proxyTargets.entrySet()) {
            if (proxyInstance.isManagedAlias(entry.getKey())) {
                // 托管实例不在这张表里：它们的管理口由扫描结果推导，/admin/databases 会展示
                continue;
            }
            List<String> targets = new ArrayList<>();
            for (PostgresProxyTarget target : entry.getValue().targets()) {
                if (target.portX > 0) {
                    targets.add("http://" + target.host + ":" + target.portX);
                }
            }
            if (targets.isEmpty()) {
                // 外部别名存在但没有启用管理口：数据面可转发，管理面没有入口
                continue;
            }
            JSONObject backend = new JSONObject();
            backend.put("alias", entry.getKey());
            // target 保留为第一台，兼容旧消费者；targets 是管理面轮询的全部候选
            backend.put("target", targets.get(0));
            backend.put("targets", targets);
            backend.put("state", "UNKNOWN");
            backends.add(backend);
        }
        status.put("backends", backends);
        status.put("backendCount", backends.size());

        JSONArray databases = new JSONArray();
        int endpointCount = 0;
        for (BackendView backend : safeBackends(false)) {
            // safeBackends 已经摘掉被内部实例遮蔽的外部别名，这里只统计真正可用的 endpoint
            endpointCount += backend.endpoints().size();
            databases.add(instanceJson(backend));
        }
        status.put("endpointCount", endpointCount);
        status.put("databases", databases);
        return status;
    }

    private JSONObject buildCapabilitiesJson() {
        JSONObject capabilities = new JSONObject();
        capabilities.put("apiVersion", org.slackerdb.common.api.ApiVersion.MANAGEMENT);

        JSONObject proxy = new JSONObject();
        proxy.put("version", readVersion());
        proxy.put("pid", ProcessHandle.current().pid());
        capabilities.put("proxy", proxy);

        JSONObject ports = new JSONObject();
        ports.put("pg", pgPort);
        ports.put("management", managementPort);
        ports.put("managementEnabled", true);
        capabilities.put("ports", ports);

        JSONObject forwarding = new JSONObject();
        forwarding.put("enabled", true);
        forwarding.put("prefixMode", "alias");
        capabilities.put("managementForwarding", forwarding);

        JSONObject provisioning = new JSONObject();
        provisioning.put("enabled", proxyInstance.isInstanceManagementEnabled());
        provisioning.put("mode", "process");
        provisioning.put("adminBase", "/admin");
        provisioning.put("features", List.of("list", "detail", "create", "start", "shutdown",
                "restart", "destroy", "logs"));
        // 客户端据此知道状态里会出现哪些来源；external 不可治理
        provisioning.put("backendSources", List.of("management", "external"));
        capabilities.put("provisioning", provisioning);

        JSONObject contracts = new JSONObject();
        contracts.put("managementApi", org.slackerdb.common.api.ApiVersion.MANAGEMENT);
        capabilities.put("contracts", contracts);
        return capabilities;
    }

    private String readVersion() {
        return BuildInfo.version();
    }

    // ------------------------------------------------------------------ 管理 API

    private InstanceController controller() {
        InstanceController controller = proxyInstance.getInstanceController();
        if (controller == null) {
            throw new InstanceException(InstanceException.UNAVAILABLE,
                    "Instance management is not enabled. Set data_dir in the proxy configuration.");
        }
        return controller;
    }

    private void admin(Context ctx, Supplier<Object> action) {
        try {
            ctx.json(action.get());
        } catch (InstanceException instanceException) {
            JSONObject body = new JSONObject();
            body.put("retCode", instanceException.status());
            body.put("retMsg", instanceException.getMessage());
            ctx.status(instanceException.status()).json(body);
        } catch (RuntimeException runtimeException) {
            logger.error("[PROXY][INSTANCE   ] Admin request failed: {} {}",
                    ctx.method(), ctx.path(), runtimeException);
            JSONObject body = new JSONObject();
            body.put("retCode", 500);
            body.put("retMsg", "Internal error: " + runtimeException.getMessage());
            ctx.status(500).json(body);
        }
    }

    private void registerAdminRoutes() {
        var routes = this.managementApp.unsafe.routes;

        routes.get("/admin/databases", ctx -> {
            try {
                boolean probe = !"false".equalsIgnoreCase(ctx.queryParam("probe"));

                JSONObject body = new JSONObject();
                body.put("instanceManagementEnabled", proxyInstance.isInstanceManagementEnabled());
                JSONObject storage = new JSONObject();
                storage.put("dataDir", proxyInstance.getInstanceDataDir() == null
                        ? null : proxyInstance.getInstanceDataDir().toString());
                body.put("storage", storage);
                JSONArray databases = new JSONArray();
                for (BackendView backend : safeBackends(probe)) {
                    databases.add(instanceJson(backend));
                }
                body.put("databases", databases);
                ctx.json(body);
            } catch (RuntimeException runtimeException) {
                logger.error("[PROXY][INSTANCE   ] Failed to list instances.", runtimeException);
                JSONObject body = new JSONObject();
                body.put("retCode", 500);
                body.put("retMsg", "Failed to scan instances: " + runtimeException.getMessage());
                ctx.status(500).json(body);
            }
        });

        // 详情：内部实例（带解析后的 conf）与外部后端（只有地址）都能查到
        routes.get("/admin/databases/{alias}", ctx -> admin(ctx, () -> {
            String alias = ctx.pathParam("alias");
            ObservedInstance managed = proxyInstance.findManaged(alias);
            if (managed != null) {
                JSONObject json = instanceJson(managed);
                json.put("conf", managed.conf() == null ? null : managed.conf().asLowercaseMap());
                appendJvmInfo(json, managed);
                return json;
            }
            ProxyTargetGroup external = proxyInstance.findExternalGroup(alias);
            if (external != null) {
                List<BackendView.Endpoint> endpoints = new ArrayList<>();
                long now = System.currentTimeMillis();
                for (PostgresProxyTarget target : external.targets()) {
                    endpoints.add(new BackendView.Endpoint(target.host, target.port, target.portX,
                            target.database,
                            target.leaseExpireAtMs <= 0 ? -1
                                    : Math.max(0, target.leaseExpireAtMs - now)));
                }
                return instanceJson(BackendView.external(alias, endpoints));
            }
            throw new InstanceException(InstanceException.NOT_FOUND,
                    "Database [" + alias + "] does not exist.");
        }));

        routes.get("/admin/databases/{alias}/logs", ctx -> {
            try {
                String alias = ctx.pathParam("alias");
                if (proxyInstance.isExternal(alias)) {
                    throw new InstanceException(InstanceException.CONFLICT,
                            externalOnlyMessage(alias, "logs"));
                }
                int lines = 200;
                String rawLines = ctx.queryParam("lines");
                if (rawLines != null && !rawLines.isBlank()) {
                    try {
                        lines = Integer.parseInt(rawLines.trim());
                    } catch (NumberFormatException nfe) {
                        throw new InstanceException(InstanceException.BAD_REQUEST,
                                "lines must be an integer.");
                    }
                }
                String text = controller().logs(alias, lines);
                ctx.contentType("text/plain; charset=utf-8").result(text);
            } catch (InstanceException instanceException) {
                JSONObject body = new JSONObject();
                body.put("retCode", instanceException.status());
                body.put("retMsg", instanceException.getMessage());
                ctx.status(instanceException.status()).json(body);
            }
        });

        routes.post("/admin/databases", ctx -> admin(ctx, () -> {
            JSONObject request;
            try {
                request = JSONObject.parseObject(ctx.body());
            } catch (RuntimeException parseError) {
                throw new InstanceException(InstanceException.BAD_REQUEST,
                        "Invalid JSON body: " + parseError.getMessage());
            }
            if (request == null || request.getString("alias") == null) {
                throw new InstanceException(InstanceException.BAD_REQUEST, "alias is required.");
            }

            Map<String, String> overrides = new LinkedHashMap<>();
            Path confFile = null;
            Object rawConf = request.get("conf");
            if (rawConf instanceof String confText) {
                String value = confText.trim();
                if (!value.isEmpty()) {
                    if (value.startsWith("{")) {
                        // 兼容把 conf 作为 JSON 文本传入的旧调用方。
                        JSONObject conf;
                        try {
                            conf = JSONObject.parseObject(value);
                        } catch (RuntimeException parseError) {
                            throw new InstanceException(InstanceException.BAD_REQUEST,
                                    "Invalid conf JSON: " + parseError.getMessage());
                        }
                        if (conf != null) {
                            conf.forEach((key, item) ->
                                    overrides.put(key, item == null ? "" : String.valueOf(item)));
                        }
                    } else {
                        // 非 JSON 对象文本按“完整配置文件路径”解释；代理会直接使用该文件
                        // 作为实例配置（端口等最终取值写回该文件），不再另建 instance.conf。
                        try {
                            confFile = Path.of(value).toAbsolutePath().normalize();
                        } catch (InvalidPathException invalidPath) {
                            throw new InstanceException(InstanceException.BAD_REQUEST,
                                    "Invalid conf path [" + value + "]: " + invalidPath.getMessage());
                        }
                    }
                }
            } else if (rawConf instanceof Map<?, ?> conf) {
                conf.forEach((key, value) ->
                        overrides.put(String.valueOf(key), value == null ? "" : String.valueOf(value)));
            } else if (rawConf != null) {
                throw new InstanceException(InstanceException.BAD_REQUEST,
                        "conf must be a JSON object of dbserver settings or an absolute path "
                                + "to a configuration file.");
            }
            boolean start = !request.containsKey("start") || Boolean.TRUE.equals(request.getBoolean("start"));
            // JVM 参数是启动器配置，不属于 dbserver 的 instance.conf：
            // 顶层字段与 CLI 的 --javavm_options 是同一个概念（字符串，空格/逗号分隔）。
            String javavmOptions = request.getString(JvmOptions.OPTION_KEY);

            ObservedInstance created = controller().create(new InstanceSpec(
                    request.getString("alias"),
                    request.getString("name"),
                    start,
                    overrides,
                    javavmOptions,
                    confFile));

            // 内部实例优先：同名外部注册必须立刻让位
            proxyInstance.pruneShadowedExternal(created.alias());

            JSONObject json = instanceJson(created);
            json.put("conf", created.conf() == null ? null : created.conf().asLowercaseMap());
            appendJvmInfo(json, created);
            ctx.status(201);
            return json;
        }));

        routes.post("/admin/databases/{alias}/start",
                ctx -> handleLifecycle(ctx, "start"));
        routes.post("/admin/databases/{alias}/shutdown",
                ctx -> handleLifecycle(ctx, "shutdown"));
        routes.post("/admin/databases/{alias}/restart",
                ctx -> handleLifecycle(ctx, "restart"));

        routes.delete("/admin/databases/{alias}", ctx -> admin(ctx, () -> {
            String alias = ctx.pathParam("alias");
            if (proxyInstance.isExternal(alias)) {
                throw new InstanceException(InstanceException.CONFLICT,
                        externalOnlyMessage(alias, "destroy"));
            }
            controller().destroy(alias);
            JSONObject body = new JSONObject();
            body.put("alias", alias);
            body.put("destroyed", true);
            return body;
        }));
    }

    /** 外部后端只转发、不可治理；所有生命周期入口都用这句话拒绝。 */
    private static String externalOnlyMessage(String alias, String action) {
        return "Backend [" + alias + "] is external (registered via multicast) and has no local instance "
                + "directory. Only data forwarding is available; [" + action + "] is not supported.";
    }

    private void handleLifecycle(Context ctx, String action) {
        admin(ctx, () -> {
            String alias = ctx.pathParam("alias");
            if (proxyInstance.isExternal(alias)) {
                throw new InstanceException(InstanceException.CONFLICT,
                        externalOnlyMessage(alias, action));
            }
            InstanceController controller = controller();
            ObservedInstance observed = switch (action) {
                case "start" -> controller.start(alias);
                case "shutdown" -> controller.shutdown(alias);
                case "restart" -> controller.restart(alias);
                default -> throw new InstanceException(InstanceException.BAD_REQUEST,
                        "Unknown lifecycle action [" + action + "].");
            };
            JSONObject json = instanceJson(observed);
            json.put("conf", observed.conf() == null ? null : observed.conf().asLowercaseMap());
            return json;
        });
    }

    // ------------------------------------------------------------------ 启动

    public void start(ServerConfiguration serverConfiguration) {
        Logger javalinLogger = (Logger) LoggerFactory.getLogger("io.javalin.Javalin");
        Logger jettyLogger = (Logger) LoggerFactory.getLogger("org.eclipse.jetty");

        if (!this.logger.getLevel().equals(Level.TRACE)) {
            javalinLogger.setLevel(Level.OFF);
            jettyLogger.setLevel(Level.OFF);
        }
        java.util.concurrent.atomic.AtomicReference<Javalin> created = new java.util.concurrent.atomic.AtomicReference<>();
        Javalin app = Javalin.create(config -> {
            config.bundledPlugins.enableCors(cors -> cors.addRule(corsConfig -> corsConfig.anyHost()));
            // openapi=ON：/openapi（OpenAPI 文档）与 /swagger（Swagger UI）。插件的路由在下面的
            // 通配转发之前注册，不会被 /{alias}/** 吞掉。
            if (serverConfiguration.isOpenapiEnabled()) {
                ManagementOpenApi.register(config,
                        new ManagementOpenApi.Info("SlackerDB Proxy Management API",
                                BuildInfo.version(), ProxyApiDocs.DESCRIPTION),
                        created::get, ProxyApiDocs::describe);
            }
        });
        created.set(app);
        this.managementApp = app.start(serverConfiguration.getBindHost(), serverConfiguration.getPortX());

        // port_x 为 0 时回写实际端口
        try {
            serverConfiguration.setPortX(this.managementApp.port());
        } catch (ServerException e) {
            throw new IllegalStateException(e);
        }

        this.managementApp.unsafe.routes.before(ctx ->
                ctx.attribute("startTime", System.currentTimeMillis()));

        // 自身状态与能力：必须在通配转发之前注册，否则会被 /{alias}/** 吞掉
        this.managementPort = serverConfiguration.getPortX();
        this.pgPort = serverConfiguration.getPort();
        this.managementApp.unsafe.routes.get("/status", ctx -> ctx.json(buildStatusJson()));
        this.managementApp.unsafe.routes.get("/capabilities", ctx -> ctx.json(buildCapabilitiesJson()));

        registerAdminRoutes();

        // WebSocket 升级请求走不了 HTTP 通配路由，单独挂一条双向管道（当前只有 /aichat）
        WebSocketForwarder.register(proxyInstance, this.managementApp);

        // 透传：所有方法走同一个实现，避免 5 段复制粘贴带来的行为漂移
        for (HandlerType type : List.of(HandlerType.GET, HandlerType.POST, HandlerType.PUT,
                HandlerType.PATCH, HandlerType.DELETE, HandlerType.HEAD, HandlerType.OPTIONS)) {
            this.managementApp.unsafe.routes.addHttpHandler(type, "/*",
                    ctx -> ManagementForwarder.handle(proxyInstance, ctx));
        }

        this.managementApp.unsafe.routes.after(ctx -> {
            Long startTime = ctx.attribute("startTime");
            long duration = -1;
            if (startTime != null) {
                duration = System.currentTimeMillis() - startTime;
            }
            logger.trace("Response: {} {} from {} - Status: {} - Time: {}ms",
                    ctx.method(), ctx.path(), this.getClientIp(ctx), ctx.status(), duration);
        });

        // 404 兜底：管理口只提供 API，不再有任何 HTML 页面（Web UI 统一由 dbdesk 负责）。
        // 转发层会主动写 JSON 404，这里不能覆盖已有的响应体。
        this.managementApp.unsafe.routes.error(404, ctx -> {
            String existing = ctx.result();
            if (existing != null && !existing.isEmpty()) {
                return;
            }
            JSONObject body = new JSONObject();
            body.put("retCode", 404);
            body.put("retMsg", "Nothing is served at [" + ctx.path() + "].");
            ctx.status(404).json(body);
        });

        this.managementApp.unsafe.routes.exception(Exception.class, (e, ctx) -> {
            logger.error("Error occurred while processing request: {} {} - {}",
                    ctx.method(), ctx.path(), e.getMessage());
            ctx.status(500).result("Internal Server Error");
        });

        logger.info("[PROXY][STARTUP    ] Management server listening on {}:{}.",
                serverConfiguration.getBindHost(), serverConfiguration.getPortX());
        logger.info("[PROXY][STARTUP    ] Instance management is {}.",
                proxyInstance.isInstanceManagementEnabled() ? "enabled" : "disabled (data_dir is not set)");
    }

    public void stop() {
        if (this.managementApp != null) {
            this.managementApp.stop();
            this.managementApp = null;
        }
    }
}
