package org.slackerdb.plugins.mysqlconnector;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.Map;
import com.alibaba.fastjson2.JSON;

/**
 * DuckdbMysqlConnector 插件测试工具
 *
 * 演示如何使用 DuckdbMysqlConnector 插件的 HTTP API
 * 插件提供以下端点：
 * 1. GET  /plugin/syncer/status - 查看所有同步配置状态
 * 2. GET  /plugin/syncer/{rule_name}/status - 查看指定配置状态
 * 3. POST /plugin/syncer/create - 创建新的同步配置
 * 4. POST /plugin/syncer/{rule_name}/delete - 删除指定同步配置
 * 5. POST /plugin/syncer/{rule_name}/set - 更新同步配置
 * 6. POST /plugin/syncer/start - 启动所有 auto=true 的配置
 * 7. POST /plugin/syncer/{rule_name}/start - 启动指定配置
 * 8. POST /plugin/syncer/stop - 停止所有运行中的配置
 * 9. POST /plugin/syncer/{rule_name}/stop - 停止指定配置
 *
 * 注意：现在可以通过 API 直接创建、删除、更新配置，无需直接操作数据库
 */
public class EngineTester {
    private static final String BASE_URL = "http://localhost:8080";
    private static final HttpClient client = HttpClient.newHttpClient();

    public static void main(String[] args) {
        try {
            System.out.println("=== DuckdbMysqlConnector 插件测试 ===\n");

            // 测试 1: 查看所有同步配置状态
            System.out.println("1. 测试：查看所有同步配置状态");
            testGetAllStatus();

            // 测试 2: 查看指定配置状态（示例配置名）
            System.out.println("\n2. 测试：查看指定同步配置状态");
            testGetSpecificStatus("mysql_sync_1");

            // 测试 3: 创建新的同步配置
            System.out.println("\n3. 测试：创建新的同步配置");
            testCreateConfig();

            // 测试 4: 更新同步配置
            System.out.println("\n4. 测试：更新同步配置");
            testUpdateConfig("test_sync_config");

            // 测试 5: 删除同步配置
            System.out.println("\n5. 测试：删除同步配置");
            testDeleteConfig("test_sync_config");

            // 测试 6: 启动所有 auto=true 的配置
            System.out.println("\n6. 测试：启动所有 auto=true 的配置");
            testStartAllAutoConfigs();

            // 测试 7: 启动指定配置
            System.out.println("\n7. 测试：启动指定配置");
            testStartSpecificConfig("mysql_sync_1");

            // 测试 8: 停止指定配置
            System.out.println("\n8. 测试：停止指定配置");
            testStopSpecificConfig("mysql_sync_1");

            // 测试 9: 停止所有配置
            System.out.println("\n9. 测试：停止所有配置");
            testStopAllConfigs();

            // 显示配置示例
            printConfigExample();

            System.out.println("\n=== 测试完成 ===");

        } catch (Exception e) {
            System.err.println("测试过程中发生错误: " + e.getMessage());
            e.printStackTrace();
        }
    }

    /**
     * 测试：查看所有同步配置状态
     * 端点：GET /plugin/syncer/status
     */
    private static void testGetAllStatus() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/plugin/syncer/status"))
                .header("Content-Type", "application/json")
                .GET()
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        System.out.println("   URL: " + request.uri());
        System.out.println("   状态码: " + response.statusCode());
        System.out.println("   响应: " + response.body());

