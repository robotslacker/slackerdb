package org.slackerdb.dbserver.test;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 保存接口写回 S3 上的 data_service_schema / mcp_config：目录（前缀）、单个对象、不存在的对象三种情况，
 * 以及写回的内容在重启后能再读回来。S3 由 {@link FakeS3} 冒充。
 */
class S3ConfigSaveTest {

    private static final String TOOLS = """
            {
              "tools": [
                {
                  "name": "s3_echo",
                  "description": "Configured echo tool",
                  "category": "demo",
                  "inputSchema": { "type": "object" }
                }
              ],
              "resources": [
                { "uri": "memo://s3/one", "name": "one", "description": "kept", "contents": "x" }
              ]
            }
            """;

    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static FakeS3 s3;

    @BeforeAll
    static void start() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        s3 = new FakeS3();
    }

    @AfterAll
    static void stop() {
        s3.close();
    }

    private record Running(DBInstance instance, String baseUrl) {
    }

    private static Running start(String serviceSchema, String mcpConfig) throws Exception {
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPort(0);
        configuration.setPortX(0);
        configuration.setData("mem");
        configuration.setLog_level("INFO");
        configuration.setSqlHistory("OFF");
        configuration.setDataServiceHistory("OFF");
        configuration.setDataServiceSchema(serviceSchema);
        configuration.setMcpConfig(mcpConfig);
        DBInstance instance = new DBInstance(configuration);
        instance.start();
        return new Running(instance, "http://127.0.0.1:" + configuration.getPortX());
    }

    private static JSONObject post(Running running, String path) throws Exception {
        HttpResponse<String> response = CLIENT.send(HttpRequest.newBuilder(URI.create(running.baseUrl() + path))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString("{}")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), path + " -> " + response.body());
        return JSON.parseObject(response.body());
    }

    private static JSONArray array(String key, String section) {
        String content = s3.objects.get(key);
        assertNotNull(content, "object [" + key + "] was not written; objects: " + s3.objects.keySet());
        Object parsed = JSON.parse(content);
        return parsed instanceof JSONArray a ? a : ((JSONObject) parsed).getJSONArray(section);
    }

    private static boolean hasName(JSONArray entries, String field, String value) {
        return entries.stream().map(o -> (JSONObject) o).anyMatch(o -> value.equals(o.getString(field)));
    }

    @Test
    void saving_to_an_s3_prefix_writes_one_object_per_category_and_they_load_again() throws Exception {
        s3.objects.put("dir/svc/a.service", Files.readString(Path.of("conf/data_service_example.service")));
        s3.objects.put("dir/mcp/tools.mcp", TOOLS);

        Running first = start(s3.at("dir/svc/"), s3.at("dir/mcp/"));
        try {
            JSONObject saved = post(first, "/api/saveRegisterService");
            assertEquals(0, saved.getIntValue("retCode"), saved.toString());
            assertEquals("s3://lake/dir/svc/", saved.getString("savedPath"));
            assertTrue(hasName(array("dir/svc/data_service_example.service", null), "serviceName", "getUsers"));

            JSONObject tools = post(first, "/mcp/saveMCPTool");
            assertEquals(0, tools.getIntValue("retCode"), tools.toString());
            assertTrue(hasName(array("dir/mcp/demo.service", "tools"), "name", "s3_echo"));

            JSONObject resources = post(first, "/mcp/saveMCPSource");
            assertEquals(0, resources.getIntValue("retCode"), resources.toString());
        } finally {
            first.instance().stop();
        }

        // 重启：只留写回的对象，定义要能从 S3 再读回来
        s3.objects.remove("dir/svc/a.service");
        s3.objects.remove("dir/mcp/tools.mcp");
        Running second = start(s3.at("dir/svc/"), s3.at("dir/mcp/"));
        try {
            JSONObject dump = post(second, "/api/saveRegisterService");
            assertEquals(0, dump.getIntValue("retCode"), dump.toString());
            assertTrue(hasName(array("dir/svc/data_service_example.service", null), "serviceName", "getUsers"));
            post(second, "/mcp/saveMCPTool");
            assertTrue(hasName(array("dir/mcp/demo.service", "tools"), "name", "s3_echo"),
                    "the tool written to S3 must load again after a restart");
        } finally {
            second.instance().stop();
        }
    }

    @Test
    void saving_to_an_s3_object_replaces_only_its_section_and_a_missing_object_is_created() throws Exception {
        s3.objects.put("file/one.mcp", TOOLS);
        Running running = start("", s3.at("file/one.mcp"));
        try {
            JSONObject saved = post(running, "/mcp/saveMCPTool");
            assertEquals(0, saved.getIntValue("retCode"), saved.toString());
            assertEquals("s3://lake/file/one.mcp", saved.getString("savedPath"));
            assertTrue(hasName(array("file/one.mcp", "tools"), "name", "s3_echo"));
            assertTrue(hasName(array("file/one.mcp", "resources"), "uri", "memo://s3/one"),
                    "saving tools must keep the resources already in the object");
        } finally {
            running.instance().stop();
        }

        Running fresh = start(s3.at("file/missing/"), s3.at("file/new.mcp"));
        try {
            JSONObject created = post(fresh, "/mcp/saveMCPTool");
            assertEquals(0, created.getIntValue("retCode"), created.toString());
            assertTrue(created.getString("retMsg").contains("new file created"), created.toString());
            JSONObject root = JSON.parseObject(s3.objects.get("file/new.mcp"));
            assertNotNull(root.getJSONArray("tools"));
            assertNotNull(root.getJSONArray("resources"));

            // 以 / 结尾的前缀即使还空着，也是目录：按类别写
            JSONObject services = post(fresh, "/api/saveRegisterService");
            assertEquals(0, services.getIntValue("retCode"), services.toString());
        } finally {
            fresh.instance().stop();
        }
    }

    @Test
    void an_s3_error_while_saving_is_reported() throws Exception {
        Running running = start(s3.at("secret/svc.service"), s3.at("secret/one.mcp"));
        try {
            JSONObject services = post(running, "/api/saveRegisterService");
            assertEquals(-1, services.getIntValue("retCode"), services.toString());
            assertTrue(services.getString("retMsg").startsWith("Failed to save"), services.toString());
            JSONObject tools = post(running, "/mcp/saveMCPTool");
            assertEquals(-1, tools.getIntValue("retCode"), tools.toString());
            assertTrue(tools.getString("retMsg").contains("secret/one.mcp"), tools.toString());
        } finally {
            running.instance().stop();
        }
    }
}
