package org.slackerdb.dbserver.openapi;

import org.slackerdb.common.openapi.ApiDoc;

/** 内置调度（/scheduler）的接口说明。只有调度能力启用时这些路由才注册，文档里才出现。 */
final class SchedulerApiDocs {

    static final String TAG = "Scheduler";

    private SchedulerApiDocs() {
    }

    private static final String ERROR = """
            {"error":"Run not found: 20261221090000"}""";

    private static final String TASK_SCHEMA = """
            {"type":"object","required":["taskName","taskScript"],
             "properties":{
               "taskName":{"type":"string"},
               "taskScript":{"type":"string","description":"Workflow, script or SQL file the task runs."},
               "taskScriptType":{"type":"string","enum":["HOP","SHELL","DBCLI"],"default":"HOP"},
               "taskRunPolicy":{"type":"string","enum":["RUN_ONCE","CRONTAB","INTERVAL"],"default":"RUN_ONCE"},
               "taskCrontabExpr":{"type":"string","description":"Quartz cron expression; required for CRONTAB."},
               "taskInterval":{"type":"integer","description":"Seconds between runs; required (> 0) for INTERVAL."},
               "taskFailPolicy":{"type":"string","enum":["STOP","CONTINUE","RETRY"],"default":"CONTINUE"},
               "taskRetryTimes":{"type":"integer","minimum":0,"default":0,"description":"Must be > 0 for RETRY."},
               "taskRetryInterval":{"type":"integer","minimum":0,"default":60,"description":"Seconds."},
               "taskParallelPolicy":{"type":"string","enum":["PARALLEL","SERIAL_DISCARD","SERIAL_DELAY","SERIAL_CATCHUP"],"default":"PARALLEL"},
               "taskTimeout":{"type":"integer","default":0},
               "taskEnabled":{"type":"boolean","default":true},
               "taskMandatory":{"type":"boolean","default":false},
               "taskGroup":{"type":"string"},
               "taskStartupOrder":{"type":"integer","default":0},
               "taskDescription":{"type":"string"},
               "configJson":{"type":"string","description":"JSON object as a string."},
               "variables":{"type":"object","additionalProperties":{"type":"string"},"description":"Flat name/value map; no nested values."}}}""";

    private static final String TASK_EXAMPLE = """
            {"taskName":"load_orders","taskScript":"flow/load_orders.hwf","taskScriptType":"HOP",
             "taskRunPolicy":"CRONTAB","taskCrontabExpr":"0 0 2 * * ?"}""";

    private static final String RUN = """
            {"runId":"20261221090000","projectType":"sales","status":"STARTED","workDir":"runs/20261221090000",
             "configJson":"{}","createTime":"2026-12-21T09:00:00","updateTime":"2026-12-21T09:00:05"}""";

    private static final String HISTORY = """
            {"taskId":1,"runId":"20261221090000","taskName":"load_orders","runIdRef":"20261221090000",
             "retCode":0,"retMsg":"OK","startTime":"2026-12-21T02:00:00","endTime":"2026-12-21T02:00:30",
             "logFile":"runs/20261221090000/logs/load_orders.log"}""";

    static void describe(ApiDoc doc) {
        doc.schema("SchedulerTask", TASK_SCHEMA);
        global(doc);
        projects(doc);
        runs(doc);
        tasks(doc);
    }

