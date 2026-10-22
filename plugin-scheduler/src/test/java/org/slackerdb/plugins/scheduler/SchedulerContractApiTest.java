package org.slackerdb.plugins.scheduler;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import io.javalin.Javalin;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.List;

import org.slackerdb.plugins.scheduler.controller.SchedulerController;
import org.slackerdb.plugins.scheduler.entity.SchedulerRun;
import org.slackerdb.plugins.scheduler.entity.SchedulerTask;
import org.slackerdb.plugins.scheduler.meta.SchedulerMeta;
import org.slackerdb.plugins.scheduler.quartz.DynamicQuartzScheduler;
import org.slackerdb.plugins.scheduler.runner.TaskRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 调度器"平台契约端点"的集成测试：{@code /scheduler/capabilities} 与 {@code /scheduler/state/lost}。
 *
 * <p>这两个端点是控制台（以及任何客户端）**不靠探测猜能力**的基础：
 * 前者声明契约版本、能力开关、Quartz 真实状态与 HOP 就绪判定；
 * 后者给出"定义还在、调度已丢"的权威列表（重启后一键恢复的依据）。</p>
 *
 * <p>不依赖外部数据库服务：用内存 DuckDB + 随机端口的 Javalin 起一套最小环境。</p>
 */
class SchedulerContractApiTest {

    @TempDir
    static Path tempDir;

    static Javalin app;
    static Connection connection;
    static SchedulerMeta meta;
    static DynamicQuartzScheduler quartz;
    static String baseUrl;

    @BeforeAll
    static void initAll() throws Exception {
        Path workHome = tempDir.resolve("work");
        Path projectHome = tempDir.resolve("projects");
        Files.createDirectories(workHome);
        Files.createDirectories(projectHome.resolve("demo"));
        // 故意不建 default/ 父项目：用来验证 hop.reasons 会报出来
        Files.createDirectories(projectHome.resolve("demo").resolve("conf"));

        // 与既有调度器测试保持一致：显式装载驱动、打开自动提交，并**先建 schema**。
        // 少了这一步，initializeTables 里的探测语句会在内存 DuckDB 上留下 pending result，
        // 后续 DDL 全部报 "Attempting to execute an unsuccessful or closed pending query result"。
        Class.forName("org.duckdb.DuckDBDriver");
        connection = DriverManager.getConnection("jdbc:duckdb:");
        connection.setAutoCommit(true);
        try (java.sql.Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS sysaux");
        }
        meta = new SchedulerMeta(connection, LoggerFactory.getLogger("test-contract-meta"));
        meta.initializeTables();

        // 一个实例 + 一个"启用但未登记到 Quartz"的任务 → 应被 /state/lost 报出来
        SchedulerRun run = new SchedulerRun();
        run.setRunId("20260101000000");
        run.setProjectType("demo");
        run.setStatus("STOPPED");
        run.setWorkDir(workHome.resolve("runs").resolve("20260101000000").toString());
        run.setCreateTime(LocalDateTime.now());
        run.setUpdateTime(LocalDateTime.now());
        meta.insertRun(run);

        SchedulerTask task = new SchedulerTask();
        task.setRunId("20260101000000");
        task.setTaskName("load_dim");
        task.setTaskScript("load_dim.hwf");
        task.setTaskScriptType("HOP");
        task.setTaskRunPolicy("CRONTAB");
        task.setTaskCrontabExpr("0 0 2 * * ?");
        task.setTaskEnabled(true);
        task.setTaskGroup("dim");
        task.setTaskStartupOrder(10);
        task.setCreateTime(LocalDateTime.now());
        task.setUpdateTime(LocalDateTime.now());
        meta.insertTask(task);

        quartz = new DynamicQuartzScheduler(LoggerFactory.getLogger("test-contract-quartz"), 4, meta);
        quartz.start();

        app = Javalin.create(config -> config.startup.showJavalinBanner = false).start(0);
        baseUrl = "http://127.0.0.1:" + app.port();

        // HOP 未配置：hop.ready 必须为 false 且给出原因
        TaskRequest.HopConfig hopConfig = new TaskRequest.HopConfig();
        SchedulerController controller = new SchedulerController(
                app, meta, quartz, LoggerFactory.getLogger("test-contract-controller"),
                workHome.toString(), projectHome.toString(), hopConfig);
        controller.registerRoutes();
    }

