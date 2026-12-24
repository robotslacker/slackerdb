package org.slackerdb.dbproxy.server;

import org.slackerdb.common.openapi.ApiDoc;

/**
 * dbproxy 管理口的接口说明（英文）。新增或修改路由时同步改这里，
 * {@code ProxyOpenApiTest} 会检查有没有漏掉的路由。
 */
public final class ProxyApiDocs {

    static final String PROXY = "Proxy";
    static final String DATABASES = "Databases";
    static final String FORWARD = "Forwarding";

    private ProxyApiDocs() {
    }

    public static final String DESCRIPTION = """
            HTTP management API of a SlackerDB proxy (the `port_x` port).

            **Authentication.** The management port does not authenticate callers. Bind it to a trusted \
            network or put it behind a gateway.

            **Responses.** Successful calls return the object itself. Errors return \
            `{"retCode": <HTTP status>, "retMsg": "..."}`; an unexpected server error answers 500 with the \
            plain text `Internal Server Error`.

            **Forwarding.** Any other path `/{alias}/...` is passed to the management port of database \
            `{alias}`, so the API of each database (see the dbserver documentation) is reachable through \
            the proxy, for example `GET /sales/status`. The WebSockets `/{alias}/sql/ws` and \
            `/{alias}/aichat` are forwarded too; they are not described here. With `openapi=ON` a \
            database alias named `openapi`, `swagger` or `webjars` is shadowed by this documentation.""";

    private static final String BACKEND = """
            {"alias":"sales","source":"management","manageable":true,"name":"sales","state":"RUNNING",
             "pid":23456,"pgPort":15433,"mgmtPort":15434,"health":"UP","uptimeSeconds":3600,"error":null,
             "dir":"/data/instances/sales","target":"127.0.0.1:15433"}""";

    private static final String ERROR = """
            {"retCode":404,"retMsg":"Database [sales] does not exist."}""";

    /** 登记 dbproxy 管理口的全部接口说明。 */
    public static void describe(ApiDoc doc) {
        doc.tag(PROXY, "Proxy status and capabilities.");
        doc.tag(DATABASES, "Databases behind the proxy, and instance management (needs `data_dir`).");
        doc.tag(FORWARD, "Pass-through to the management port of one database.");
        proxy(doc);
        databases(doc);
        forwarding(doc);
    }

    private static void proxy(ApiDoc doc) {
        doc.get("/status", PROXY, "Proxy status and its databases")
                .json(200, "Status (no envelope).", """
                        {"role":"proxy","version":"0.2.4","pid":12345,"uptimeSeconds":7200,"managementPort":8080,
                         "pgPort":5432,"instanceManagementEnabled":true,
                         "backends":[{"alias":"reports","target":"http://10.0.0.2:8081","targets":["http://10.0.0.2:8081"],"state":"UNKNOWN"}],
                         "backendCount":1,"endpointCount":1,"databases":[%s]}""".formatted(BACKEND));
        doc.get("/capabilities", PROXY, "Proxy capabilities")
                .json(200, "Capabilities (no envelope).", """
                        {"apiVersion":1,"proxy":{"version":"0.2.4","pid":12345},
                         "ports":{"pg":5432,"management":8080,"managementEnabled":true},
                         "managementForwarding":{"enabled":true,"prefixMode":"alias"},
                         "provisioning":{"enabled":true,"mode":"process","adminBase":"/admin",
                           "features":["list","detail","create","start","shutdown","restart","destroy","logs"],
                           "backendSources":["management","external"]},
                         "contracts":{"managementApi":1}}""");
    }