        // 解析响应
        if (response.statusCode() == 200) {
            Map<String, Object> result = JSON.parseObject(response.body());
            Integer retCode = (Integer) result.get("retCode");
            if (retCode != null && retCode == 0) {
                System.out.println("   结果: 成功获取配置列表");
            } else {
                System.out.println("   结果: 获取配置列表失败 - " + result.get("retMsg"));
            }
        }
    }

    /**
     * 测试：查看指定配置状态
     * 端点：GET /plugin/syncer/{rule_name}/status
     */
    private static void testGetSpecificStatus(String ruleName) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/plugin/syncer/" + ruleName + "/status"))
                .header("Content-Type", "application/json")
                .GET()
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        System.out.println("   URL: " + request.uri());
        System.out.println("   状态码: " + response.statusCode());
        System.out.println("   响应: " + response.body());

        // 解析响应
        if (response.statusCode() == 200) {
            Map<String, Object> result = JSON.parseObject(response.body());
            Integer retCode = (Integer) result.get("retCode");
            if (retCode != null && retCode == 0) {
                System.out.println("   结果: 成功获取配置 '" + ruleName + "' 的状态");
            } else {
                System.out.println("   结果: 获取配置状态失败 - " + result.get("retMsg"));
            }
        } else if (response.statusCode() == 404) {
            System.out.println("   结果: 配置 '" + ruleName + "' 不存在");
        }
    }

    /**
     * 测试：启动所有 auto=true 的配置
     * 端点：POST /plugin/syncer/start
     *
     * 注意：此操作只会启动状态为 'CREATED' 或 'STOPPED' 且 auto=true 的配置
     */
    private static void testStartAllAutoConfigs() throws Exception {
        // 注意：此端点不需要请求体
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/plugin/syncer/start"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        System.out.println("   URL: " + request.uri());
        System.out.println("   状态码: " + response.statusCode());
        System.out.println("   响应: " + response.body());

        // 解析响应
        if (response.statusCode() == 200) {
            Map<String, Object> result = JSON.parseObject(response.body());
            Integer retCode = (Integer) result.get("retCode");
            if (retCode != null && retCode == 0) {
                System.out.println("   结果: 成功启动所有 auto=true 的配置");
            } else {
                System.out.println("   结果: 启动失败 - " + result.get("retMsg"));
            }
        }
    }

    /**
     * 测试：启动指定配置
     * 端点：POST /plugin/syncer/{rule_name}/start
     *
     * 注意：配置必须在 sysaux.syncer_offsets 表中存在且 auto=true
     */
    private static void testStartSpecificConfig(String ruleName) throws Exception {
        // 注意：此端点不需要请求体
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/plugin/syncer/" + ruleName + "/start"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        System.out.println("   URL: " + request.uri());
        System.out.println("   状态码: " + response.statusCode());
        System.out.println("   响应: " + response.body());

        // 解析响应
        if (response.statusCode() == 200) {
            Map<String, Object> result = JSON.parseObject(response.body());
            Integer retCode = (Integer) result.get("retCode");
            if (retCode != null && retCode == 0) {
                System.out.println("   结果: 成功启动配置 '" + ruleName + "'");
            } else {
                System.out.println("   结果: 启动失败 - " + result.get("retMsg"));
            }
        }
    }

    /**
     * 测试：停止指定配置
     * 端点：POST /plugin/syncer/{rule_name}/stop
     */
    private static void testStopSpecificConfig(String ruleName) throws Exception {
        // 注意：此端点不需要请求体
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/plugin/syncer/" + ruleName + "/stop"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        System.out.println("   URL: " + request.uri());
        System.out.println("   状态码: " + response.statusCode());
        System.out.println("   响应: " + response.body());

        // 解析响应
        if (response.statusCode() == 200) {
            // 新版本返回简单JSON消息
            String body = response.body();
            if (body.contains("message")) {
                System.out.println("   结果: " + JSON.parseObject(body).get("message"));
            } else {
                System.out.println("   结果: 停止请求已发送");
            }
        } else if (response.statusCode() == 500) {
            Map<String, Object> result = JSON.parseObject(response.body());
            System.out.println("   结果: 停止失败 - " + result.get("error"));
        }
    }

    /**
     * 测试：创建新的同步配置
     * 端点：POST /plugin/syncer/create
     */
    private static void testCreateConfig() throws Exception {
        // 准备配置数据
        Map<String, Object> config = new HashMap<>();
        config.put("syncer_type", "MYSQL");
        config.put("rule_name", "test_sync_config");
        config.put("rule_source", "{\"hostname\":\"localhost\",\"port\":\"3306\",\"user\":\"root\",\"password\":\"123456\",\"serverId\":\"1001\",\"database\":\"test_db\",\"topic.prefix\":\"test_sync_config\"}");
        config.put("rule_pattern", "");
        config.put("auto", true);

        String jsonBody = JSON.toJSONString(config);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/plugin/syncer/create"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        System.out.println("   URL: " + request.uri());
        System.out.println("   状态码: " + response.statusCode());
        System.out.println("   响应: " + response.body());

        // 解析响应
        if (response.statusCode() == 200) {
            Map<String, Object> result = JSON.parseObject(response.body());
            Integer retCode = (Integer) result.get("retCode");
            if (retCode != null && retCode == 0) {
                System.out.println("   结果: 成功创建测试配置");
            } else {
                System.out.println("   结果: 创建失败 - " + result.get("retMsg"));
            }
        }
    }

    /**
     * 测试：更新同步配置
     * 端点：POST /plugin/syncer/{rule_name}/set
     */
    private static void testUpdateConfig(String ruleName) throws Exception {
        // 准备更新数据（只更新部分字段）
        Map<String, Object> updates = new HashMap<>();
        updates.put("auto", false);
        updates.put("rule_pattern", "updated_pattern");

        String jsonBody = JSON.toJSONString(updates);

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/plugin/syncer/" + ruleName + "/set"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        System.out.println("   URL: " + request.uri());
        System.out.println("   状态码: " + response.statusCode());
        System.out.println("   响应: " + response.body());

        // 解析响应
        if (response.statusCode() == 200) {
            Map<String, Object> result = JSON.parseObject(response.body());
            Integer retCode = (Integer) result.get("retCode");
            if (retCode != null && retCode == 0) {
                System.out.println("   结果: 成功更新配置 '" + ruleName + "'");
            } else {
                System.out.println("   结果: 更新失败 - " + result.get("retMsg"));
            }
        }
    }

    /**
     * 测试：删除同步配置
     * 端点：POST /plugin/syncer/{rule_name}/delete
     */
    private static void testDeleteConfig(String ruleName) throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/plugin/syncer/" + ruleName + "/delete"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        System.out.println("   URL: " + request.uri());
        System.out.println("   状态码: " + response.statusCode());
        System.out.println("   响应: " + response.body());

        // 解析响应
        if (response.statusCode() == 200) {
            Map<String, Object> result = JSON.parseObject(response.body());
            Integer retCode = (Integer) result.get("retCode");
            if (retCode != null && retCode == 0) {
                System.out.println("   结果: 成功删除配置 '" + ruleName + "'");
            } else {
                System.out.println("   结果: 删除失败 - " + result.get("retMsg"));
            }
        }
    }

    /**
     * 测试：停止所有配置
     * 端点：POST /plugin/syncer/stop
     */
    private static void testStopAllConfigs() throws Exception {
        // 注意：此端点不需要请求体
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(BASE_URL + "/plugin/syncer/stop"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        System.out.println("   URL: " + request.uri());
        System.out.println("   状态码: " + response.statusCode());
        System.out.println("   响应: " + response.body());

        // 解析响应
        if (response.statusCode() == 200) {
            // 新版本返回简单JSON消息
            String body = response.body();
            if (body.contains("message")) {
                System.out.println("   结果: " + JSON.parseObject(body).get("message"));
            } else {
                System.out.println("   结果: 停止所有配置请求已发送");
            }
        }
    }

    /**
     * 示例：如何创建同步配置
     *
     * 现在可以通过 API 创建配置，也可以直接操作数据库：
     *
     * 1. 使用 API (推荐):
     *    POST /plugin/syncer/create
     *    Body: {
     *      "syncer_type": "MYSQL",
     *      "rule_name": "mysql_sync_1",
     *      "rule_source": "{\"hostname\":\"localhost\",\"port\":\"3306\",\"user\":\"root\",\"password\":\"123456\",\"serverId\":\"1001\",\"database\":\"test_db\",\"topic.prefix\":\"mysql_sync_1\"}",
     *      "rule_pattern": "",
     *      "auto": true
     *    }
     *
     * 2. 直接操作数据库 (旧方式):
     *    INSERT INTO sysaux.syncer_offsets
     *      (syncer_type, rule_name, rule_source, rule_pattern, auto, offset_data, status, create_time, update_time)
     *    VALUES
     *      (
     *        'MYSQL',
     *        'mysql_sync_1',
     *        '{"hostname":"localhost","port":"3306","user":"root","password":"123456","serverId":"1001","database":"test_db","topic.prefix":"mysql_sync_1"}',
     *        '',  -- rule_pattern (可选)
     *        true, -- auto (是否自动启动)
     *        NULL, -- offset_data (初始为空)
     *        'CREATED',
     *        CURRENT_TIMESTAMP,
     *        CURRENT_TIMESTAMP
     *      );
     *
     * rule_source 字段是 JSON 格式，包含 MySQL 连接信息
     */
    private static void printConfigExample() {
        System.out.println("\n=== 同步配置示例 ===");
        System.out.println("需要在 sysaux.syncer_offsets 表中创建配置，示例SQL：");
        System.out.println();
        System.out.println("INSERT INTO sysaux.syncer_offsets ");
        System.out.println("  (syncer_type, rule_name, rule_source, rule_pattern, auto, offset_data, status, create_time, update_time)");
        System.out.println("VALUES ");
        System.out.println("  (");
        System.out.println("    'MYSQL',");
        System.out.println("    'mysql_sync_1',");
        System.out.println("    '{\"hostname\":\"localhost\",\"port\":\"3306\",\"user\":\"root\",\"password\":\"123456\",\"serverId\":\"1001\",\"database\":\"test_db\",\"topic.prefix\":\"mysql_sync_1\"}',");
        System.out.println("    '',");
        System.out.println("    true,");
        System.out.println("    NULL,");
        System.out.println("    'CREATED',");
        System.out.println("    CURRENT_TIMESTAMP,");
        System.out.println("    CURRENT_TIMESTAMP");
        System.out.println("  );");
    }
}
