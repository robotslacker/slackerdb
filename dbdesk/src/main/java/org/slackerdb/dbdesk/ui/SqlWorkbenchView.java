package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.Route;

/**
 * M1 的 SQL 工作台壳：连接栏 + 一个查询面板（编辑器 / 执行 / 取消 / 结果网格）。
 *
 * <p>它把已经验证过的三块拼起来：{@code jsbridge.SqlEditor}（CodeMirror 6）、
 * {@code access.sql.JdbcSqlExecutor}（多语句 + 取消 + 超时 + application_name 打标）、
 * Vaadin Grid（懒加载能力已在 M0-V2 验证，这里先做整页渲染，翻页留给 P1 的分页结果集）。</p>
 *
 * <p>多标签/多连接是下一步：{@link QueryPanel} 已经是可以直接丢进 {@code Tabs} 的整体，
 * 这里刻意不把连接状态做进静态字段，免得后面拆标签时再返工。</p>
 *
 * <p><b>为什么要 {@code @Push}</b>：查询在后台线程跑、结果用 {@code ui.access(...)} 回填。
 * 没有服务端推送时，回填只会停在"待发送"，要等**用户下一次操作**才带回浏览器 ——
 * 现象是"点了执行，状态永远停在『执行中…』"（本轮实测踩到）。{@code @Push} 打开 WebSocket，
 * 异步结果才会立刻出现在页面上。它必须写在 {@link AppShell} 上，不能写在这个 {@code @Route} 类上
 * （Vaadin 25 会以 {@code InvalidApplicationConfigurationException} 拒绝启动）。</p>
 */
@Route("sql")
public class SqlWorkbenchView extends VerticalLayout {

    private static final String DEFAULT_JDBC_URL = "jdbc:postgresql://127.0.0.1:4409/m0";
    private static final String SAMPLE_SQL = """
            -- Ctrl+Enter 或点「执行」
            select id, c1, c2, c3
            from m0_probe
            order by id
            limit 50
            """;

    private final TextField jdbcUrl = new TextField("JDBC URL");
    private final Button connect = new Button("重连");
    private final Span connectionStatus = new Span("未连接");
    private final VerticalLayout panelHost = new VerticalLayout();

    public SqlWorkbenchView() {
        setSizeFull();
        setPadding(true);
        setSpacing(true);

        H2 title = new H2("SQL 工作台");

        jdbcUrl.setValue(DEFAULT_JDBC_URL);
        jdbcUrl.setWidth("420px");
        jdbcUrl.setId("jdbc-url");

        connect.setId("connect-button");
        connect.addClickListener(event -> rebuildPanel());

        connectionStatus.setId("connection-status");

        panelHost.setPadding(false);
        panelHost.setSizeFull();

        add(title, new HorizontalLayout(jdbcUrl, connect, connectionStatus), panelHost);
        setFlexGrow(1, panelHost);

        rebuildPanel();
    }

    private void rebuildPanel() {
        panelHost.removeAll();
        panelHost.add(new QueryPanel(jdbcUrl.getValue(), SAMPLE_SQL));
        connectionStatus.setText("已连接：" + jdbcUrl.getValue());
    }
}
