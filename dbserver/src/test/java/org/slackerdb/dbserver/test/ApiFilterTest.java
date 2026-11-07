package org.slackerdb.dbserver.test;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.server.DBInstance;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 数据服务 API 的 filter 端到端测试：GET/POST 入口、排序分页、缓存共享、
 * 函数、错误形态、非结果集语句忽略、${filter} 兼容规则。
 */
public class ApiFilterTest {

    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private static final String ROWS_SQL =
            "SELECT * FROM (VALUES (1, 'Alice', 100), (2, 'bob', 200), (3, 'Carol', 300)) "
                    + "AS t(id, name, amount)";

    static DBInstance dbInstance;
    static int apiPort;

    @BeforeAll
    static void initAll() throws Exception {
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPort(0);
        configuration.setPortX(0);
        configuration.setData("mem");
        configuration.setLog_level("INFO");
        configuration.setSqlHistory("OFF");
        configuration.setDataServiceHistory("OFF");
        configuration.setDataServiceSchema("");

        dbInstance = new DBInstance(configuration);
        dbInstance.start();
        apiPort = configuration.getPortX();
    }

    @AfterAll
    static void tearDownAll() {
        if (dbInstance != null) {
            dbInstance.stop();
        }
    }

    @Test
    void getFilterWithSortAndPaging() throws Exception {
        registerService("filterRows", "GET", ROWS_SQL, null);

        JSONObject response = parse(get("/api/1.0/filterRows", "id >= 2 ORDER BY amount DESC LIMIT 1"));
        assertEquals(0, response.getIntValue("retCode"), response.toString());
        JSONObject data = response.getJSONObject("data");
        assertEquals(1, data.getIntValue("affectedRows"));
        assertEquals(3, data.getIntValue("totalRows"));
        JSONArray dataset = data.getJSONArray("dataset");
        assertEquals(1, dataset.size());
        assertEquals(3, dataset.getJSONArray(0).getIntValue(0));

        // 不传 filter 时响应形态保持原样：没有 totalRows
        JSONObject unfiltered = parse(get("/api/1.0/filterRows", null));
        JSONObject unfilteredData = unfiltered.getJSONObject("data");
        assertEquals(3, unfilteredData.getJSONArray("dataset").size());
        assertFalse(unfilteredData.containsKey("totalRows"));
        assertFalse(unfiltered.getBooleanValue("cached"));
    }

    @Test
    void postFilterWithFunctions() throws Exception {
        registerService("filterPost", "POST", ROWS_SQL, null);

        JSONObject body = new JSONObject();
        body.put("filter", "lower(name) = 'alice' OR length(name) = 3 ORDER BY id");
        JSONObject response = parse(postJson("/api/1.0/filterPost", body.toJSONString()));
        assertEquals(0, response.getIntValue("retCode"), response.toString());
        JSONObject data = response.getJSONObject("data");
        JSONArray dataset = data.getJSONArray("dataset");
        assertEquals(2, dataset.size());
        assertEquals(1, dataset.getJSONArray(0).getIntValue(0));
        assertEquals(2, dataset.getJSONArray(1).getIntValue(0));
        assertEquals(3, data.getIntValue("totalRows"));

        JSONObject invalid = new JSONObject();
        invalid.put("filter", 123);
        JSONObject error = parse(postJson("/api/1.0/filterPost", invalid.toJSONString()));
        assertEquals(-1, error.getIntValue("retCode"));
        assertTrue(error.getString("retMsg").contains("must be a string"));
    }

    @Test
    void differentFiltersShareOneCachedSnapshot() throws Exception {
        registerService("filterCached", "GET", ROWS_SQL, "300 seconds");

        JSONObject first = parse(get("/api/1.0/filterCached", "id = 1"));
        assertEquals(0, first.getIntValue("retCode"), first.toString());
        assertFalse(first.getBooleanValue("cached"));
        assertEquals(1, first.getJSONObject("data").getJSONArray("dataset")
                .getJSONArray(0).getIntValue(0));

        JSONObject second = parse(get("/api/1.0/filterCached", "id = 2"));
        assertEquals(0, second.getIntValue("retCode"), second.toString());
        assertTrue(second.getBooleanValue("cached"),
                "second filter should reuse the cached unfiltered snapshot");
        JSONObject data = second.getJSONObject("data");
        assertEquals(2, data.getJSONArray("dataset").getJSONArray(0).getIntValue(0));
        assertEquals(3, data.getIntValue("totalRows"));
    }

