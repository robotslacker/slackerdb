package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.html.H1;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.Version;
import org.slackerdb.dbdesk.access.http.Capabilities;
import org.slackerdb.dbdesk.access.http.Health;
import org.slackerdb.dbdesk.access.http.ManagementClient;

/**
 * 起始页：实例健康、能力摘要与常用入口。
 */
@Route(value = "", layout = MainLayout.class)
public class MainView extends VerticalLayout {

    private final Span health = new Span("—");
    private final Span capabilities = new Span("—");
    private final Span hint = new Span();

    public MainView() {
        setPadding(true);
        setSpacing(true);
        setSizeFull();

        H1 title = new H1("DbDesk");
        Paragraph subtitle = new Paragraph("SlackerDB 控制台");
        health.setId("home-health");
        capabilities.setId("home-capabilities");
        hint.setId("home-hint");

        Button console = new Button("SQL 控制台", event -> getUI().ifPresent(ui -> ui.navigate("sql")));
        Button instances = new Button("实例与状态", event -> getUI().ifPresent(ui -> ui.navigate("instances")));
        Button backups = new Button("备份", event -> getUI().ifPresent(ui -> ui.navigate("backups")));
        Button logs = new Button("日志", event -> getUI().ifPresent(ui -> ui.navigate("logs")));

        add(title, subtitle,
                new HorizontalLayout(new Span("健康："), health),
                new HorizontalLayout(new Span("能力："), capabilities),
                hint,
                new H3("常用入口"),
                new HorizontalLayout(console, instances, backups, logs),
                new Paragraph("Vaadin Flow " + Version.getFullVersion()));

        refresh();
    }

    private void refresh() {
        try (ManagementClient client = new ManagementClient(ManagementUrls.current(), java.time.Duration.ofSeconds(3))) {
            Health status = client.health();
            Capabilities caps = client.capabilities();
            health.setText(status.up() ? "UP" : status.status());
            health.getStyle().set("color", status.up()
                    ? "var(--lumo-success-text-color)" : "var(--lumo-error-text-color)");
            capabilities.setText(String.format("%s %s · %s · pg=%d/mgmt=%d · AI:%s",
                    nullToDash(caps.serverName()),
                    nullToDash(caps.serverVersion()),
                    nullToDash(caps.accessMode()),
                    caps.pgPort(),
                    caps.managementPort(),
                    caps.features().aiChat() ? "开" : "关"));
            hint.setText("管理口：" + ManagementUrls.current());
        } catch (Exception e) {
            health.setText("不可达");
            capabilities.setText("—");
            hint.setText("管理口不可达：" + e.getMessage());
        }
    }

    private static String nullToDash(String value) {
        return value == null || value.isBlank() ? "—" : value;
    }
}
