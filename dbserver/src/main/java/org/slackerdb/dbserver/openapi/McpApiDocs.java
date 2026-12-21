package org.slackerdb.dbserver.openapi;

import org.slackerdb.common.openapi.ApiDoc;

/** MCP（/mcp、/jsonrpc、/mcp/*）的接口说明。 */
final class McpApiDocs {

    static final String TAG = "MCP";
    static final String ADMIN_TAG = "MCP admin";

    private McpApiDocs() {
    }

    private static final String RPC_DESCRIPTION = """
            Model Context Protocol over Streamable HTTP. One JSON-RPC 2.0 request per POST (no batches); the \
            answer is always a single JSON object (`application/json`, never `text/event-stream`). A \
            request without `id` is a notification and answers HTTP 202 with an empty body.

            The server implements MCP `2026-07-28` and also accepts `2025-11-25`, `2025-06-18`, `2025-03-26` \
            and `2024-11-05`. A modern client puts its version in \
            `params._meta["io.modelcontextprotocol/protocolVersion"]`; without it the request is handled as \
            the legacy protocol (`initialize` first). An unsupported version answers error `-32020`.

            Methods: `server/discover`, `initialize` (legacy), `notifications/initialized`, `ping` (legacy \
            only), `tools/list`, `tools/call`, `resources/list`, `resources/templates/list`, `resources/read`, \
            `prompts/list`, `prompts/get`.

            Built-in tools: `list_tables`, `describe_table`, `sample_rows`, `run_sql`, `open_session`, \
            `close_session`, `list_services`, `call_service`; each data service is also a tool \
            `svc_<name>_<version>` unless `mcp_service_tools=NONE`. There is no protocol session: state across \
            calls is an `open_session` handle passed to the tools.

            Protocol errors are JSON-RPC errors with HTTP 200: -32700 parse error, -32600 invalid request, \
            -32601 method not found, -32602 invalid params, -32603 internal error, -32020 unsupported \
            version. A tool that fails answers a normal result with `isError: true`.""";

    private static final String RPC_SCHEMA = """
            {"type":"object","required":["jsonrpc","method"],
             "properties":{
               "jsonrpc":{"type":"string","enum":["2.0"]},
               "id":{"description":"Request id (string or number); omit for a notification."},
               "method":{"type":"string"},
               "params":{"type":"object"}}}""";

    private static final String RPC_EXAMPLE = """
            {"jsonrpc":"2.0","id":1,"method":"tools/call",
             "params":{"name":"run_sql","arguments":{"sql":"SELECT 42 AS answer"},
                       "_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28"}}}""";

    private static final String RPC_RESULT = """
            {"jsonrpc":"2.0","id":1,
             "result":{"resultType":"complete",
                       "content":[{"type":"text","text":"{\\"columns\\":[\\"answer\\"],\\"rows\\":[[42]],\\"row_count\\":1}"}],
                       "structuredContent":{"columns":["answer"],"rows":[[42]],"row_count":1,"truncated":false},
                       "isError":false}}""";

    static void describe(ApiDoc doc) {
        doc.post("/mcp", TAG, "MCP endpoint (JSON-RPC 2.0)")
                .description(RPC_DESCRIPTION)
                .header("Mcp-Method", false, "Optional copy of the JSON-RPC method; only logged.")
                .jsonBody(RPC_SCHEMA, RPC_EXAMPLE)
                .json(200, "JSON-RPC response (`result` or `error`).", RPC_RESULT)
                .status(202, "Notification accepted (empty body).");
        doc.post("/jsonrpc", TAG, "MCP endpoint (alias of POST /mcp)")
                .description("Same handler as `POST /mcp`, kept for older clients.")
                .jsonBody(RPC_SCHEMA, RPC_EXAMPLE)
                .json(200, "JSON-RPC response (`result` or `error`).", RPC_RESULT)
                .status(202, "Notification accepted (empty body).");
        doc.get("/mcp", TAG, "No SSE stream (always 405)")
                .description("The GET/SSE endpoint was removed in MCP 2026-07-28. Answers 405 with `Allow: POST`; "
                        + "send `server/discover` with POST instead.")
                .text(405, "Method not allowed.");

        admin(doc);
    }

