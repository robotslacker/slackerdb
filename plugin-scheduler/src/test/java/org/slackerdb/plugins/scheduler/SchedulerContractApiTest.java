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

import org.slackerdb.plugins.scheduler.controller.SchedulerController;
import org.slackerdb.plugins.scheduler.entity.SchedulerRun;
import org.slackerdb.plugins.scheduler.entity.SchedulerTask;
import org.slackerdb.plugins.scheduler.meta.SchedulerMeta;
import org.slackerdb.plugins.scheduler.quartz.DynamicQuartzScheduler;
import org.slackerdb.plugins.scheduler.runner.TaskRequest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
        assertFalse(features.getBooleanValue("taskCrud"), "任务写接口尚未提供，必须如实声明为 false");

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
}
