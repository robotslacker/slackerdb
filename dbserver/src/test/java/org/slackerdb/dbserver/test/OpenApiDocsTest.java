package org.slackerdb.dbserver.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.common.openapi.ManagementOpenApi;
import org.slackerdb.dbserver.server.DBInstance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 管理口的 OpenAPI 文档（{@code openapi=ON}）：默认关闭；打开后 /openapi 与 /swagger 可用，
 * 并且每个注册了的路由都有说明（调度、dbsyncer 都打开，覆盖全部说明）。
 */
public class OpenApiDocsTest {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    static Path tempDir;

    static DBInstance off;
    static DBInstance on;

    @BeforeAll
    static void initAll() throws Exception {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        off = start(base("oaoff"));

        ServerConfiguration all = base("oaon");
        all.setOpenapi("on");
        Path schedulerHome = Files.createDirectories(tempDir.resolve("scheduler"));
        all.setPluginProperty("plugin-scheduler.home", schedulerHome.toString());
        all.setPluginProperty("plugin-scheduler.projectHome", schedulerHome.toString());
        Path syncConfig = tempDir.resolve("dbsyncer.yml");
        Files.writeString(syncConfig, """
                version: 1
                connections:
                  pg_main:
                    type: postgres
                    url: jdbc:postgresql://127.0.0.1:1/appdb
                    username: sync_user
                    password: secret
                targets:
                  local:
                    schema: sync
                jobs:
                  - name: orders
                    source: pg_main
                    target: local
                    mode: snapshot+cdc
                    replication:
                      publication: sdb_pub_orders
                      slot: sdb_slot_orders
                    tables:
                      include:
                        - match: "public.orders"
                          target: "orders"
                          primaryKey: [id]
                """);
        all.setPluginProperty("plugin-dbsyncer.config", syncConfig.toString());
        on = start(all);
    }

    @AfterAll
    static void shutdown() {
        if (off != null) {
            off.stop();
        }
        if (on != null) {
            on.stop();
        }
    }

    private static ServerConfiguration base(String name) throws ServerException {
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPort(0);
        configuration.setPortX(0);
        configuration.setData(name);
        configuration.setLog_level("INFO");
        return configuration;
    }

    private static DBInstance start(ServerConfiguration configuration) throws Exception {
        DBInstance instance = new DBInstance(configuration);
        instance.start();
        assertEquals("RUNNING", instance.instanceState.toUpperCase());
        return instance;
    }