    private static void admin(ApiDoc doc) {
        String always200 = "Always HTTP 200; failures have retCode -1 (`Rejected. ...` or `Failed to ...`).";
        String tool = """
                {"type":"object","required":["name","description"],
                 "properties":{
                   "name":{"type":"string","description":"Tool name; must not clash with a built-in or registered tool."},
                   "description":{"type":"string"},
                   "handler":{"type":"string","description":"`builtin:<tool>` or `service:<name>[@<version>]`. Without a handler the tool only echoes its arguments."},
                   "inputSchema":{"type":"object","description":"JSON Schema of the arguments; required without a handler, ignored for `builtin:`."},
                   "category":{"type":"string","description":"Grouping, also the file name when saving to a directory."}}}""";
        String toolExample = """
                {"name":"top_customers","description":"Top customers by revenue","handler":"service:top_customers@v1","category":"sales"}""";
        String resource = """
                {"type":"object","required":["uri","name","description","mimeType","contents"],
                 "properties":{
                   "uri":{"type":"string","description":"Unique resource URI."},
                   "name":{"type":"string"},
                   "description":{"type":"string"},
                   "mimeType":{"type":"string","description":"For example `text/plain` or `application/json`."},
                   "contents":{"description":"Any JSON value; `resources/read` returns it as `{\\"value\\": contents}`."},
                   "category":{"type":"string"}}}""";
        String resourceExample = """
                {"uri":"docs://glossary","name":"glossary","description":"Business terms","mimeType":"text/plain",
                 "contents":"ARR: annual recurring revenue"}""";

        doc.post("/mcp/registerMCPTool", ADMIN_TAG, "Register a custom tool")
                .jsonBody(tool, toolExample)
                .jsonRef(200, always200, DbServerApiDocs.RESULT, null);
        doc.post("/mcp/unregisterMCPTool", ADMIN_TAG, "Unregister a custom tool")
                .description("Built-in and data service tools cannot be removed.")
                .jsonBody("{\"type\":\"object\",\"required\":[\"name\"],\"properties\":{\"name\":{\"type\":\"string\"}}}",
                        "{\"name\":\"top_customers\"}")
                .jsonRef(200, always200, DbServerApiDocs.RESULT, null);
        doc.post("/mcp/loadMCPTool", ADMIN_TAG, "Register custom tools in bulk")
                .description("One definition or an array. In the array form invalid entries are skipped (and "
                        + "logged) and the call still succeeds.")
                .jsonBody("{\"oneOf\":[" + tool + ",{\"type\":\"array\",\"items\":" + tool + "}]}", "[" + toolExample + "]")
                .jsonRef(200, always200, DbServerApiDocs.RESULT, null);
        doc.post("/mcp/saveMCPTool", ADMIN_TAG, "Save custom tools to mcp_config")
                .description("Writes the custom tools into the `tools` section of `mcp_config` (local path or S3). "
                        + "A directory gets one `<category>.service` file per category and the counts.")
                .json(200, always200, """
                        {"retCode":0,"retMsg":"Tools saved successfully","savedPath":"conf/mcp.mcp"}""");
        doc.post("/mcp/dumpMCPTool", ADMIN_TAG, "Download custom tools as mcp_tools.json")
                .json(200, "Attachment `mcp_tools.json`: array of tool definitions.", "[" + toolExample + "]");

        doc.post("/mcp/registerMCPResource", ADMIN_TAG, "Register a resource")
                .jsonBody(resource, resourceExample)
                .jsonRef(200, always200, DbServerApiDocs.RESULT, null);
        doc.post("/mcp/unregisterMCPResource", ADMIN_TAG, "Unregister a resource")
                .jsonBody("{\"type\":\"object\",\"required\":[\"uri\"],\"properties\":{\"uri\":{\"type\":\"string\"}}}",
                        "{\"uri\":\"docs://glossary\"}")
                .jsonRef(200, always200, DbServerApiDocs.RESULT, null);
        doc.post("/mcp/loadMCPResource", ADMIN_TAG, "Register resources in bulk")
                .description("One definition or an array. In the array form invalid or duplicate entries are "
                        + "skipped and the call still succeeds.")
                .jsonBody("{\"oneOf\":[" + resource + ",{\"type\":\"array\",\"items\":" + resource + "}]}",
                        "[" + resourceExample + "]")
                .jsonRef(200, always200, DbServerApiDocs.RESULT, null);
        doc.post("/mcp/saveMCPSource", ADMIN_TAG, "Save resources to mcp_config")
                .description("Writes the resources into the `resources` section of `mcp_config`; a directory gets "
                        + "one file per category.")
                .json(200, always200, """
                        {"retCode":0,"retMsg":"Resources saved successfully","savedPath":"conf/mcp.mcp"}""");
        doc.post("/mcp/dumpMCPSource", ADMIN_TAG, "Download resources as mcp_resources.json")
                .json(200, "Attachment `mcp_resources.json`: array of resource definitions.", "[" + resourceExample + "]");
    }
}
