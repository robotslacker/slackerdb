package org.slackerdb.dbproxy.test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slackerdb.common.exceptions.ServerException;
import org.slackerdb.common.openapi.ManagementOpenApi;
import org.slackerdb.dbproxy.configuration.ServerConfiguration;
import org.slackerdb.dbproxy.server.ProxyInstance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/** dbproxy 管理口的 OpenAPI 文档：默认关闭；打开后 /openapi、/swagger 可用，且每个路由都有说明。 */
public class ProxyOpenApiTest {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static ProxyInstance off;
    static ProxyInstance on;

    @BeforeAll
    static void initAll() throws Exception {
        off = start(new ServerConfiguration());
        ServerConfiguration enabled = new ServerConfiguration();
        enabled.setOpenapi("ON");
        on = start(enabled);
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

    private static ProxyInstance start(ServerConfiguration configuration) throws Exception {
        configuration.setPort(0);
        configuration.setPortX(0);
        ProxyInstance proxy = new ProxyInstance(configuration);
        proxy.start();
        return proxy;
    }

    private static HttpResponse<String> get(ProxyInstance proxy, String path) throws Exception {
        return CLIENT.send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + proxy.serverConfiguration.getPortX() + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("openapi is OFF by default and only accepts ON or OFF")
    void offByDefault() throws Exception {
        assertFalse(new ServerConfiguration().isOpenapiEnabled());
        ServerConfiguration shipped = new ServerConfiguration();
        shipped.loadConfigurationFile("conf/dbproxy.conf");
        assertFalse(shipped.isOpenapiEnabled());
        assertThrows(ServerException.class, () -> new ServerConfiguration().setOpenapi("1"));
        // 关闭时 /openapi 当作别名转发：没有这个数据库，404
        assertEquals(404, get(off, ManagementOpenApi.SPEC_PATH).statusCode());
        assertEquals(404, get(off, ManagementOpenApi.UI_PATH).statusCode());
    }

    @Test
    @DisplayName("every registered route is described, the document validates its own structure")
    void everyRouteIsDocumented() throws Exception {
        HttpResponse<String> response = get(on, ManagementOpenApi.SPEC_PATH);
        assertEquals(200, response.statusCode(), response.body());
        JsonNode spec = MAPPER.readTree(response.body());
        String dump = System.getProperty("openapi.dump");
        if (dump != null) {
            Files.writeString(Path.of(dump), spec.toPrettyString());
        }
        assertEquals("SlackerDB Proxy Management API", spec.path("info").path("title").asText());

        List<String> undocumented = new ArrayList<>();
        Set<String> routes = new TreeSet<>();
        for (Map.Entry<String, JsonNode> path : spec.path("paths").properties()) {
            for (Map.Entry<String, JsonNode> op : path.getValue().properties()) {
                String tag = op.getValue().path("tags").get(0).asText();
                if (tag.equals("Undocumented")) {
                    undocumented.add(op.getKey() + " " + path.getKey());
                }
                // 转发以 /{alias}/{path} 记录，实际路由是 /*
                routes.add(op.getKey() + " " + (path.getKey().equals("/{alias}/{path}") ? "/*" : path.getKey()));
            }
        }
        assertEquals(List.of(), undocumented, "routes without a description");
        assertEquals(ManagementOpenApi.registeredRoutes(on.proxyInstanceX.getManagementApp()), routes);
        assertTrue(spec.path("paths").path("/admin/databases").has("post"));
    }

    @Test
    @DisplayName("/swagger serves the Swagger UI and is not swallowed by the forwarding route")
    void swaggerUi() throws Exception {
        HttpResponse<String> response = get(on, ManagementOpenApi.UI_PATH);
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains(ManagementOpenApi.SPEC_PATH));
        // 转发路由照常工作：未知别名 404 JSON
        HttpResponse<String> forwarded = get(on, "/nosuchdb/status");
        assertEquals(404, forwarded.statusCode());
        assertTrue(forwarded.body().contains("does not exist"), forwarded.body());
    }
}