    private static void global(ApiDoc doc) {
        doc.post("/scheduler/start", TAG, "Start the scheduler")
                .description("Starts Quartz; nothing happens when it is already running. A `threadCount` in the "
                        + "body is accepted but not applied.")
                .json(200, "Started.", "{\"message\":\"Scheduler started\",\"threadCount\":10}")
                .json(500, "Failed.", "{\"error\":\"Failed to start scheduler: ...\"}");
        doc.get("/scheduler/status", TAG, "Scheduler status")
                .json(200, "Status.", "{\"status\":\"running\",\"threadCount\":10}");
        doc.get("/scheduler/capabilities", TAG, "Scheduler capabilities")
                .description("Contract version, features, Quartz state, directories and whether Apache Hop is ready.")
                .json(200, "Capabilities.", """
                        {"contractVersion":1,
                         "features":{"runCrud":true,"taskCrud":true,"templateRead":true,"templates":true,
                                     "globalHistory":true,"sqlTask":false,"zipImport":true},
                         "quartz":{"started":true,"threads":10,"jobCount":3},
                         "home":"scheduler","projectHome":"projects",
                         "hop":{"ready":true,"reasons":[]},
                         "limits":{"logTailMax":10000}}""");
        doc.get("/scheduler/state/lost", TAG, "Enabled tasks missing from Quartz")
                .description("Tasks that are enabled in the metadata but not registered in Quartz, for example "
                        + "after a restart.")
                .json(200, "Lost schedules.", """
                        {"lostSchedules":[{"runId":"20261221090000","runStatus":"STARTED","taskName":"load_orders",
                                           "taskRunPolicy":"CRONTAB","taskGroup":null,"taskStartupOrder":0}]}""");
        doc.get("/scheduler/history", TAG, "Task history across runs")
                .description("Newest first. `summary` counts the whole time window, ignoring runId and taskName.")
                .query("hours", "integer", false, "Time window in hours (default 24; 0 = no limit).")
                .query("runId", "string", false, "Only this run.")
                .query("taskName", "string", false, "Only this task.")
                .query("limit", "integer", false, "Maximum entries (default 200, 1-2000).")
                .json(200, "History.", """
                        {"from":"2026-12-20 09:00:00","to":"2026-12-21 09:00:00","count":1,
                         "summary":{"running":0,"success":1,"failed":0},"history":[%s]}""".formatted(HISTORY));
        doc.get("/scheduler/describeCrontabExpr", TAG, "Check a cron expression")
                .description("An invalid expression answers HTTP 200 with `valid: false`.")
                .query("expr", "string", true, "Quartz cron expression (6 or 7 fields).")
                .json(200, "Next fire times (server time zone) or the error.", """
                        {"expr":"0 0 2 * * ?","valid":true,"nextFireTimes":["2026-12-22 02:00:00","2026-12-23 02:00:00"]}""")
                .json(400, "expr missing.", "{\"error\":\"expr is required\"}");
    }

    private static void projects(ApiDoc doc) {
        String type = "Template directory under `projectHome` (`A-Z a-z 0-9 _ . -`, at most 64 characters).";
        String path = "File path relative to the template directory (default `conf/defaultSchedulerTask.json`).";
        doc.get("/scheduler/project/list", TAG, "List templates")
                .json(200, "Template directory names.", "{\"projects\":[\"sales\",\"finance\"]}");
        doc.get("/scheduler/project/{projectType}", TAG, "Template details and its task list")
                .pathParam("projectType", type)
                .json(200, "Template.", """
                        {"projectType":"sales","projectDir":"projects/sales",
                         "taskListFile":"projects/sales/conf/defaultSchedulerTask.json","warnings":[],"tasks":[%s]}"""
                        .formatted(TASK_EXAMPLE))
                .json(404, "No such template.", "{\"error\":\"Project not found: sales\"}");
        doc.get("/scheduler/project/{projectType}/file", TAG, "Read a template file")
                .pathParam("projectType", type)
                .query("path", "string", false, path)
                .json(200, "File content (UTF-8 text).", """
                        {"projectType":"sales","path":"conf/defaultSchedulerTask.json","content":"{...}"}""")
                .json(400, "Bad template name or path.", "{\"error\":\"invalid project type: ../x\"}")
                .json(404, "No such file.", "{\"error\":\"template file not found: conf/x.json\"}");
        doc.post("/scheduler/project/{projectType}/upload", TAG, "Write a template file")
                .description("Creates the directory when needed and reloads the task list. `content` must be a "
                        + "JSON object.")
                .pathParam("projectType", type)
                .jsonBody("""
                        {"type":"object","required":["content"],
                         "properties":{"path":{"type":"string"},"content":{"type":"string","description":"File content (JSON text)."}}}""",
                        "{\"path\":\"conf/defaultSchedulerTask.json\",\"content\":\"{\\\"tasks\\\":[]}\"}")
                .json(200, "Written.", """
                        {"retCode":0,"projectType":"sales","path":"conf/defaultSchedulerTask.json",
                         "file":"/opt/slackerdb/projects/sales/conf/defaultSchedulerTask.json","taskCount":0,"warnings":[]}""")
                .json(400, "Bad name, path or content.", "{\"error\":\"content is required\"}");
        doc.post("/scheduler/project/{projectType}/delete", TAG, "Delete a template file")
                .pathParam("projectType", type)
                .query("path", "string", false, path + " May also be sent as `{\"path\": ...}` in the body.")
                .json(200, "Deleted.", """
                        {"retCode":0,"projectType":"sales","path":"conf/old.json","deleted":true}""")
                .json(404, "No such file.", "{\"error\":\"template file not found: conf/old.json\"}");
        doc.post("/scheduler/project/{projectType}/import", TAG, "Import a zip of template files")
                .description("Extracts the zip into the template directory, replacing existing files. At most "
                        + "50 MB (compressed and uncompressed) and 500 entries.")
                .pathParam("projectType", type)
                .jsonBody("""
                        {"type":"object","required":["contentBase64"],
                         "properties":{"contentBase64":{"type":"string","description":"The zip file, base64-encoded."}}}""",
                        "{\"contentBase64\":\"UEsDBBQAAAAI...\"}")
                .json(200, "Imported.", """
                        {"retCode":0,"projectType":"sales","count":2,"files":["conf/defaultSchedulerTask.json","flow/load.hwf"],
                         "taskCount":1,"warnings":[]}""")
                .json(400, "Bad name, base64, size or entry path.", "{\"error\":\"contentBase64 is required\"}");
    }