    @AfterAll
    static void tearDownAll() throws Exception {
        if (app != null) {
            app.stop();
        }
        if (quartz != null) {
            quartz.shutdown();
        }
        if (connection != null) {
            connection.close();
        }
    }

    private static HttpResponse<String> get(String path) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(String path, String body) throws Exception {
        return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create(baseUrl + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("/scheduler/capabilities 声明契约版本、能力开关、Quartz 真实状态与 HOP 就绪")
    void capabilitiesDeclareContractAndReadiness() throws Exception {
        HttpResponse<String> response = get("/scheduler/capabilities");
        assertEquals(200, response.statusCode(), "GET /scheduler/capabilities 应为 200");

        JSONObject capabilities = JSONObject.parseObject(response.body());
        assertEquals(1, capabilities.getIntValue("contractVersion"), "契约版本应为 1");

        JSONObject features = capabilities.getJSONObject("features");
        assertNotNull(features, "必须声明 features");
        assertTrue(features.getBooleanValue("runCrud"), "实例操作已可用");
        assertTrue(features.getBooleanValue("taskCrud"), "任务写接口已提供（M2），能力必须如实声明为 true");

        JSONObject quartzInfo = capabilities.getJSONObject("quartz");
        assertTrue(quartzInfo.getBooleanValue("started"), "Quartz 应报告为已启动（不再是硬编码常量）");
        assertEquals(4, quartzInfo.getIntValue("threads"));

        JSONObject hop = capabilities.getJSONObject("hop");
        assertNotNull(hop, "必须声明 HOP 就绪判定");
        assertFalse(hop.getBooleanValue("ready"), "未配置 hop.runScript 时 ready 必须为 false");
        JSONArray reasons = hop.getJSONArray("reasons");
        assertNotNull(reasons, "未就绪时必须给出原因");
        assertTrue(reasons.size() >= 1, "未就绪时 reasons 不能为空");
    }

    @Test
    @DisplayName("/scheduler/state/lost 报出'定义还在、调度已丢'的任务")
    void lostSchedulesReportsDefinitionWithoutTrigger() throws Exception {
        HttpResponse<String> response = get("/scheduler/state/lost");
        assertEquals(200, response.statusCode(), "GET /scheduler/state/lost 应为 200");

        JSONArray lost = JSONObject.parseObject(response.body()).getJSONArray("lostSchedules");
        assertNotNull(lost, "响应必须包含 lostSchedules 数组");

        boolean found = false;
        for (int i = 0; i < lost.size(); i++) {
            JSONObject item = lost.getJSONObject(i);
            if ("load_dim".equals(item.getString("taskName"))) {
                found = true;
                assertEquals("20260101000000", item.getString("runId"));
                assertEquals("dim", item.getString("taskGroup"));
            }
        }
        assertTrue(found, "启用了但没有登记到 Quartz 的任务必须出现在 lostSchedules 中；实际："
                + lost.toJSONString());
    }

    @Test
    @DisplayName("API 内联任务：不写 taskScriptType 时默认 HOP（与模板同源），小写类型归一化为大写")
    void inlineTasksDefaultToHopAndAreNormalized() throws Exception {
        String runId = "20260202000001";
        HttpResponse<String> response = post("/scheduler/run/create", """
                {
                  "runId": "%s",
                  "projectType": "demo",
                  "tasks": [
                    { "taskName": "无类型", "taskScript": "echo hi" },
                    { "taskName": "小写类型", "taskScript": "echo hi", "taskScriptType": "command" }
                  ]
                }
                """.formatted(runId));
        assertEquals(201, response.statusCode(), "合法任务应创建成功，实际响应: " + response.body());
        assertEquals(2, JSONObject.parseObject(response.body()).getIntValue("taskCount"));

        List<SchedulerTask> tasks = meta.getTasksByRunId(runId);
        assertEquals(2, tasks.size(), "两个任务都应入库");
        for (SchedulerTask task : tasks) {
            if ("无类型".equals(task.getTaskName())) {
                // 曾经这里默认落成 SQL（运行期必然被拒），现在与模板统一默认 HOP
                assertEquals("HOP", task.getTaskScriptType(),
                        "不写 taskScriptType 时应默认 HOP（与 TaskTemplateLoader 同源），实际: "
                                + task.getTaskScriptType());
            } else {
                assertEquals("COMMAND", task.getTaskScriptType(),
                        "小写类型应归一化为大写，实际: " + task.getTaskScriptType());
            }
        }
    }

    @Test
    @DisplayName("API 内联任务不合格时整单 400（含 SQL），且不留下实例目录/运行记录")
    void invalidInlineTasksAreRejectedWithoutSideEffects() throws Exception {
        String runId = "20260202000002";
        HttpResponse<String> response = post("/scheduler/run/create", """
                {
                  "runId": "%s",
                  "projectType": "demo",
                  "tasks": [
                    { "taskName": "sql任务", "taskScript": "select 1", "taskScriptType": "SQL" },
                    { "taskName": "缺cron", "taskScript": "x.hwf", "taskRunPolicy": "CRONTAB" }
                  ]
                }
                """.formatted(runId));
        assertEquals(400, response.statusCode(), "不合格的任务定义必须整单拒绝，实际响应: " + response.body());

        JSONObject body = JSONObject.parseObject(response.body());
        JSONArray problems = body.getJSONArray("problems");
        assertNotNull(problems, "拒绝时必须逐条给出问题，实际响应: " + response.body());
        assertEquals(2, problems.size(), "两条不合格任务应各报一条，实际: " + problems);
        String text = problems.toJSONString();
        assertTrue(text.contains("SQL"), "应指出 SQL 不受支持，实际: " + problems);
        assertTrue(text.contains("CRONTAB"), "应指出 CRONTAB 缺少表达式，实际: " + problems);

        // 关键：先校验后落地 —— 不能留下“建了一半”的实例
        assertNull(meta.getRun(runId), "任务定义不合格时不应写入运行记录");
        assertFalse(Files.exists(tempDir.resolve("work").resolve("runs").resolve(runId)),
                "任务定义不合格时不应创建实例目录");
    }

    @Test
    @DisplayName("API 内联任务支持与模板相同的字段：taskRetryTimes/Interval、taskMandatory、任务级 variables")
    void inlineTasksSupportRetryMandatoryAndVariables() throws Exception {
        String runId = "20260202000003";
        HttpResponse<String> response = post("/scheduler/run/create", """
                {
                  "runId": "%s",
                  "projectType": "demo",
                  "tasks": [
                    {
                      "taskName": "重试任务",
                      "taskScript": "echo hi",
                      "taskScriptType": "SHELL",
                      "taskFailPolicy": "RETRY",
                      "taskRetryTimes": 3,
                      "taskRetryInterval": 15,
                      "taskMandatory": true,
                      "variables": { "BIZ_HOST": "10.0.0.1", "BIZ_PORT": 1521 }
                    }
                  ]
                }
                """.formatted(runId));
        assertEquals(201, response.statusCode(), "合法任务应创建成功，实际响应: " + response.body());

        List<SchedulerTask> tasks = meta.getTasksByRunId(runId);
        assertEquals(1, tasks.size());
        SchedulerTask task = tasks.get(0);
        assertEquals(3, task.getTaskRetryTimes(), "taskRetryTimes 必须落库（曾被静默丢弃）");
        assertEquals(15, task.getTaskRetryInterval(), "taskRetryInterval 必须落库（曾被静默丢弃）");
        assertTrue(task.isTaskMandatory(), "taskMandatory 必须落库（否则必选语义丢失）");

        JSONObject variables = JSONObject.parseObject(task.getVariablesJson());
        assertNotNull(variables, "任务级 variables 应被拍平写入 variables_json，实际: " + task.getVariablesJson());
        assertEquals("10.0.0.1", variables.getString("BIZ_HOST"));
        assertEquals("1521", variables.getString("BIZ_PORT"), "数字值应转成字符串");
    }

    @Test
    @DisplayName("RETRY 却 retryTimes<=0、嵌套 variables、非布尔 mandatory：整单 400")
    void invalidRetryAndVariablesAreRejected() throws Exception {
        String runId = "20260202000004";
        HttpResponse<String> response = post("/scheduler/run/create", """
                {
                  "runId": "%s",
                  "projectType": "demo",
                  "tasks": [
                    { "taskName": "空重试", "taskScript": "echo hi", "taskFailPolicy": "RETRY" },
                    { "taskName": "嵌套变量", "taskScript": "echo hi",
                      "variables": { "NESTED": { "a": 1 } } },
                    { "taskName": "坏必选", "taskScript": "echo hi", "taskMandatory": "yes" }
                  ]
                }
                """.formatted(runId));
        assertEquals(400, response.statusCode(),
                "不可重试的 RETRY 与非法 variables/mandatory 必须整单拒绝，实际响应: " + response.body());

        String problems = JSONObject.parseObject(response.body()).getJSONArray("problems").toJSONString();
        assertTrue(problems.contains("taskRetryTimes"),
                "应指出 RETRY 缺少 taskRetryTimes（运行期会静默降级），实际: " + problems);
        assertTrue(problems.contains("variables[NESTED]"), "应指出嵌套变量不受支持，实际: " + problems);
        assertTrue(problems.contains("taskMandatory"), "应指出 taskMandatory 必须是布尔值，实际: " + problems);
        assertNull(meta.getRun(runId), "拒绝时不应写入运行记录");
    }

    @Test
    @DisplayName("内联任务出现未知字段（拼错）时 400，不再静默忽略")
    void unknownInlineTaskFieldIsRejected() throws Exception {
        String runId = "20260202000005";
        HttpResponse<String> response = post("/scheduler/run/create", """
                {
                  "runId": "%s",
                  "projectType": "demo",
                  "tasks": [
                    { "taskName": "拼错字段", "taskScript": "echo hi", "taskTimeouts": 600 }
                  ]
                }
                """.formatted(runId));
        assertEquals(400, response.statusCode(), "未知字段必须被拒绝，实际响应: " + response.body());

        String problems = JSONObject.parseObject(response.body()).getJSONArray("problems").toJSONString();
        assertTrue(problems.contains("未知字段[taskTimeouts]"),
                "应指出拼错的字段名（taskTimeouts ≠ taskTimeout），实际: " + problems);
        assertNull(meta.getRun(runId), "拒绝时不应写入运行记录");
    }

    @Test
    @DisplayName("创建实例请求顶层字段拼错（task 而非 tasks）时 400，不静默回落到模板任务")
    void unknownRunBodyFieldIsRejected() throws Exception {
        String runId = "20260202000006";
        HttpResponse<String> response = post("/scheduler/run/create", """
                {
                  "runId": "%s",
                  "projectType": "demo",
                  "task": [ { "taskName": "被拼错的任务", "taskScript": "echo hi" } ]
                }
                """.formatted(runId));
        assertEquals(400, response.statusCode(),
                "顶层未知字段必须被拒绝（否则会静默回落到模板任务），实际响应: " + response.body());

        JSONObject body = JSONObject.parseObject(response.body());
        assertEquals("invalid request", body.getString("error"));
        assertTrue(body.getJSONArray("problems").toJSONString().contains("未知字段[task]"),
                "应指出顶层拼错的字段，实际: " + body.getJSONArray("problems"));
        assertNull(meta.getRun(runId), "拒绝时不应写入运行记录");
        assertFalse(Files.exists(tempDir.resolve("work").resolve("runs").resolve(runId)),
                "拒绝时不应创建实例目录");
    }

    @Test
    @DisplayName("tasks 不是数组时 400（而不是 500 或静默回落）")
    void nonArrayTasksAreRejected() throws Exception {
        String runId = "20260202000007";
        HttpResponse<String> response = post("/scheduler/run/create", """
                {
                  "runId": "%s",
                  "projectType": "demo",
                  "tasks": { "taskName": "对象形式", "taskScript": "echo hi" }
                }
                """.formatted(runId));
        assertEquals(400, response.statusCode(), "tasks 不是数组时应 400，实际响应: " + response.body());
        assertTrue(JSONObject.parseObject(response.body()).getJSONArray("problems").toJSONString()
                        .contains("tasks 必须是数组"),
                "应指出 tasks 必须是数组，实际: " + response.body());
        assertNull(meta.getRun(runId));
    }

    // ========== 任务写接口（M2 桶 A） ==========

    private static void insertStoppedRun(String runId) throws Exception {
        SchedulerRun run = new SchedulerRun();
        run.setRunId(runId);
        run.setProjectType("demo");
        run.setStatus("STOPPED");
        run.setWorkDir(tempDir.resolve("work").resolve("runs").resolve(runId).toString());
        run.setCreateTime(LocalDateTime.now());
        run.setUpdateTime(LocalDateTime.now());
        meta.insertRun(run);
    }

    @Test
    @DisplayName("任务写接口：create → list → update → delete 全链路")
    void taskCrudRoundTrip() throws Exception {
        String runId = "20260202000010";
        insertStoppedRun(runId);

        HttpResponse<String> created = post("/scheduler/run/" + runId + "/task/create", """
                {
                  "taskName": "load_fact",
                  "taskScript": "load_fact.hwf",
                  "taskScriptType": "HOP",
                  "taskRunPolicy": "CRONTAB",
                  "taskCrontabExpr": "0 0 3 * * ?",
                  "taskFailPolicy": "STOP",
                  "taskStartupOrder": 20,
                  "taskGroup": "fact"
                }
                """);
        assertEquals(201, created.statusCode(), "创建任务应 201，实际: " + created.body());
        assertNotNull(meta.getTask(runId, "load_fact"), "任务应落库");

        String listBody = get("/scheduler/run/" + runId + "/task/list").body();
        assertTrue(listBody.contains("load_fact"), "任务列表应包含新任务，实际: " + listBody);

        HttpResponse<String> updated = post("/scheduler/run/" + runId + "/task/update", """
                { "taskName": "load_fact", "taskCrontabExpr": "0 30 3 * * ?", "taskEnabled": false }
                """);
        assertEquals(200, updated.statusCode(), "更新任务应 200，实际: " + updated.body());
        SchedulerTask afterUpdate = meta.getTask(runId, "load_fact");
        assertEquals("0 30 3 * * ?", afterUpdate.getTaskCrontabExpr(), "cron 应被改掉");
        assertFalse(afterUpdate.isTaskEnabled(), "taskEnabled 应被改掉");
        assertEquals("load_fact.hwf", afterUpdate.getTaskScript(), "未传的字段应保持原值（局部更新）");

        HttpResponse<String> deleted = post("/scheduler/run/" + runId + "/task/delete",
                """
                        { "taskName": "load_fact" }
                        """);
        assertEquals(200, deleted.statusCode(), "删除任务应 200，实际: " + deleted.body());
        assertNull(meta.getTask(runId, "load_fact"), "任务应从库里消失");

        HttpResponse<String> again = post("/scheduler/run/" + runId + "/task/delete",
                """
                        { "taskName": "load_fact" }
                        """);
        assertEquals(404, again.statusCode(), "删第二次应 404，实际: " + again.body());
    }

    @Test
    @DisplayName("任务写接口的校验：类型/策略/cron/重复/未知实例")
    void taskCrudValidation() throws Exception {
        String runId = "20260202000011";
        insertStoppedRun(runId);

        HttpResponse<String> badType = post("/scheduler/run/" + runId + "/task/create", """
                { "taskName": "t1", "taskScript": "a.sql", "taskScriptType": "SQL" }
                """);
        assertEquals(400, badType.statusCode(), "SQL 不是任务类型，应 400，实际: " + badType.body());
        assertTrue(badType.body().contains("taskScriptType"), "应指出是脚本类型的问题，实际: " + badType.body());

        HttpResponse<String> badCron = post("/scheduler/run/" + runId + "/task/create", """
                { "taskName": "t2", "taskScript": "a.hwf", "taskRunPolicy": "CRONTAB" }
                """);
        assertEquals(400, badCron.statusCode(), "CRONTAB 缺表达式应 400，实际: " + badCron.body());

        HttpResponse<String> ok = post("/scheduler/run/" + runId + "/task/create", """
                { "taskName": "t3", "taskScript": "a.hwf" }
                """);
        assertEquals(201, ok.statusCode(), "最小字段应能建，实际: " + ok.body());

        HttpResponse<String> duplicate = post("/scheduler/run/" + runId + "/task/create", """
                { "taskName": "t3", "taskScript": "a.hwf" }
                """);
        assertEquals(409, duplicate.statusCode(), "同名应 409，实际: " + duplicate.body());

        HttpResponse<String> unknownRun = post("/scheduler/run/no-such-run/task/create", """
                { "taskName": "t4", "taskScript": "a.hwf" }
                """);
        assertEquals(404, unknownRun.statusCode(), "未知实例应 404，实际: " + unknownRun.body());

        HttpResponse<String> caps = get("/scheduler/capabilities");
        assertTrue(caps.body().contains("\"taskCrud\":true"),
                "能力里 taskCrud 应为 true，实际: " + caps.body());
    }

    // ========== 模板写接口（M2） ==========

    @Test
    @DisplayName("模板上传 → 读回 → 删除 全链路，上传后立即重新校验")
    void templateUploadReadDelete() throws Exception {
        String projectType = "itpl";
        String template = """
                {
                  "tasks": [
                    { "taskName": "t1", "taskScript": "a.hwf", "taskRunPolicy": "CRONTAB",
                      "taskCrontabExpr": "0 0 5 * * ?" }
                  ]
                }
                """;
        JSONObject uploadPayload = new JSONObject();
        uploadPayload.put("path", "conf/defaultSchedulerTask.json");
        uploadPayload.put("content", template);
        String uploadBody = uploadPayload.toJSONString();

        HttpResponse<String> response = post("/scheduler/project/" + projectType + "/upload", uploadBody);
        assertEquals(200, response.statusCode(), "上传模板应 200，实际: " + response.body());
        JSONObject body = JSONObject.parseObject(response.body());
        assertEquals(1, body.getIntValue("taskCount"), "上传后应立即解析出 1 个任务，实际: " + response.body());

        HttpResponse<String> project = get("/scheduler/project/" + projectType);
        assertTrue(project.body().contains("t1"), "项目详情应包含模板任务，实际: " + project.body());

        HttpResponse<String> file = get("/scheduler/project/" + projectType
                + "/file?path=conf/defaultSchedulerTask.json");
        assertEquals(200, file.statusCode(), "读模板文件应 200，实际: " + file.body());
        assertTrue(file.body().contains("t1"), "读回的内容应包含任务名，实际: " + file.body());

        HttpResponse<String> deleted = post("/scheduler/project/" + projectType + "/delete",
                "{\"path\":\"conf/defaultSchedulerTask.json\"}");
        assertEquals(200, deleted.statusCode(), "删除模板应 200，实际: " + deleted.body());

        HttpResponse<String> gone = get("/scheduler/project/" + projectType
                + "/file?path=conf/defaultSchedulerTask.json");
        assertEquals(404, gone.statusCode(), "删除后再读应 404，实际: " + gone.body());
    }

    @Test
    @DisplayName("模板接口拒绝越界路径与坏 JSON，并如实声明 templates=true")
    void templateRejectsTraversalAndBadJson() throws Exception {
        String projectType = "itpl2";

        HttpResponse<String> traversal = post("/scheduler/project/" + projectType + "/upload",
                "{\"path\":\"../../evil.json\",\"content\":\"{}\"}");
        assertEquals(400, traversal.statusCode(), "越界路径应 400，实际: " + traversal.body());

        HttpResponse<String> absolute = get("/scheduler/project/" + projectType + "/file?path=/etc/passwd");
        assertEquals(400, absolute.statusCode(), "绝对路径应 400，实际: " + absolute.body());

        HttpResponse<String> badJson = post("/scheduler/project/" + projectType + "/upload",
                "{\"path\":\"conf/x.json\",\"content\":\"{ not json\"}");
        assertEquals(400, badJson.statusCode(), "坏 JSON 应 400（先校验后落盘），实际: " + badJson.body());

        HttpResponse<String> caps = get("/scheduler/capabilities");
        assertTrue(caps.body().contains("\"templates\":true"),
                "能力里 templates 应为 true，实际: " + caps.body());
    }

    @Test
    @DisplayName("/scheduler/project/list 不被 {projectType} 路由吃掉")
    void projectListRouteIsNotShadowed() throws Exception {
        HttpResponse<String> response = get("/scheduler/project/list");
        assertEquals(200, response.statusCode(),
                "静态路由必须优先于参数化路由，实际: " + response.body());
        assertTrue(response.body().contains("projects"),
                "应返回 projects 数组，实际: " + response.body());
        assertFalse(response.body().contains("Project not found"),
                "不应落到 handleGetProject，实际: " + response.body());
    }

    // ========== 跨 run 执行流水（globalHistory） ==========

    private static void seedHistory(String runId, String taskName, int retCode,
                                    java.time.LocalDateTime start, java.time.LocalDateTime end) throws Exception {
        org.slackerdb.plugins.scheduler.entity.TaskHistory row =
                new org.slackerdb.plugins.scheduler.entity.TaskHistory();
        row.setRunId(runId);
        row.setTaskName(taskName);
        row.setRetCode(retCode);
        row.setRetMsg(retCode == 0 ? "ok" : "boom");
        row.setStartTime(start);
        row.setEndTime(end);
        meta.insertTaskHistory(row);
    }

    @Test
    @DisplayName("globalHistory：跨 run 倒序、可过滤、带成功/失败汇总")
    void globalHistoryAcrossRuns() throws Exception {
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        seedHistory("20260202000020", "t_ok", 0, now.minusMinutes(10), now.minusMinutes(9));
        seedHistory("20260202000021", "t_fail", 1, now.minusMinutes(5), now.minusMinutes(4));

        HttpResponse<String> response = get("/scheduler/history?hours=24&limit=50");
        assertEquals(200, response.statusCode(), "查历史应 200，实际: " + response.body());
        JSONObject body = JSONObject.parseObject(response.body());
        JSONArray history = body.getJSONArray("history");
        assertNotNull(history, "必须返回 history 数组");
        assertTrue(history.size() >= 2, "至少两条流水，实际: " + history.size());
        assertEquals("t_fail", history.getJSONObject(0).getString("taskName"),
                "应按时间倒序（新的在前），实际: " + history.getJSONObject(0));

        JSONObject summary = body.getJSONObject("summary");
        assertEquals(1, summary.getIntValue("success"), "成功计数应为 1，实际: " + summary);
        assertEquals(1, summary.getIntValue("failed"), "失败计数应为 1，实际: " + summary);

        HttpResponse<String> filtered = get("/scheduler/history?hours=24&runId=20260202000020");
        assertTrue(JSONObject.parseObject(filtered.body()).getJSONArray("history").toJSONString()
                        .contains("t_ok"),
                "按 runId 过滤应只剩 t_ok，实际: " + filtered.body());

        HttpResponse<String> limited = get("/scheduler/history?hours=24&limit=1");
        assertEquals(1, JSONObject.parseObject(limited.body()).getJSONArray("history").size(),
                "limit 应生效");

        HttpResponse<String> caps = get("/scheduler/capabilities");
        assertTrue(caps.body().contains("\"globalHistory\":true"),
                "能力里 globalHistory 应为 true，实际: " + caps.body());
    }

    // ========== 模板 zip 导入（zipImport） ==========

    private static String zipBase64(java.util.Map<String, String> files) throws Exception {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (java.util.Map.Entry<String, String> entry : files.entrySet()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return java.util.Base64.getEncoder().encodeToString(bytes.toByteArray());
    }

    @Test
    @DisplayName("zipImport：整包导入模板并立即可用")
    void zipImportProject() throws Exception {
        String projectType = "itzip";
        String taskList = """
                { "tasks": [ { "taskName": "zip_task", "taskScript": "scripts/z.hwf" } ] }
                """;
        String base64 = zipBase64(java.util.Map.of(
                "conf/defaultSchedulerTask.json", taskList,
                "scripts/z.hwf", "// hello from zip"));

        JSONObject payload = new JSONObject();
        payload.put("contentBase64", base64);
        HttpResponse<String> response = post("/scheduler/project/" + projectType + "/import", payload.toJSONString());
        assertEquals(200, response.statusCode(), "导入 zip 应 200，实际: " + response.body());
        JSONObject body = JSONObject.parseObject(response.body());
        assertEquals(2, body.getIntValue("count"), "应写入 2 个文件，实际: " + response.body());
        assertEquals(1, body.getIntValue("taskCount"), "导入后应立刻解析出 1 个任务，实际: " + response.body());

        HttpResponse<String> project = get("/scheduler/project/" + projectType);
        assertTrue(project.body().contains("zip_task"), "项目详情应包含导入的任务，实际: " + project.body());

        HttpResponse<String> caps = get("/scheduler/capabilities");
        assertTrue(caps.body().contains("\"zipImport\":true"), "能力里 zipImport 应为 true，实际: " + caps.body());
    }

    @Test
    @DisplayName("zipImport：拒绝越界条目与坏 base64")
    void zipImportRejectsTraversal() throws Exception {
        String projectType = "itzip2";
        String base64 = zipBase64(java.util.Map.of(
                "../evil.txt", "pwned",
                "conf/defaultSchedulerTask.json", "{\"tasks\":[]}"));

        JSONObject payload = new JSONObject();
        payload.put("contentBase64", base64);
        HttpResponse<String> response = post("/scheduler/project/" + projectType + "/import", payload.toJSONString());
        assertEquals(400, response.statusCode(), "越界条目应 400，实际: " + response.body());
        assertFalse(Files.exists(tempDir.resolve("projects").resolve("evil.txt")),
                "越界文件绝不能被写到项目目录之外");

        HttpResponse<String> badBase64 = post("/scheduler/project/" + projectType + "/import",
                "{\"contentBase64\":\"not-base64!!\"}");
        assertEquals(400, badBase64.statusCode(), "坏 base64 应 400，实际: " + badBase64.body());
    }

    @Test
    @DisplayName("zipImport：单个巨型条目在解压过程中就被上限挡住（不是先读满内存再判）")
    void zipImportRejectsOversizedEntry() throws Exception {
        // 51 MB 的零字节：deflate 后只有几十 KB，能轻松通过 base64 上传；解压却是 51 MB。
        // 改造前是 readAllBytes() 之后再判大小，这条请求足以把服务端堆打满。
        byte[] oversized = new byte[51 * 1024 * 1024];
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("conf/defaultSchedulerTask.json"));
            zip.write(oversized);
            zip.closeEntry();
        }
        JSONObject payload = new JSONObject();
        payload.put("contentBase64", java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()));

        HttpResponse<String> response = post("/scheduler/project/itzip3/import", payload.toJSONString());
        assertEquals(400, response.statusCode(), "超过解压上限应 400，实际: " + response.body());
        assertTrue(response.body().contains("50 MB"), "错误信息应说明大小上限，实际: " + response.body());
        assertFalse(Files.exists(tempDir.resolve("projects").resolve("itzip3")
                        .resolve("conf").resolve("defaultSchedulerTask.json")),
                "被拒绝的条目不应落盘（写入在整条读完之后）");
    }

