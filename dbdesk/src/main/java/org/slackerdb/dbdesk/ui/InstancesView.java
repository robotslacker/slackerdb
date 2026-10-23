package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.Route;
import org.slackerdb.dbdesk.access.http.Capabilities;
import org.slackerdb.dbdesk.access.http.Health;
import org.slackerdb.dbdesk.access.http.ManagementClient;
import org.slackerdb.dbdesk.access.http.ManagementException;
import org.slackerdb.dbdesk.access.http.SessionInfo;

import java.util.List;

/**
 * M1 的第一个真实页面：实例面板（能力、健康、会话）。
 *
 * <p>它不是"又一个验证页"，而是**降级矩阵的活样板**：菜单/提示由
 * {@code /capabilities} 驱动，健康红点由 {@code /health} 驱动，会话列表来自 {@code /status}，
 * 终止走 {@code POST /sessions/{id}/kill}（带二次确认）。M2 的导航壳会把这几个块搬进正式布局。</p>
 *
 * <p>视图层只做展示与编排：所有 HTTP 调用都在 {@code access.http.ManagementClient}，
 * 这里连 {@code HttpClient} 的 import 都不该出现（ArchUnit 会检查）。</p>
 */
@Route(value = "m1-ops", layout = MainLayout.class)
public class InstancesView extends VerticalLayout {

    private static final String DEFAULT_MANAGEMENT_URL = "http://127.0.0.1:8409";

    private final TextField managementUrl = new TextField("管理口地址");
    private final Button connect = new Button("连接 / 刷新");
    private final com.vaadin.flow.component.checkbox.Checkbox autoRefresh =
            new com.vaadin.flow.component.checkbox.Checkbox("自动刷新（5 s）");
    private final Span capabilitySummary = new Span("未连接");
    private final Span healthStatus = new Span("—");
    private final Span menuHint = new Span("—");
    private final Span errorText = new Span();
    private final Grid<SessionInfo> sessionGrid = new Grid<>(SessionInfo.class, false);

    private transient ManagementClient client;
    private List<SessionInfo> sessions = List.of();

    public InstancesView() {
        setPadding(true);
        setSpacing(true);

        H2 title = new H2("实例面板（M1 能力探测 / 健康 / 会话）");

        managementUrl.setValue(defaultManagementUrl());
        managementUrl.setWidth("320px");
        managementUrl.setId("mgmt-url");

        connect.setId("connect-button");
        connect.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        connect.addClickListener(event -> refresh());

        autoRefresh.setId("auto-refresh");
        autoRefresh.addValueChangeListener(event -> applyPolling());

        capabilitySummary.setId("cap-summary");
        healthStatus.setId("health-status");
        menuHint.setId("menu-hint");
        errorText.setId("error-text");
        errorText.getStyle().set("color", "var(--lumo-error-text-color)");

        configureGrid();

        add(title,
                new HorizontalLayout(managementUrl, connect, autoRefresh),
                new HorizontalLayout(new Span("能力："), capabilitySummary),
                new HorizontalLayout(new Span("健康："), healthStatus),
                new HorizontalLayout(new Span("菜单："), menuHint),
                errorText,
                new H3("会话"),
                sessionGrid);
        setFlexGrow(1, sessionGrid);
    }

    private void configureGrid() {
        sessionGrid.setId("session-grid");
        sessionGrid.setWidthFull();
        sessionGrid.setHeight("320px");
        sessionGrid.addColumn(SessionInfo::id).setHeader("id").setAutoWidth(true);
        sessionGrid.addColumn(session -> session.fromConsole()
                        ? nullToDash(session.applicationName()) + "（本机控制台）"
                        : nullToDash(session.applicationName()))
                .setHeader("来源").setAutoWidth(true);
        sessionGrid.addColumn(SessionInfo::database).setHeader("库").setAutoWidth(true);
        sessionGrid.addColumn(SessionInfo::clientIp).setHeader("客户端").setAutoWidth(true);
        sessionGrid.addColumn(SessionInfo::connectedTime).setHeader("连接时间").setAutoWidth(true);
        sessionGrid.addColumn(session -> session.busy() ? "执行中" : "空闲").setHeader("状态").setAutoWidth(true);
        sessionGrid.addComponentColumn(this::killButton).setHeader("").setAutoWidth(true);
    }

    private Button killButton(SessionInfo session) {
        Button kill = new Button("终止");
        kill.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        kill.addClickListener(event -> confirmKill(session));
        return kill;
    }

    private void confirmKill(SessionInfo session) {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader("终止会话 " + session.id() + "？");
        dialog.setText((session.fromConsole() ? "**这是本控制台自己的会话**，" : "")
                + "来源：" + nullToDash(session.applicationName())
                + "，客户端：" + nullToDash(session.clientIp())
                + (session.busy() ? "；它正在执行：" + session.executingSql() : ""));
        dialog.setCancelable(true);
        dialog.setConfirmText("终止");
        dialog.setConfirmButtonTheme("error primary");
        dialog.addConfirmListener(event -> kill(session, dialog));
        dialog.open();
    }

