package org.slackerdb.dbserver.openapi;

import org.slackerdb.common.openapi.ApiDoc;

/** 数据服务（/api）的接口说明。 */
final class DataServiceApiDocs {

    static final String TAG = "Data services";
    static final String ADMIN_TAG = "Data service admin";

    private DataServiceApiDocs() {
    }

    private static final String SERVICE_SCHEMA = """
            {"type":"object","required":["serviceName","serviceVersion","serviceType","sql"],
             "properties":{
               "serviceName":{"type":"string","description":"Name used in the URL; no `/ \\\\ ? #` or control characters."},
               "serviceVersion":{"type":"string","description":"Version used in the URL, for example `v1`."},
               "serviceType":{"type":"string","enum":["GET","POST"],"description":"HTTP method callers use (case-insensitive)."},
               "sql":{"type":"string","description":"SQL text; `${name}` placeholders are replaced with parameter values (text substitution, not bind variables)."},
               "description":{"type":"string","description":"Default `NO DESCRIPTION.`"},
               "category":{"type":"string","description":"Grouping, also the file name when saving to a directory."},
               "searchPath":{"type":"string","description":"Schema search path; defaults to the instance database."},
               "filter":{"type":"string","description":"Row filter expression applied to the result."},
               "snapshotLimit":{"type":"string","description":"Result cache lifetime such as `45 seconds`, `30 minutes`, `1 hour 30 minutes`; empty or `0` = no cache."},
               "maxExecutionTime":{"type":"integer","description":"Statement timeout in milliseconds; 0 = unlimited; absent = the server default."},
               "parameters":{"type":"array","items":{"type":"object","required":["name"],
                 "properties":{
                   "name":{"type":"string"},
                   "defaultValue":{"type":"string","description":"Used when the caller does not send the parameter; without it the parameter is required."},
                   "type":{"type":"string","enum":["string","integer","number","boolean","date"],"description":"Value check before substitution; `date` is `yyyy-MM-dd`."},
                   "description":{"type":"string"}}}}}}""";

    private static final String SERVICE_EXAMPLE = """
            {"serviceName":"orders_by_region","serviceVersion":"v1","serviceType":"GET",
             "sql":"SELECT * FROM orders WHERE region = '${region}'",
             "description":"Orders of one region","category":"sales","snapshotLimit":"30 seconds",
             "parameters":[{"name":"region","type":"string","description":"Region code"}]}""";

    static void describe(ApiDoc doc) {
        doc.schema("DataServiceDefinition", SERVICE_SCHEMA);
        call(doc);
        session(doc);
        admin(doc);
    }

    private static void call(ApiDoc doc) {
        String description = """
                Runs the registered data service `{apiName}` version `{apiVersion}` registered for this HTTP \
                method. Parameter values come from the query string (GET) or from the top-level fields of the \
                JSON body (POST); missing ones take the service defaults. When the `Authorization` header holds \
                a token from `POST /api/login`, the variables of that session override both.

                A query answers its result set in `data`; another statement answers `affectedRows`. Parameter \
                and SQL errors answer HTTP 200 with `retCode` -1; a busy server answers 503.""";
        String result = """
                {"retCode":0,"retMsg":"Successful","description":"Orders of one region",
                 "timestamp":"2026-12-21 09:00:00","cached":false,
                 "data":{"columnNames":["id","region","amount"],"columnTypes":["INTEGER","VARCHAR","DOUBLE"],
                         "dataset":[[1,"EU",12.5]],"affectedRows":0,"timestamp":1766300000000}}""";
        String error = """
                {"retCode":-1,"retMsg":"Missing required parameters: region","description":"Orders of one region","cached":false}""";

        doc.get("/api/{apiVersion}/{apiName}", TAG, "Call a GET data service")
                .description(description)
                .pathParam("apiVersion", "Service version, for example `v1`.")
                .pathParam("apiName", "Service name.")
                .header("Authorization", false, "Token from `POST /api/login` (sent as is, no `Bearer`).")
                .header("snapshotLimit", false, "Shorter cache lifetime for this call, for example `10 seconds`; "
                        + "it can only lower the service setting.")
                .header("maxExecutionTime", false, "Statement timeout in milliseconds for this call; 0 = unlimited.")
                .json(200, "Result, or a failure with retCode -1.", result)
                .json(404, "No such service for this method.", """
                        {"retCode":404,"retMsg":"GET /api/v1/orders_by_region is not registered."}""")
                .json(503, "Too many concurrent queries.", error);

        doc.post("/api/{apiVersion}/{apiName}", TAG, "Call a POST data service")
                .description(description)
                .pathParam("apiVersion", "Service version, for example `v1`.")
                .pathParam("apiName", "Service name.")
                .header("Authorization", false, "Token from `POST /api/login` (sent as is, no `Bearer`).")
                .header("snapshotLimit", false, "Shorter cache lifetime for this call; it can only lower the service setting.")
                .header("maxExecutionTime", false, "Statement timeout in milliseconds for this call; 0 = unlimited.")
                .optionalJsonBody("""
                        {"type":"object","additionalProperties":true,
                         "description":"Parameter values; each top-level field is one parameter."}""", """
                        {"region":"EU"}""")
                .json(200, "Result, or a failure with retCode -1.", result)
                .json(404, "No such service for this method.", null)
                .json(503, "Too many concurrent queries.", error);
    }