    // ========== 契约夹具（W0）：字段只增不减 ==========

    /** 递归比较：夹具里的字段必须在实际响应里存在（多出来的新字段允许）。 */
    private static void assertContainsAll(Object expected, Object actual, String path, List<String> missing) {
        if (!(expected instanceof JSONObject eo) || !(actual instanceof JSONObject ao)) {
            return;
        }
        for (String key : eo.keySet()) {
            if (key.startsWith("_")) {
                continue;
            }
            String where = path.isEmpty() ? key : path + "." + key;
            if (!ao.containsKey(key)) {
                missing.add(where);
                continue;
            }
            assertContainsAll(eo.get(key), ao.get(key), where, missing);
        }
    }

    @Test
    @DisplayName("契约夹具：/scheduler/capabilities 的字段只增不减")
    void capabilitiesMatchFixture() throws Exception {
        java.nio.file.Path fixture = java.nio.file.Paths.get(
                "..", "dbdesk-docs", "contract", "scheduler-capabilities.v1.json");
        org.junit.jupiter.api.Assumptions.assumeTrue(java.nio.file.Files.isRegularFile(fixture),
                "没有契约夹具（可能只拿了模块），跳过");

        JSONObject expected = JSONObject.parseObject(
                java.nio.file.Files.readString(fixture, java.nio.charset.StandardCharsets.UTF_8));
        JSONObject actual = JSONObject.parseObject(get("/scheduler/capabilities").body());

        List<String> missing = new java.util.ArrayList<>();
        assertContainsAll(expected, actual, "", missing);
        assertTrue(missing.isEmpty(), "实际响应缺少契约字段（破坏性变更）: " + missing);
    }
}
