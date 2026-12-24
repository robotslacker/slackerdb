package org.slackerdb.dbserver.openapi;

import org.slackerdb.common.openapi.ApiDoc;

/**
 * dbserver 管理口的接口说明（英文）。各能力的说明分在同包的 *ApiDocs 类里；
 * 新增或修改路由时同步改这里，{@code OpenApiDocsTest} 会检查有没有漏掉的路由。
 */
public final class DbServerApiDocs {

    static final String SERVER = "Server";
    static final String FILES = "Files and logs";
    static final String BACKUP = "Backup";
    static final String DEFINITIONS = "Definitions";
    static final String PLUGINS = "Plugins";

    /** 旧接口的统一信封：HTTP 200，retCode 0 成功、-1 失败。 */
    static final String RESULT = "Result";
    /** 新接口的错误信封：HTTP 状态码与 retCode 一致，并带 errorClass。 */
    static final String ERROR = "Error";

    private DbServerApiDocs() {
    }

    public static final String DESCRIPTION = """
            HTTP management API of a SlackerDB database server (the `port_x` port).

            **Authentication.** The management port does not authenticate callers. Bind it to a trusted \
            network or put it behind a gateway. The `Authorization` header on `/api` only selects the \
            session context created by `POST /api/login`.

            **Responses.** Older routes always answer HTTP 200 and report failures in the body \
            (`retCode` -1 with a message in `retMsg`). Newer routes use real HTTP status codes; their \
            error body carries the same status in `retCode` plus an `errorClass`. Unknown paths answer \
            404 `{"retCode":404,"retMsg":"<path> is not found."}`; an unexpected server error answers \
            500 with the plain text `Internal Server Error`.

            **WebSockets.** `/sql/ws` (asynchronous SQL REPL) and `/aichat` (natural-language calls to \
            data services, only when `mcp_llm_server` is set) are WebSocket endpoints and are not \
            described here; see the SQL REPL and MCP chapters of the manual.

            Only the routes this server has registered are listed: the scheduler (ETL), dbsyncer and \
            plugin routes appear only when those capabilities are enabled.""";

    /** 登记 dbserver 管理口的全部接口说明。 */
    public static void describe(ApiDoc doc) {
        doc.schema(RESULT, """
                {"type":"object","required":["retCode","retMsg"],
                 "properties":{
                   "retCode":{"type":"integer","description":"0 on success, -1 on failure."},
                   "retMsg":{"type":"string","description":"Result message."}}}""");
        doc.schema(ERROR, """
                {"type":"object","required":["retCode","retMsg"],
                 "properties":{
                   "retCode":{"type":"integer","description":"Same as the HTTP status code."},
                   "retMsg":{"type":"string","description":"Error message."},
                   "errorClass":{"type":"string",
                     "enum":["VALIDATION","NOT_FOUND","CONFLICT","PAYLOAD_TOO_LARGE","INTERNAL"]}}}""");

        doc.tag(SERVER, "Server status, capabilities, health, cluster role and sessions.");
        doc.tag(DataServiceApiDocs.TAG, "Data services: SQL statements published as HTTP endpoints.");
        doc.tag(DataServiceApiDocs.ADMIN_TAG, "Register, list, save and load data service definitions.");
        doc.tag(McpApiDocs.TAG, "Model Context Protocol endpoint (Streamable HTTP, JSON-RPC 2.0).");
        doc.tag(McpApiDocs.ADMIN_TAG, "Register, save and load custom MCP tools and resources.");
        doc.tag(BACKUP, "Database backups.");
        doc.tag(FILES, "File transfer and log access.");
        doc.tag(DEFINITIONS, "Dashboard and portal definitions stored for dbDesk.");
        doc.tag(PLUGINS, "PF4J plugin management.");
        doc.tag(SchedulerApiDocs.TAG, "Built-in scheduler (ETL): templates, runs and tasks.");
        doc.tag(SyncApiDocs.TAG, "dbsyncer: CDC replication jobs into this database.");

        server(doc);
        files(doc);
        backup(doc);
        definitions(doc);
        plugins(doc);
        DataServiceApiDocs.describe(doc);
        McpApiDocs.describe(doc);
        SchedulerApiDocs.describe(doc);
        SyncApiDocs.describe(doc);
    }