    private static void runs(ApiDoc doc) {
        String runId = "Run id.";
        doc.post("/scheduler/run/create", TAG, "Create a run from a template")
                .description("Creates the run directories and copies the template. Without `tasks` the template's "
                        + "task list is used. Unknown top-level fields are refused. The run is created stopped; "
                        + "start it with `POST /scheduler/run/{runId}/start`.")
                .jsonBody("""
                        {"type":"object","required":["projectType"],"additionalProperties":false,
                         "properties":{
                           "projectType":{"type":"string"},
                           "runId":{"type":"string","description":"Default: a timestamp yyyyMMddHHmmss."},
                           "configJson":{"type":"string","description":"Run variables as a JSON object string."},
                           "tasks":{"type":"array","items":{"$ref":"#/components/schemas/SchedulerTask"}}}}""",
                        "{\"projectType\":\"sales\",\"runId\":\"daily\"}")
                .json(201, "Created.", """
                        {"runId":"daily","projectType":"sales","status":"CREATED","workDir":"runs/daily","taskCount":3}""")
                .json(400, "Invalid request or tasks.", """
                        {"error":"invalid tasks","problems":["tasks[0].taskName is required"]}""")
                .json(409, "The run exists.", "{\"error\":\"Run already exists: daily\"}");
        doc.get("/scheduler/run/list", TAG, "List runs")
                .description("`status`: CREATED, STARTING, STARTED, FAILED, STOPPED or ABORTED.")
                .json(200, "Runs.", "{\"runs\":[" + RUN + "]}");
        doc.get("/scheduler/run/{runId}", TAG, "One run")
                .pathParam("runId", runId)
                .json(200, "The run.", RUN)
                .json(404, "No such run.", ERROR);
        doc.post("/scheduler/run/{runId}/start", TAG, "Start a run")
                .description("Registers the enabled tasks and starts them in the background; the status moves "
                        + "from STARTING to STARTED or FAILED.")
                .pathParam("runId", runId)
                .json(200, "Starting.", """
                        {"message":"Run starting","runId":"daily","status":"STARTING","tasksEnabled":3}""")
                .json(404, "No such run.", ERROR)
                .json(409, "The run is already starting.", "{\"error\":\"Run is starting: daily\"}");
        doc.post("/scheduler/run/{runId}/stop", TAG, "Pause all tasks of a run")
                .pathParam("runId", runId)
                .json(200, "Stopped.", "{\"message\":\"Run stopped\",\"runId\":\"daily\"}")
                .json(404, "No such run.", ERROR);
        doc.post("/scheduler/run/{runId}/abort", TAG, "Interrupt running tasks and pause the run")
                .pathParam("runId", runId)
                .json(200, "Aborted.", "{\"message\":\"Run aborted\",\"runId\":\"daily\"}")
                .json(404, "No such run.", ERROR);
        doc.post("/scheduler/run/{runId}/drop", TAG, "Delete a run")
                .description("Removes the schedules, the metadata and the run directory.")
                .pathParam("runId", runId)
                .json(200, "Dropped.", "{\"message\":\"Run dropped successfully\",\"runId\":\"daily\"}")
                .json(404, "No such run.", ERROR);
        doc.get("/scheduler/run/{runId}/log", TAG, "Run log files or the tail of a task log")
                .pathParam("runId", runId)
                .query("taskName", "string", false, "Without it, the log file names are listed.")
                .query("tail", "integer", false, "Lines from the end of the task log (default 200).")
                .json(200, "File list, or the lines of the task log.", """
                        {"runId":"daily","taskName":"load_orders","file":"logs/load_orders.log","totalLines":120,"lines":["..."]}""")
                .json(404, "No such run or log.", ERROR);
        doc.get("/scheduler/run/{runId}/variables", TAG, "Variables a task sees")
                .description("Merged in order: global `variables.properties`, the run's `conf/variables.properties`, "
                        + "the run configJson, then the task variables. Values are returned unmasked.")
                .pathParam("runId", runId)
                .query("taskName", "string", false, "Include this task's variables.")
                .json(200, "Variables.", """
                        {"runId":"daily","taskName":null,"variables":{"TARGET_SCHEMA":"sales"},
                         "frameworkVariables":["PROJECT_HOME","RUN_HOME","RUN_ID","PROJECT_TYPE","TASK_NAME","LOG_DIR","AUDIT_DIR","TASK_BEGIN_TIME"]}""")
                .json(404, "No such run.", ERROR);
    }

