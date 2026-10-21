package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.html.H1;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.Version;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * M0 冒烟页：只用来证明"Vaadin 25 + Spring Boot 4 + 生产构建 + 浏览器渲染"这条链路是通的。
 *
 * <p>M0 阶段**刻意不接任何服务端接口** —— 本项验证的目标是构建与渲染；
 * 服务端契约（{@code /capabilities} 等）在 M0 第 4 项"端到端冒烟"里一起验。</p>
 */
@Route("")
public class MainView extends VerticalLayout {

    public MainView() {
        setPadding(true);
        setSpacing(true);
        setSizeFull();

        H1 title = new H1("DbDesk");

        Paragraph subtitle = new Paragraph(
                "SlackerDB 控制台 —— M0 冒烟页（Vaadin 本机 Web UI，T1 独立进程）");

        Paragraph environment = new Paragraph(
                "Java " + System.getProperty("java.version")
                        + " · Vaadin Flow " + Version.getFullVersion()
                        + " · 渲染于 " + LocalDateTime.now()
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));

        Span counter = new Span("尚未点击");
        Button ping = new Button("验证交互", event ->
                counter.setText("交互正常（" + LocalDateTime.now()
                        .format(DateTimeFormatter.ofPattern("HH:mm:ss.SSS")) + "）"));

        add(title, subtitle, new H3("构建与运行时"), environment, ping, counter);
    }
}