    private static void server(ApiDoc doc) {
        doc.get("/status", SERVER, "Full server status")
                .description("Server, database, configuration, resource usage, extensions, plugins, scheduler, "
                        + "dbsyncer and the open sessions. Heavier than `/health`: it queries the database "
                        + "and scans sessions. If the database query fails the object still comes back "
                        + "(possibly partial) with an `error` field.")
                .json(200, "Status object (no envelope).", """
                        {"server":{"status":"RUNNING","version":"0.2.4","build":"2026-12-20 10:00:00",
                                   "pid":12345,"now":"2026-12-21 09:00:00"},
                         "database":{"version":"v1.4.0","size":"12.5 MiB","memoryUsage":"64.0 MiB","walSize":"0 bytes"},
                         "parameters":{"port":5432,"portX":8080,"accessMode":"READ_WRITE"},
                         "usage":{"maxConnections":256,"currentConnections":2,"activeSessions":1},
                         "extensions":["json","parquet"],
                         "plugins":[],
                         "scheduler":{"active":false,"state":"DISABLED"},
                         "dbsyncer":{"active":false,"state":"DISABLED"},
                         "sessions":[{"id":439041101,"idHex":"1a2b3c4d","type":"pgwire","clientIp":"127.0.0.1",
                                      "database":"memory","status":"IDLE"}]}""");

        doc.get("/capabilities", SERVER, "Capabilities of this server")
                .description("Cheap feature discovery from the configuration only. Clients use it to decide "
                        + "which features to show instead of probing endpoints.")
                .json(200, "Capabilities (no envelope).", """
                        {"apiVersion":1,
                         "server":{"name":"memory","version":"0.2.4","pid":12345},
                         "ports":{"pg":5432,"management":8080,"managementEnabled":true},
                         "accessMode":"READ_WRITE",
                         "features":{"dataService":true,"mcp":true,"plugins":true,"sqlRepl":true,"etl":false,
                                     "dbsyncer":false,"copyOut":true,"definitions":true,"aiChat":false,
                                     "backupTasks":true,"logTail":true,"sqlHistory":false,"apiHistory":false},
                         "plugins":[],
                         "contracts":{"managementApi":1,"mcp":"2026-07-28"}}""");

        doc.get("/health", SERVER, "Liveness check")
                .description("Lightweight check for launchers and clients to poll. Always HTTP 200; "
                        + "`status` is `DEGRADED` when the database does not answer.")
                .json(200, "Health.", """
                        {"status":"UP","database":"UP","management":"UP","instanceState":"RUNNING","ts":1766300000}""");

        doc.get("/cluster", SERVER, "Cluster role of this node")
                .description("`mode` is `single` for a stand-alone server. In a moraine cluster it also gives "
                        + "this node's id, its role (`PRIMARY`, `MEMBER` or `UNKNOWN`) and the current primary "
                        + "(null while there is none). In-memory state only; safe to poll.")
                .json(200, "Cluster role.", """
                        {"mode":"moraine","node":"node-1","role":"PRIMARY",
                         "primary":{"node":"node-1","address":"10.0.0.1:5432","term":3}}""");

        doc.post("/sessions/{sessionId}/kill", SERVER, "Kill a client session")
                .pathParam("sessionId", "Session id as shown by `/status`: hex (for example `1a2b3c4d`, "
                        + "optionally with `0x`) or decimal.")
                .json(200, "Session killed.", """
                        {"killed":true,"sessionId":439041101,"sessionIdHex":"1a2b3c4d"}""")
                .jsonRef(400, "Invalid session id.", ERROR, null)
                .jsonRef(404, "No such session.", ERROR, null);

        doc.get("/", SERVER, "Root (nothing is served)")
                .description("The management port serves JSON only; the root always answers 404.")
                .jsonRef(404, "Not found.", ERROR, """
                        {"retCode":404,"retMsg":"/ is not found."}""");
    }

    private static void files(ApiDoc doc) {
        doc.get("/download", FILES, "Download a file from the downloads directory")
                .description("Serves a file under the server's `downloads` directory. Supports a single "
                        + "HTTP `Range` (`bytes=a-b`, `bytes=a-`, `bytes=-n`). Paths that leave the directory, "
                        + "contain `..`, NUL, alternate data streams or Windows device names are refused. "
                        + "Errors are plain text.")
                .query("filename", "string", true, "Path relative to the downloads directory.")
                .header("Range", false, "Optional single byte range.")
                .file(200, "The file.")
                .file(206, "Partial content.")
                .text(400, "Missing filename.")
                .text(403, "Path refused.")
                .text(404, "File does not exist.")
                .text(416, "Range not satisfiable.");

        doc.post("/upload", FILES, "Upload a file into the uploads directory")
                .description("Stores the uploaded part under the server's `uploads` directory, replacing a "
                        + "file of the same name. The name is reduced to its base name. Errors are plain text.")
                .query("filename", "string", true, "Target file name.")
                .body("multipart/form-data", """
                        {"type":"object","required":["file"],
                         "properties":{"file":{"type":"string","format":"binary"}}}""", null, true)
                .json(200, "A JSON string naming the stored file.", "\"uploaded: uploads/data.csv\"")
                .text(400, "Missing filename or file part.")
                .text(403, "Name refused.");

        doc.get("/viewLog", FILES, "Last lines of a file in the logs directory")
                .query("filename", "string", true, "Path relative to the logs directory.")
                .query("lines", "integer", false, "Number of lines (default 100, at most 10000).")
                .json(200, "Array of lines.", "[\"2026-12-21 09:00:00 INFO started\"]")
                .text(400, "Missing or invalid filename, or lines not positive.")
                .text(403, "Path refused.")
                .text(404, "File not found.");

        doc.get("/logfile", FILES, "The server's own log file")
                .description("Whole file, or its last `lines` lines. Answers `Logging to console, no log file.` "
                        + "when the server logs to the console only.")
                .query("lines", "integer", false, "Only the last N lines (positive, at most 10000).")
                .text(200, "Log text.")
                .text(400, "lines is not a positive number.")
                .text(500, "The file could not be read.");
    }