    private static void tasks(ApiDoc doc) {
        String runId = "Run id.";
        String byName = """
                {"type":"object","required":["taskName"],"properties":{"taskName":{"type":"string"}}}""";
        String nameExample = "{\"taskName\":\"load_orders\"}";
        doc.post("/scheduler/run/{runId}/task/schedule", TAG, "Register a task in Quartz")
                .description("A disabled task is left unregistered; the call still succeeds.")
                .pathParam("runId", runId)
                .jsonBody(byName, nameExample)
                .json(200, "Scheduled.", "{\"message\":\"Task scheduled\",\"runId\":\"daily\",\"taskName\":\"load_orders\"}")
                .json(404, "No such run or task.", ERROR);
        doc.post("/scheduler/run/{runId}/task/start", TAG, "Run or resume a task")
                .description("A RUN_ONCE task fires once; a periodic task is resumed. Registers the task first "
                        + "when needed.")
                .pathParam("runId", runId)
                .jsonBody(byName, nameExample)
                .json(200, "Started.", """
                        {"message":"Task started","runId":"daily","taskName":"load_orders","policy":"CRONTAB","action":"resumed"}""")
                .json(404, "No such run or task.", ERROR);
        doc.post("/scheduler/run/{runId}/task/stop", TAG, "Pause a task")
                .pathParam("runId", runId)
                .jsonBody(byName, nameExample)
                .json(200, "Stopped.", "{\"message\":\"Task stopped\",\"runId\":\"daily\",\"taskName\":\"load_orders\"}");
        doc.post("/scheduler/run/{runId}/task/abort", TAG, "Interrupt a running task")
                .pathParam("runId", runId)
                .jsonBody(byName, nameExample)
                .json(200, "Aborted.", "{\"message\":\"Task aborted\",\"runId\":\"daily\",\"taskName\":\"load_orders\"}");
        doc.post("/scheduler/run/{runId}/task/create", TAG, "Add a task to a run")
                .description("Stores the definition only; schedule or start it afterwards.")
                .pathParam("runId", runId)
                .jsonBody("{\"$ref\":\"#/components/schemas/SchedulerTask\"}", TASK_EXAMPLE)
                .json(201, "Created.", "{\"retCode\":0,\"runId\":\"daily\",\"taskName\":\"load_orders\",\"created\":1}")
                .json(400, "Invalid task.", "{\"error\":\"invalid task\",\"problems\":[\"taskCrontabExpr is required for CRONTAB\"]}")
                .json(404, "No such run.", ERROR)
                .json(409, "The task exists.", "{\"error\":\"Task already exists: load_orders\"}");
        doc.post("/scheduler/run/{runId}/task/update", TAG, "Change task fields")
                .description("Only the fields present are changed; `taskName` selects the task and cannot be "
                        + "changed. The Quartz registration is not updated.")
                .pathParam("runId", runId)
                .jsonBody("{\"$ref\":\"#/components/schemas/SchedulerTask\"}",
                        "{\"taskName\":\"load_orders\",\"taskEnabled\":false}")
                .json(200, "Updated.", "{\"retCode\":0,\"runId\":\"daily\",\"taskName\":\"load_orders\",\"updated\":true}")
                .json(400, "Invalid task.", null)
                .json(404, "No such task.", ERROR);
        doc.post("/scheduler/run/{runId}/task/delete", TAG, "Delete a task definition")
                .description("Removes the metadata only; it does not unschedule the task.")
                .pathParam("runId", runId)
                .query("taskName", "string", false, "Task name; may also be sent as `{\"taskName\": ...}` in the body.")
                .json(200, "Deleted.", "{\"retCode\":0,\"runId\":\"daily\",\"taskName\":\"load_orders\",\"deleted\":true}")
                .json(404, "No such task.", ERROR);
        doc.get("/scheduler/run/{runId}/task/list", TAG, "Tasks with their schedule and runtime state")
                .pathParam("runId", runId)
                .json(200, "Tasks.", """
                        {"runId":"daily","tasks":[{"taskName":"load_orders","taskRunPolicy":"CRONTAB","taskEnabled":true,
                          "scheduled":true,"triggerState":"NORMAL","nextFireTime":"2026-12-22 02:00:00",
                          "running":false,"queued":false,"lastRetCode":0,
                          "states":{"definition":"ENABLED","trigger":"NORMAL","runtime":"IDLE"}}]}""");
        doc.get("/scheduler/run/{runId}/task/history", TAG, "Task history of a run")
                .pathParam("runId", runId)
                .json(200, "History.", "{\"runId\":\"daily\",\"history\":[" + HISTORY + "]}");
    }
}