    private void kill(SessionInfo session, ConfirmDialog dialog) {
        try {
            boolean killed = client().killSession(session.id());
            dialog.close();
            // 先刷新再写提示：refresh() 开头会清空 errorText，顺序反了提示会被自己抹掉（实测踩到）
            refresh();
            String message = killed ? "已终止会话 " + session.id() : "服务端说没杀成：" + session.id();
            errorText.setText(message);

            // 服务端把会话从 /status 摘掉有延迟（实测 0.5~2 s 不等），轮询到它真的消失再刷新一次
            refreshAfterKill(session.id(), message);
        } catch (ManagementException e) {
            dialog.close();
            errorText.setText("终止失败：" + e.getMessage());
        }
    }

    /** 后台轮询：等被杀的会话从 /status 消失后，回 UI 线程刷一次表并把提示写回去。 */
    private void refreshAfterKill(long sessionId, String message) {
        com.vaadin.flow.component.UI ui = getUI().orElse(null);
        java.util.concurrent.CompletableFuture.runAsync(() -> {
            for (int attempt = 0; attempt < 15; attempt++) {
                try {
                    Thread.sleep(300);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                boolean gone;
                try {
                    gone = client().sessions().stream().noneMatch(session -> session.id() == sessionId);
                } catch (Exception e) {
                    gone = true; // 查不到也算没了，别让提示卡在"刚杀掉"状态
                }
                if (gone) {
                    break;
                }
            }
            if (ui != null) {
                ui.access(() -> {
                    refresh();
                    errorText.setText(message);
                });
            }
        });
    }

    private void refresh() {
        closeClient();
        errorText.setText("");
        try {
            ManagementClient management = client();
            Capabilities capabilities = management.capabilities();
            Health health = management.health();
            sessions = management.sessions();

            capabilitySummary.setText(String.format("apiVersion=%d · %s %s · %s · pg=%d/mgmt=%d",
                    capabilities.apiVersion(),
                    nullToDash(capabilities.serverName()),
                    nullToDash(capabilities.serverVersion()),
                    nullToDash(capabilities.accessMode()),
                    capabilities.pgPort(),
                    capabilities.managementPort()));

            healthStatus.setText(health.up()
                    ? "UP（数据库 " + health.database() + "，管理口 " + health.management() + "）"
                    : health.status() + "（数据库 " + health.database() + "）");
            healthStatus.getStyle().set("color", health.up() ? "var(--lumo-success-text-color)"
                    : "var(--lumo-error-text-color)");

            // 降级矩阵：服务端声明没有 ETL 插件，菜单就不渲染（这里用一句话代替真实菜单）
            menuHint.setText(capabilities.hasEtl()
                    ? "ETL 调度：显示"
                    : "ETL 调度：隐藏（服务端 plugins[].contributes.etl=false）");

            sessionGrid.setItems(sessions);
        } catch (ManagementException e) {
            capabilitySummary.setText("不可用");
            healthStatus.setText(e.transportFailure() ? "连不上" : "错误");
            menuHint.setText("—");
            sessionGrid.setItems(List.of());
            errorText.setText(e.getMessage());
        }
    }

    private ManagementClient client() {
        if (client == null) {
            client = new ManagementClient(managementUrl.getValue());
        }
        return client;
    }

    private void closeClient() {
        if (client != null) {
            client.close();
            client = null;
        }
    }

    /** 默认管理口：优先用连接配置里第一条的 managementUrl。 */
    private static String defaultManagementUrl() {
        return org.slackerdb.dbdesk.access.ConnectionStore.defaultStore().load().stream()
                .map(org.slackerdb.dbdesk.access.ConnectionProfile::managementUrl)
                .filter(url -> url != null && !url.isBlank())
                .findFirst()
                .orElse(DEFAULT_MANAGEMENT_URL);
    }

    /** 勾选"自动刷新"就开 5 s 轮询；取消就关掉（页面 detach 时也会关）。 */
    private void applyPolling() {
        getUI().ifPresent(ui -> {
            if (autoRefresh.getValue()) {
                ui.setPollInterval(5_000);
                ui.addPollListener(event -> refresh());
            } else {
                ui.setPollInterval(-1);
            }
        });
    }

    @Override
    protected void onDetach(com.vaadin.flow.component.DetachEvent detachEvent) {
        getUI().ifPresent(ui -> ui.setPollInterval(-1));
        super.onDetach(detachEvent);
        closeClient();
    }

    private static String nullToDash(String value) {
        return value == null || value.isBlank() ? "—" : value;
    }

    /** 测试与排错用：当前列表里的会话数。 */
    public int sessionCount() {
        return sessions.size();
    }
}
