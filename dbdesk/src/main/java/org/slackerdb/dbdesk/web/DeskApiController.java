package org.slackerdb.dbdesk.web;

import jakarta.servlet.http.HttpServletRequest;
import org.slackerdb.dbdesk.access.dashboard.Dashboard;
import org.slackerdb.dbdesk.access.dashboard.DashboardStore;
import org.slackerdb.dbdesk.access.data.ApiForwarder;
import org.slackerdb.dbdesk.access.data.DataEndpoints;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Optional;

/**
 * dbDesk 自己的 REST 接口：与 Vaadin servlet 共存，不依赖 Vaadin 会话，不做鉴权（内部工具）。
 *
 * <ul>
 *   <li>{@code GET /desk/ping}：存活检查；</li>
 *   <li>{@code GET|POST /desk/data/{dashboardId}/{version}/{name}}：仪表板组件取数。按仪表板定义里的
 *       {@code endpoint} 转发到 dbserver 的 {@code /api/{version}/{name}}；endpoint 为空时用默认端点。
 *       仪表板不存在返回 404。</li>
 *   <li>{@code GET|POST /desk/data/{version}/{name}}：<b>临时</b>，只给 S0 原型页（{@code /s0-designer}）用，
 *       转发到默认端点；D3 设计器替换原型页时删除。</li>
 * </ul>
 *
 * <p>默认端点：{@code dbdesk.data.endpoint}，其次 {@code dbdesk.management.url}，最后 {@code http://127.0.0.1:8080}。</p>
 */
@RestController
@RequestMapping("/desk")
public class DeskApiController {

    private final ApiForwarder forwarder = new ApiForwarder(Duration.ofSeconds(120));
    private final DashboardStore dashboards = DashboardStore.defaultStore();

    /** 默认端点写进 {@link DataEndpoints}：设计器（服务列表、试取数）与代理用同一个值。 */
    public DeskApiController(@Value("${dbdesk.data.endpoint:${dbdesk.management.url:}}") String defaultEndpoint) {
        DataEndpoints.configure(defaultEndpoint);
    }

    @GetMapping(value = "/ping", produces = MediaType.TEXT_PLAIN_VALUE)
    public String ping() {
        return "ok";
    }

    @GetMapping("/data/{dashboardId}/{version}/{name}")
    public ResponseEntity<byte[]> get(@PathVariable("dashboardId") String dashboardId,
                                      @PathVariable("version") String version, @PathVariable("name") String name,
                                      HttpServletRequest request) {
        return forDashboard(dashboardId, "GET", version, name, request.getQueryString(), null);
    }

    @PostMapping("/data/{dashboardId}/{version}/{name}")
    public ResponseEntity<byte[]> post(@PathVariable("dashboardId") String dashboardId,
                                       @PathVariable("version") String version, @PathVariable("name") String name,
                                       @RequestBody(required = false) byte[] body, HttpServletRequest request) {
        return forDashboard(dashboardId, "POST", version, name, request.getQueryString(), body);
    }

    /** 临时：S0 原型页用，D3 删除。 */
    @GetMapping("/data/{version}/{name}")
    public ResponseEntity<byte[]> getDefault(@PathVariable("version") String version, @PathVariable("name") String name,
                                             HttpServletRequest request) {
        return forward(DataEndpoints.defaultEndpoint(), "GET", version, name, request.getQueryString(), null);
    }

    /** 端点解析：仪表板定义优先，空则默认端点。 */
    String endpointOf(Dashboard dashboard) {
        return DataEndpoints.resolve(dashboard.endpoint());
    }

    private ResponseEntity<byte[]> forDashboard(String dashboardId, String method, String version, String name,
                                                String query, byte[] body) {
        Optional<Dashboard> dashboard;
        try {
            dashboard = dashboards.find(dashboardId);
        } catch (RuntimeException e) {
            return error(502, "definitions: " + e.getMessage());
        }
        if (dashboard.isEmpty()) {
            return error(404, "dashboard not found: " + dashboardId);
        }
        return forward(endpointOf(dashboard.get()), method, version, name, query, body);
    }

    private ResponseEntity<byte[]> forward(String endpoint, String method, String version, String name,
                                           String query, byte[] body) {
        try {
            ApiForwarder.Response response = forwarder.forward(endpoint, method, version, name, query, body);
            return ResponseEntity.status(response.status())
                    .contentType(MediaType.parseMediaType(response.contentType()))
                    .body(response.body());
        } catch (IOException | IllegalArgumentException e) {
            return error(502, e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return error(503, "interrupted");
        }
    }

    private static ResponseEntity<byte[]> error(int status, String message) {
        String safe = message == null ? "" : message.replace("\\", "\\\\").replace("\"", "\\\"");
        String json = "{\"retCode\":-1,\"retMsg\":\"proxy: " + safe + "\"}";
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(json.getBytes(StandardCharsets.UTF_8));
    }
}