    private static void backup(ApiDoc doc) {
        String tagRule = "Backup name: not blank; no path symbols (`< > : \" | ? * \\ /`) and no dots. "
                + "The file is `backup/<backupTag>.db` under the server's working directory.";
        doc.post("/backups", BACKUP, "Start an asynchronous backup")
                .description("Copies the database into `backup/<backupTag>.db` in the background. Backups run "
                        + "one at a time; task state is kept in memory and lost on restart. Poll "
                        + "`GET /backups/{id}` and download with `GET /backups/{id}/download`.")
                .jsonBody("""
                        {"type":"object","required":["backupTag"],
                         "properties":{"backupTag":{"type":"string","description":%s}}}"""
                        .formatted(ApiDoc.quote(tagRule)), """
                        {"backupTag":"nightly_20261221"}""")
                .json(202, "Backup started.", """
                        {"retCode":0,"retMsg":"Backup started.","id":"6f1c2b0e-0d3a-4b8e-9a51-3c2f6d7e8a90","status":"RUNNING"}""")
                .json(400, "Invalid request or backup tag.", """
                        {"retCode":400,"retMsg":"Rejected. Backup tag is empty."}""");

        String task = """
                {"id":"6f1c2b0e-0d3a-4b8e-9a51-3c2f6d7e8a90","backupTag":"nightly_20261221","status":"COMPLETED",
                 "filename":"backup/nightly_20261221.db","sizeBytes":13107200,
                 "startedAt":"2026-12-21T09:00:00","finishedAt":"2026-12-21T09:00:04","error":null}""";
        doc.get("/backups", BACKUP, "List backup tasks")
                .description("Newest first. `status` is `RUNNING`, `COMPLETED` or `FAILED`.")
                .json(200, "Array of backup tasks (no envelope).", "[" + task + "]");
        doc.get("/backups/{id}", BACKUP, "One backup task")
                .pathParam("id", "Task id returned by `POST /backups`.")
                .json(200, "Backup task (no envelope).", task)
                .json(404, "Unknown task.", """
                        {"retCode":404,"retMsg":"Backup task [x] is not found."}""");
        doc.get("/backups/{id}/download", BACKUP, "Download a finished backup")
                .pathParam("id", "Task id returned by `POST /backups`.")
                .file(200, "The DuckDB database file (`<backupTag>.db`).")
                .json(404, "Unknown task.", null)
                .json(409, "The backup is not finished.", """
                        {"retCode":409,"retMsg":"Backup task [x] is not ready (status=RUNNING)."}""");

        doc.post("/backup", BACKUP, "Synchronous backup (legacy)")
                .description("Older form of `POST /backups` that waits until the copy is done. Always HTTP 200; "
                        + "check `success`. `.db` is appended to the name when missing.")
                .jsonBody("""
                        {"type":"object","required":["backupTag"],
                         "properties":{"backupTag":{"type":"string"}}}""", """
                        {"backupTag":"before_upgrade"}""")
                .json(200, "Result.", """
                        {"retCode":0,"retMsg":"Successful.","success":true,"error":null,"filename":"backup/before_upgrade.db"}""");
    }