    private static HttpResponse<String> get(DBInstance instance, String path) throws Exception {
        return CLIENT.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + instance.serverConfiguration.getPortX() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode spec() throws Exception {
        HttpResponse<String> response = get(on, ManagementOpenApi.SPEC_PATH);
        assertEquals(200, response.statusCode(), response.body());
        return MAPPER.readTree(response.body());
    }

    @Test
    @DisplayName("openapi is OFF by default: /openapi and /swagger do not exist")
    void offByDefault() throws Exception {
        assertFalse(new ServerConfiguration().isOpenapiEnabled());
        // 随包的配置模板里写的是 openapi=OFF
        ServerConfiguration shipped = new ServerConfiguration();
        shipped.loadConfigurationFile("conf/dbserver.conf");
        assertEquals("OFF", shipped.getOpenapi());
        assertEquals(404, get(off, ManagementOpenApi.SPEC_PATH).statusCode());
        assertEquals(404, get(off, ManagementOpenApi.UI_PATH).statusCode());
    }

    @Test
    @DisplayName("openapi only accepts ON or OFF")
    void rejectsOtherValues() {
        assertThrows(ServerException.class, () -> new ServerConfiguration().setOpenapi("yes"));
    }

    @Test
    @DisplayName("/openapi is an OpenAPI 3 document with the API description")
    void specIsServed() throws Exception {
        JsonNode spec = spec();
        String dump = System.getProperty("openapi.dump");
        if (dump != null) {
            Files.writeString(Path.of(dump), spec.toPrettyString());
        }
        assertTrue(spec.path("openapi").asText().startsWith("3."), spec.path("openapi").asText());
        assertEquals("SlackerDB Server Management API", spec.path("info").path("title").asText());
        assertFalse(spec.path("info").path("version").asText().isBlank());
        JsonNode paths = spec.path("paths");
        for (String path : List.of("/status", "/api/{apiVersion}/{apiName}", "/mcp",
                "/scheduler/run/create", "/dbsyncer/jobs", "/definitions/{kind}/{id}")) {
            assertTrue(paths.has(path), "missing " + path);
        }
        assertTrue(paths.path("/api/{apiVersion}/{apiName}").has("get"));
        assertTrue(paths.path("/api/{apiVersion}/{apiName}").has("post"));
    }

    @Test
    @DisplayName("every registered route is described (nothing falls into Undocumented)")
    void everyRouteIsDocumented() throws Exception {
        JsonNode spec = spec();
        List<String> undocumented = new ArrayList<>();
        Set<String> listed = new TreeSet<>();
        for (Map.Entry<String, JsonNode> path : spec.path("paths").properties()) {
            for (Map.Entry<String, JsonNode> op : path.getValue().properties()) {
                listed.add(op.getKey() + " " + path.getKey());
                if (op.getValue().path("tags").get(0).asText().equals("Undocumented")) {
                    undocumented.add(op.getKey() + " " + path.getKey());
                }
            }
        }
        assertEquals(List.of(), undocumented, "routes without a description");
        Set<String> registered = ManagementOpenApi.registeredRoutes(on.dbInstanceX.getManagementApp());
        assertEquals(registered, listed, "the document lists exactly the registered routes");
    }

    @Test
    @DisplayName("routes of disabled capabilities are not listed")
    void disabledCapabilitiesAreNotListed() throws Exception {
        JsonNode paths = spec().path("paths");
        // /aichat 是 WebSocket，从不列出；没配 mcp_llm_server 也不存在
        assertFalse(paths.has("/aichat"));
        for (Iterator<String> it = paths.fieldNames(); it.hasNext(); ) {
            String path = it.next();
            assertFalse(path.equals("/sql/ws"), "WebSocket routes are not HTTP operations");
        }
    }

    @Test
    @DisplayName("each operation has a summary, responses, unique operationId and its path parameters")
    void operationsAreWellFormed() throws Exception {
        JsonNode spec = spec();
        Set<String> ids = new TreeSet<>();
        Pattern placeholder = Pattern.compile("\\{([^}]+)}");
        for (Map.Entry<String, JsonNode> path : spec.path("paths").properties()) {
            Set<String> expected = new TreeSet<>();
            Matcher m = placeholder.matcher(path.getKey());
            while (m.find()) {
                expected.add(m.group(1));
            }
            for (Map.Entry<String, JsonNode> op : path.getValue().properties()) {
                String where = op.getKey() + " " + path.getKey();
                JsonNode operation = op.getValue();
                assertFalse(operation.path("summary").asText().isBlank(), where);
                assertTrue(operation.path("responses").size() > 0, where);
                assertTrue(ids.add(operation.path("operationId").asText()), "duplicate operationId at " + where);
                Set<String> declared = new TreeSet<>();
                for (JsonNode p : operation.path("parameters")) {
                    if (p.path("in").asText().equals("path")) {
                        declared.add(p.path("name").asText());
                    }
                }
                assertEquals(expected, declared, "path parameters of " + where);
            }
        }
        // 引用的 schema 都已登记
        String text = spec.toString();
        Matcher ref = Pattern.compile("#/components/schemas/([A-Za-z]+)").matcher(text);
        while (ref.find()) {
            assertTrue(spec.path("components").path("schemas").has(ref.group(1)), "missing schema " + ref.group(1));
        }
        // 用到的分组都有说明
        Set<String> tags = new TreeSet<>();
        spec.path("tags").forEach(t -> tags.add(t.path("name").asText()));
        spec.path("paths").forEach(p -> p.forEach(op -> assertTrue(tags.contains(op.path("tags").get(0).asText()),
                "tag without description: " + op.path("tags").get(0).asText())));
    }

    @Test
    @DisplayName("/swagger serves the Swagger UI page")
    void swaggerUi() throws Exception {
        HttpResponse<String> response = get(on, ManagementOpenApi.UI_PATH);
        assertEquals(200, response.statusCode());
        assertTrue(response.body().toLowerCase().contains("swagger"), response.body());
        assertTrue(response.body().contains(ManagementOpenApi.SPEC_PATH), "the UI loads " + ManagementOpenApi.SPEC_PATH);
        assertFalse(response.body().contains("validator.swagger.io"), "the UI must not send the document to an outside validator");
    }
}
