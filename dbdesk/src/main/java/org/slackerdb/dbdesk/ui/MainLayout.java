package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.applayout.AppLayout;
import com.vaadin.flow.component.html.H1;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.FlexComponent.Alignment;
import com.vaadin.flow.component.sidenav.SideNav;
import com.vaadin.flow.component.sidenav.SideNavItem;
import org.slackerdb.dbdesk.access.ConnectionProfile;
import org.slackerdb.dbdesk.access.ConnectionStore;
import org.slackerdb.dbdesk.access.http.Capabilities;
import org.slackerdb.dbdesk.access.http.Health;
import org.slackerdb.dbdesk.access.http.ManagementClient;

import java.util.List;

/**
 * 应用壳：左侧导航 + 顶栏状态。
 *
 * <p><b>菜单由服务端能力驱动</b>（降级矩阵的落地）：启动/进入时读一次 {@code /capabilities}，
 * 只渲染服务端声明为 true 的入口 —— 例如没有插件贡献 {@code etl} 就**不出现**「ETL 调度」，
 * 而不是让用户点进去看到"该功能不可用"。</p>
 *
 * <p><b>健康轮询</b>：顶栏红绿点来自 {@code /health}（便宜端点）。用 Vaadin 的
 * {@code setPollInterval} + {@code PollEvent} 做 5 s 轮询 —— 比自建线程简单，也不会在 detach 后泄漏。</p>
 */
public class MainLayout extends AppLayout {

    private final SideNav nav = new SideNav();
    private final Span healthBadge = new Span("—");
    private final Span capabilityHint = new Span();
    private final ConnectionStore store = ConnectionStore.defaultStore();

    private ManagementClient client;
    private boolean etlDeclared;
    private boolean dataServiceDeclared;
    private boolean mcpDeclared;
    private boolean aiChatDeclared;

    public MainLayout() {
        setPrimarySection(Section.DRAWER);

        H1 brand = new H1("DbDesk");
        brand.getStyle().set("font-size", "var(--lumo-font-size-l)").set("margin", "0");
        addToDrawer(brand, nav);

        healthBadge.setId("health-badge");
        capabilityHint.setId("capability-hint");
        capabilityHint.getStyle().set("font-size", "var(--lumo-font-size-s)")
                .set("color", "var(--lumo-secondary-text-color)");
        HorizontalLayout status = new HorizontalLayout(healthBadge, capabilityHint);
        status.setDefaultVerticalComponentAlignment(Alignment.CENTER);
        addToNavbar(status);

        nav.setId("main-nav");
        buildNav();
    }

    /** 静态入口先建好；服务端声明的能力入口等能力回来再补。 */
    private void buildNav() {
        nav.removeAll();
        nav.addItem(new SideNavItem("SQL 控制台", SqlWorkbenchView.class, VaadinIcon.CODE.create()));
        nav.addItem(new SideNavItem("实例与状态", InstancesView.class, VaadinIcon.DASHBOARD.create()));
        nav.addItem(new SideNavItem("备份", BackupsView.class, VaadinIcon.DOWNLOAD.create()));
        nav.addItem(new SideNavItem("日志", LogsView.class, VaadinIcon.FILE_TEXT.create()));
        if (dataServiceDeclared) {
            nav.addItem(new SideNavItem("数据服务", DataServicesView.class, VaadinIcon.CLOUD.create()));
        }
        if (mcpDeclared) {
            nav.addItem(new SideNavItem("MCP", McpView.class, VaadinIcon.PLUG.create()));
        }
        if (aiChatDeclared) {
            nav.addItem(new SideNavItem("AI 助手", AiChatView.class, VaadinIcon.COMMENT.create()));
        }
        nav.addItem(new SideNavItem("连接配置", ConnectionsView.class, VaadinIcon.CONNECT.create()));
        nav.addItem(new SideNavItem("数据导入", ImportView.class, VaadinIcon.UPLOAD.create()));
        nav.addItem(new SideNavItem("数据集", DatasetsView.class, VaadinIcon.TABLE.create()));
        nav.addItem(new SideNavItem("图表", ChartsView.class, VaadinIcon.CHART.create()));
        nav.addItem(new SideNavItem("仪表板", DashboardsView.class, VaadinIcon.GRID.create()));
        nav.addItem(new SideNavItem("数据门户", PortalsView.class, VaadinIcon.SHARE.create()));
        nav.addItem(new SideNavItem("门户访问日志", PortalAccessView.class, VaadinIcon.EYE.create()));
        nav.addItem(new SideNavItem("定义存储", DefinitionsView.class, VaadinIcon.CLOUD.create()));
        if (etlDeclared) {
            nav.addItem(new SideNavItem("ETL 调度", SchedulerView.class, VaadinIcon.CALENDAR.create()));
        }
    }