    private static void databases(ApiDoc doc) {
        String alias = "Database alias.";
        String managedOnly = "Managed instances only: an external database answers 409, and without `data_dir` "
                + "the call answers 503.";
        doc.get("/admin/databases", DATABASES, "List databases")
                .description("Managed instances (sub-directories of `data_dir`) and external databases that "
                        + "announced themselves. `state`: RUNNING, DEGRADED, STOPPED, UNKNOWN, STARTING or "
                        + "STOPPING. External databases also carry `targets` and `endpointCount`.")
                .query("probe", "boolean", false, "Probe the databases again instead of using the last result "
                        + "(any value except `false`).")
                .json(200, "Databases.", """
                        {"instanceManagementEnabled":true,"storage":{"dataDir":"/data/instances"},"databases":[%s]}"""
                        .formatted(BACKEND));
        doc.get("/admin/databases/{alias}", DATABASES, "One database")
                .description("A managed instance also returns its `conf` and its JVM options (`jvmOptions`, "
                        + "`jvmSource`; `jvmError` when they cannot be resolved).")
                .pathParam("alias", alias)
                .json(200, "Database.", BACKEND)
                .json(404, "No such database.", ERROR);
        doc.get("/admin/databases/{alias}/logs", DATABASES, "Tail of an instance's log files")
                .description("Sections for the `log` files, `console.log` and `launch.log`. " + managedOnly)
                .pathParam("alias", alias)
                .query("lines", "integer", false, "Lines per log file (default 200, at most 5000).")
                .text(200, "Log text.")
                .json(400, "Bad alias or lines.", null)
                .json(404, "No such instance.", ERROR)
                .json(409, "External database.", null)
                .json(503, "Instance management is not enabled.", null);
        doc.post("/admin/databases", DATABASES, "Create an instance")
                .description("Creates `<data_dir>/<alias>` and, unless `start` is false, starts it. Needs "
                        + "`data_dir` and `dbserver_jar`. Ports that are not given (or 0) are allocated. If the "
                        + "start fails the directory is kept and the start error is returned.")
                .jsonBody("""
                        {"type":"object","required":["alias"],
                         "properties":{
                           "alias":{"type":"string","description":"Directory name, lower case: `[a-z][a-z0-9_-]{0,62}`; `admin`, `status`, `capabilities` and `health` are reserved."},
                           "name":{"type":"string","description":"Database name (default: the alias): `[A-Za-z][A-Za-z0-9_-]{0,62}`."},
                           "start":{"type":"boolean","default":true},
                           "javavm_options":{"type":"string","description":"JVM options on one line, separated by spaces or commas; empty = none. Default: `instance_jvm_options`."},
                           "conf":{"type":"object","additionalProperties":true,"description":"dbserver configuration written to `instance.conf`, for example `port`, `port_x`, `log`, `openapi`."}}}""", """
                        {"alias":"sales","start":true,"conf":{"port":15433,"port_x":15434,"memory_limit":"4GB"}}""")
                .json(201, "Created (and started).", BACKEND)
                .json(400, "Invalid alias, name, conf or JVM options.", """
                        {"retCode":400,"retMsg":"alias is required."}""")
                .json(409, "Reserved or existing alias, or the start failed.", null)
                .json(503, "Instance management or dbserver_jar is not configured.", null)
                .json(504, "Created, but not ready within 30 seconds.", null);
        doc.post("/admin/databases/{alias}/start", DATABASES, "Start an instance")
                .description(managedOnly)
                .pathParam("alias", alias)
                .json(200, "Started.", BACKEND)
                .json(404, "No such instance.", ERROR)
                .json(409, "Already running, or external.", null)
                .json(504, "Not ready within 30 seconds.", null);
        doc.post("/admin/databases/{alias}/shutdown", DATABASES, "Stop an instance")
                .description("Asks the server to stop, then terminates the process if it is still running. "
                        + managedOnly)
                .pathParam("alias", alias)
                .json(200, "Stopped (also when it was not running).", BACKEND)
                .json(404, "No such instance.", ERROR)
                .json(409, "External database, or no usable port.", null);
        doc.post("/admin/databases/{alias}/restart", DATABASES, "Restart an instance")
                .description("Shutdown, then start. " + managedOnly)
                .pathParam("alias", alias)
                .json(200, "Restarted.", BACKEND)
                .json(404, "No such instance.", ERROR)
                .json(504, "Not ready within 30 seconds.", null);
        doc.delete("/admin/databases/{alias}", DATABASES, "Destroy an instance")
                .description("Stops the instance and deletes its directory. A `data_dir` outside the instance "
                        + "directory is left in place. " + managedOnly)
                .pathParam("alias", alias)
                .json(200, "Destroyed.", "{\"alias\":\"sales\",\"destroyed\":true}")
                .json(404, "No such instance.", ERROR)
                .json(409, "External, still running, or the process cannot be verified.", null);
    }

    private static void forwarding(ApiDoc doc) {
        String description = """
                Forwards the request to `{path}` on the management port of database `{alias}`: method, \
                headers, query string and body are passed on, and the answer comes back unchanged. A managed \
                instance must be RUNNING or DEGRADED; an external database is tried endpoint by endpoint \
                (requests with a body are not retried).""";
        String[] methods = {"get", "post", "put", "patch", "delete"};
        for (String method : methods) {
            ApiDoc.Op op = switch (method) {
                case "get" -> doc.get("/{alias}/{path}", FORWARD, "Forward a GET to a database");
                case "post" -> doc.post("/{alias}/{path}", FORWARD, "Forward a POST to a database");
                case "put" -> doc.put("/{alias}/{path}", FORWARD, "Forward a PUT to a database");
                case "patch" -> doc.patch("/{alias}/{path}", FORWARD, "Forward a PATCH to a database");
                default -> doc.delete("/{alias}/{path}", FORWARD, "Forward a DELETE to a database");
            };
            op.route(method, "/*")
                    .description(description)
                    .pathParam("alias", "Database alias.")
                    .pathParam("path", "Path on the database's management port, for example `status` or "
                            + "`api/v1/orders`; may contain `/`.")
                    .status(200, "The database's answer (any status).")
                    .json(404, "Unknown database, or no alias in the path.", ERROR)
                    .json(502, "The database could not be reached.", null)
                    .json(503, "The database is not running.", """
                            {"retCode":503,"retMsg":"Database [sales] is not running (state=STOPPED).","alias":"sales","state":"STOPPED"}""");
        }
    }
}