    @Test
    void invalidFilterAndUnknownColumn() throws Exception {
        registerService("filterErrors", "GET", ROWS_SQL, null);

        JSONObject syntaxError = parse(get("/api/1.0/filterErrors", "id ="));
        assertEquals(-1, syntaxError.getIntValue("retCode"));
        assertTrue(syntaxError.getString("retMsg").startsWith("Invalid filter:"));

        JSONObject unknownColumn = parse(get("/api/1.0/filterErrors", "nope = 1"));
        assertEquals(-1, unknownColumn.getIntValue("retCode"));
        assertTrue(unknownColumn.getString("retMsg").contains("unknown column 'nope'"));

        JSONObject duplicate = parse(getRaw(
                "/api/1.0/filterErrors?filter=id%3D1&filter=id%3D2"));
        assertEquals(-1, duplicate.getIntValue("retCode"));
        assertTrue(duplicate.getString("retMsg").contains("more than once"));
    }

    @Test
    void nonResultSetStatementsIgnoreFilter() throws Exception {
        registerService("filterDdl", "GET",
                "CREATE OR REPLACE TEMPORARY TABLE filter_ignore_tmp(i INTEGER)", null);

        // 连语法非法的 filter 也必须被忽略：非结果集语句不解析 filter
        JSONObject withInvalidFilter = parse(get("/api/1.0/filterDdl",
                "this is not a valid filter !!!"));
        assertEquals(0, withInvalidFilter.getIntValue("retCode"), withInvalidFilter.toString());
        assertFalse(withInvalidFilter.containsKey("data"));
        assertFalse(withInvalidFilter.toString().contains("Invalid filter"));

        JSONObject withoutFilter = parse(get("/api/1.0/filterDdl", null));
        assertEquals(0, withoutFilter.getIntValue("retCode"));
    }

    @Test
    void filterPlaceholderKeepsSqlParameterBehavior() throws Exception {
        registerService("filterPlaceholder", "GET", "SELECT '${filter}' AS v", null);

        JSONObject response = parse(get("/api/1.0/filterPlaceholder", "hello"));
        assertEquals(0, response.getIntValue("retCode"), response.toString());
        JSONObject data = response.getJSONObject("data");
        assertEquals("hello", data.getJSONArray("dataset").getJSONArray(0).getString(0));
        assertFalse(data.containsKey("totalRows"));
    }

    @Test
    void orderByPlacesNullsLastByDefault() throws Exception {
        registerService("filterNulls", "GET",
                "SELECT * FROM (VALUES (1, 10), (2, NULL), (3, 30)) AS t(id, amount)", null);

        JSONObject response = parse(get("/api/1.0/filterNulls", "ORDER BY amount ASC"));
        assertEquals(0, response.getIntValue("retCode"), response.toString());
        JSONArray dataset = response.getJSONObject("data").getJSONArray("dataset");
        assertEquals(3, dataset.size());
        assertEquals(1, dataset.getJSONArray(0).getIntValue(0));
        assertEquals(3, dataset.getJSONArray(1).getIntValue(0));
        assertEquals(2, dataset.getJSONArray(2).getIntValue(0));
    }

    // ---------------------------------------------------------------- 工具

    private static void registerService(String name, String type, String sql, String snapshotLimit)
            throws Exception {
        JSONObject service = new JSONObject();
        service.put("serviceName", name);
        service.put("serviceVersion", "1.0");
        service.put("serviceType", type);
        service.put("sql", sql);
        if (snapshotLimit != null) {
            service.put("snapshotLimit", snapshotLimit);
        }
        JSONObject response = parse(postJson("/api/registerService", service.toJSONString()));
        assertEquals(0, response.getIntValue("retCode"), "register failed: " + response);
    }

    private static HttpResponse<String> get(String path, String filter) throws Exception {
        String url = "http://127.0.0.1:" + apiPort + path;
        if (filter != null) {
            url += "?filter=" + URLEncoder.encode(filter, StandardCharsets.UTF_8);
        }
        return getRaw(url);
    }

    private static HttpResponse<String> getRaw(String pathOrUrl) throws Exception {
        String url = pathOrUrl.startsWith("http")
                ? pathOrUrl
                : "http://127.0.0.1:" + apiPort + pathOrUrl;
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .GET()
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> postJson(String path, String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + apiPort + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static JSONObject parse(HttpResponse<String> response) {
        return JSONObject.parseObject(response.body());
    }
}