    private static void session(ApiDoc doc) {
        String auth = "Token from `POST /api/login`, sent as is (no `Bearer`).";
        String notLoggedIn = """
                {"retCode":-1,"retMsg":"User not login or expired."}""";
        doc.post("/api/login", TAG, "Create a session context")
                .description("Creates a token for a set of context variables. There are no credentials: the "
                        + "token only carries variables. It expires after 30 minutes without use.")
                .json(200, "The token.", """
                        {"retCode":0,"token":"b1c2d3e4f5a6b7c8d9e0f1a2b3c4d5e6","retMsg":"Login successful."}""");
        doc.post("/api/logout", TAG, "Drop a session context")
                .header("Authorization", true, auth)
                .json(200, "Always HTTP 200; retCode -1 when the token is unknown.", notLoggedIn);
        doc.post("/api/setContext", TAG, "Set context variables")
                .description("Stores the fields as variables of the session; values are kept as strings and "
                        + "override request parameters with the same name when services are called.")
                .header("Authorization", true, auth)
                .jsonBody("{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\"}}", """
                        {"userId":"42","region":"EU"}""")
                .jsonRef(200, "Always HTTP 200; retCode -1 when the token is unknown.", DbServerApiDocs.RESULT, null);
        doc.post("/api/removeContext", TAG, "Remove context variables")
                .header("Authorization", true, auth)
                .jsonBody("""
                        {"type":"object","properties":{"removedKeyList":{"type":"array","items":{"type":"string"}}}}""", """
                        {"removedKeyList":["region"]}""")
                .jsonRef(200, "Always HTTP 200; retCode -1 when the token is unknown.", DbServerApiDocs.RESULT, null);
    }

    private static void admin(ApiDoc doc) {
        String ref = "{\"$ref\":\"#/components/schemas/DataServiceDefinition\"}";
        String dumped = "[" + SERVICE_EXAMPLE + "]";

        doc.post("/api/registerService", ADMIN_TAG, "Register a data service")
                .description("The service becomes callable at `/api/{serviceVersion}/{serviceName}` with the "
                        + "method in `serviceType`. The same name and version can exist once for GET and once "
                        + "for POST. To change a service, unregister it first.")
                .jsonBody(ref, SERVICE_EXAMPLE)
                .json(200, "Always HTTP 200; failures have retCode -1 and start with `Rejected.`", """
                        {"retCode":0,"retMsg":"successful."}""");
        doc.post("/api/unRegisterService", ADMIN_TAG, "Unregister a data service")
                .description("Succeeds also when the service does not exist.")
                .jsonBody("""
                        {"type":"object","required":["serviceName","serviceVersion","serviceType"],
                         "properties":{"serviceName":{"type":"string"},"serviceVersion":{"type":"string"},
                                       "serviceType":{"type":"string","enum":["GET","POST"]}}}""", """
                        {"serviceName":"orders_by_region","serviceVersion":"v1","serviceType":"GET"}""")
                .jsonRef(200, "Result; a bad serviceType gives retCode -1.", DbServerApiDocs.RESULT, null)
                .text(502, "serviceName or serviceVersion missing, or the body is not JSON.");
        doc.get("/api/listRegisteredService", ADMIN_TAG, "List registered data services")
                .description("Each entry is a definition as registered (`snapshotLimit` in readable form). "
                        + "`parameter` is an older name-to-default map kept for compatibility.")
                .json(200, "Array of definitions (no envelope).", dumped);
        doc.post("/api/dumpRegisteredService", ADMIN_TAG, "Download all definitions as services.json")
                .json(200, "Attachment `services.json`: array of definitions.", dumped);
        doc.post("/api/downloadRegisteredService", ADMIN_TAG, "Download all definitions (same as dump)")
                .json(200, "Attachment `services.json`: array of definitions.", dumped);
        doc.post("/api/saveRegisterService", ADMIN_TAG, "Save definitions to data_service_schema")
                .description("Writes the registry to the location in `data_service_schema` (local path or S3). "
                        + "A directory gets one `<category>.service` file per category (`uncategorized` for "
                        + "services without one) and the counts in the response.")
                .json(200, "Always HTTP 200; failures have retCode -1.", """
                        {"retCode":0,"retMsg":"Successful","savedPath":"conf/services","categories":2,"services":5}""");
        doc.post("/api/loadRegisterService", ADMIN_TAG, "Register definitions in bulk")
                .description("Accepts one definition or an array (the format of `services.json`). Entries that "
                        + "cannot be registered are skipped and reported in `skipped`.")
                .jsonBody("{\"oneOf\":[" + ref + ",{\"type\":\"array\",\"items\":" + ref + "}]}", dumped)
                .json(200, "Always HTTP 200; failures have retCode -1.", """
                        {"retCode":0,"retMsg":"Successful","loaded":4,"skipped":["GET orders_by_region@v1: already registered"]}""");
    }
}