    @Override
    protected void onAttach(com.vaadin.flow.component.AttachEvent attachEvent) {
        super.onAttach(attachEvent);
        refreshCapabilities();
        UI ui = getUI().orElse(null);
        if (ui != null) {
            ui.setPollInterval(5_000);
            ui.addPollListener(event -> refreshHealth());
        }
    }

    @Override
    protected void onDetach(com.vaadin.flow.component.DetachEvent detachEvent) {
        UI ui = getUI().orElse(null);
        if (ui != null) {
            ui.setPollInterval(-1);
        }
        closeClient();
        super.onDetach(detachEvent);
    }

    /** 读一次能力：决定 ETL 入口与顶栏提示。 */
    private void refreshCapabilities() {
        ConnectionProfile profile = firstProfile();
        if (profile == null || profile.managementUrl().isBlank()) {
            capabilityHint.setText("未配置管理口，能力/健康不可用");
            healthBadge.setText("—");
            return;
        }
        try {
            Capabilities capabilities = client(profile).capabilities();
            Capabilities.Features features = capabilities.features();
            boolean changed = etlDeclared != capabilities.hasEtl()
                    || dataServiceDeclared != features.dataService()
                    || mcpDeclared != features.mcp()
                    || aiChatDeclared != features.aiChat();
            etlDeclared = capabilities.hasEtl();
            dataServiceDeclared = features.dataService();
            mcpDeclared = features.mcp();
            aiChatDeclared = features.aiChat();
            if (changed) {
                buildNav();
            }
            capabilityHint.setText(String.format("apiVersion=%d · %s · ETL:%s · AI:%s · 插件:%s",
                    capabilities.apiVersion(),
                    capabilities.accessMode(),
                    capabilities.hasEtl() ? "显示" : "隐藏",
                    features.aiChat() ? "显示" : "隐藏",
                    capabilities.plugins().isEmpty() ? "无" : capabilities.plugins().size() + " 个"));
            refreshHealth();
        } catch (Exception e) {
            capabilityHint.setText("能力探测失败：" + e.getMessage());
            healthBadge.setText("?");
            healthBadge.getStyle().set("color", "var(--lumo-error-text-color)");
        }
    }

    private void refreshHealth() {
        ConnectionProfile profile = firstProfile();
        if (profile == null || profile.managementUrl().isBlank()) {
            return;
        }
        try {
            Health health = client(profile).health();
            healthBadge.setText(health.up() ? "● UP" : "● " + health.status());
            healthBadge.getStyle().set("color", health.up()
                    ? "var(--lumo-success-text-color)" : "var(--lumo-error-text-color)");
        } catch (Exception e) {
            healthBadge.setText("● 不可达");
            healthBadge.getStyle().set("color", "var(--lumo-error-text-color)");
        }
    }

    private ConnectionProfile firstProfile() {
        List<ConnectionProfile> profiles = store.load();
        return profiles.isEmpty() ? null : profiles.get(0);
    }

    private ManagementClient client(ConnectionProfile profile) {
        if (client == null) {
            client = new ManagementClient(profile.managementUrl(), java.time.Duration.ofSeconds(3));
        }
        return client;
    }

    private void closeClient() {
        if (client != null) {
            client.close();
            client = null;
        }
    }

    /** 测试用。 */
    public boolean etlDeclared() {
        return etlDeclared;
    }
}