    private static void definitions(ApiDoc doc) {
        String kind = "Definition kind: `dashboards` or `portals`.";
        String id = "Definition id: 1-64 characters from `A-Z a-z 0-9 _ -`.";
        String body = """
                {"type":"object","required":["name"],
                 "properties":{
                   "id":{"type":"string","description":"Optional on create; a UUID is generated when blank."},
                   "name":{"type":"string","description":"1-200 characters, unique per kind (case-insensitive)."}},
                 "additionalProperties":true,
                 "description":"Any other fields are stored unchanged. At most 1 MB."}""";
        String stored = """
                {"id":"sales","name":"Sales overview","updatedAt":"2026-12-21T09:00:00Z","widgets":[]}""";

        doc.get("/definitions/{kind}", DEFINITIONS, "List definitions of a kind")
                .description("Ordered by name.")
                .pathParam("kind", kind)
                .json(200, "Stored definitions.", "{\"items\":[" + stored + "]}")
                .jsonRef(400, "Unknown kind.", ERROR, null);
        doc.get("/definitions/{kind}/{id}", DEFINITIONS, "Read one definition")
                .pathParam("kind", kind)
                .pathParam("id", id)
                .json(200, "The stored definition.", stored)
                .jsonRef(400, "Unknown kind or bad id.", ERROR, null)
                .jsonRef(404, "No such definition.", ERROR, null);
        doc.post("/definitions/{kind}", DEFINITIONS, "Create a definition")
                .description("The server manages `id`, `name` and `updatedAt`; the rest of the object is opaque.")
                .pathParam("kind", kind)
                .jsonBody(body, """
                        {"name":"Sales overview","widgets":[]}""")
                .json(201, "Created; the stored definition with `id` and `updatedAt`.", stored)
                .jsonRef(400, "Invalid body, id or name.", ERROR, null)
                .jsonRef(409, "Id exists or name taken.", ERROR, null)
                .jsonRef(413, "Payload exceeds 1 MB.", ERROR, null);
        doc.put("/definitions/{kind}/{id}", DEFINITIONS, "Replace a definition")
                .description("The id in the path wins over an id in the body. Send the `updatedAt` you read in "
                        + "`If-Match` to detect concurrent changes; without it the last writer wins.")
                .pathParam("kind", kind)
                .pathParam("id", id)
                .header("If-Match", false, "Expected `updatedAt` of the stored definition.")
                .jsonBody(body, """
                        {"name":"Sales overview","widgets":[{"type":"chart"}]}""")
                .json(200, "The stored definition.", stored)
                .jsonRef(400, "Invalid body.", ERROR, null)
                .jsonRef(404, "No such definition.", ERROR, null)
                .jsonRef(409, "Name taken, or modified concurrently (If-Match mismatch).", ERROR, null)
                .jsonRef(413, "Payload exceeds 1 MB.", ERROR, null);
        doc.delete("/definitions/{kind}/{id}", DEFINITIONS, "Delete a definition")
                .pathParam("kind", kind)
                .pathParam("id", id)
                .status(204, "Deleted.")
                .jsonRef(404, "No such definition.", ERROR, null);
    }

    private static void plugins(ApiDoc doc) {
        String plugid = """
                {"type":"object","required":["plugid"],
                 "properties":{"plugid":{"type":"string","description":"Plugin id (note the spelling `plugid`)."}}}""";
        doc.get("/plugin/list", PLUGINS, "List loaded plugins")
                .json(200, "Always HTTP 200; failures have retCode -1.", """
                        {"retCode":0,"retMsg":"Success",
                         "plugins":[{"pluginId":"plugin-example","version":"1.0.0","state":"STARTED",
                                     "file":"plugins/plugin-example.jar","description":"Example",
                                     "mountTime":1766300000000,"mountTimeFormatted":"2026-12-21 09:00:00"}]}""");
        doc.post("/plugin/load", PLUGINS, "Load a plugin jar")
                .description("A bare file name is looked up in `plugins_dir`; a value with `/` or `\\` is used as a "
                        + "path. `..` is refused. The scheduler is built in and cannot be loaded as a plugin.")
                .jsonBody("""
                        {"type":"object","required":["filename"],
                         "properties":{"filename":{"type":"string"}}}""", """
                        {"filename":"plugin-example.jar"}""")
                .json(200, "Always HTTP 200; failures have retCode -1.", """
                        {"retCode":0,"retMsg":"Plugin loaded successfully","pluginId":"plugin-example"}""");
        doc.post("/plugin/unload", PLUGINS, "Unload a plugin (stops it first)")
                .jsonBody(plugid, "{\"plugid\":\"plugin-example\"}")
                .jsonRef(200, "Always HTTP 200; failures have retCode -1.", RESULT, null);
        doc.post("/plugin/start", PLUGINS, "Start a loaded plugin")
                .jsonBody(plugid, "{\"plugid\":\"plugin-example\"}")
                .jsonRef(200, "Always HTTP 200; failures have retCode -1.", RESULT, null);
        doc.post("/plugin/stop", PLUGINS, "Stop a running plugin")
                .jsonBody(plugid, "{\"plugid\":\"plugin-example\"}")
                .jsonRef(200, "Always HTTP 200; failures have retCode -1.", RESULT, null);
    }
}
