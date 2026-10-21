package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.tabs.TabSheet;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.Route;

/**
 * M1 的 SQL 工作台：连接栏 + 多标签查询面板（每个标签一个 {@link QueryPanel}）。
 *
 * <p>它把已经验证过的三块拼起来：{@code jsbridge.SqlEditor}（CodeMirror 6）、
 * {@code access.sql.JdbcSqlExecutor}（多语句 + 取消 + 超时 + application_name 打标）、
 * Vaadin Grid（懒加载能力已在 M0-V2 验证，这里先做整页渲染，翻页留给 P1 的分页结果集）。</p>
 *
 * <p><b>多标签</b>：每个标签是**独立连接**（各自的 {@link QueryPanel} 持有自己的
 * {@code JdbcSqlExecutor}），所以一个标签跑长查询不影响另一个；标签之间不共享事务状态。
 * 关闭标签/离开页面时面板会随组件 detach 关掉连接。</p>
 *
 * <p><b>为什么要 {@code @Push}</b>：查询在后台线程跑、结果用 {@code ui.access(...)} 回填。
 * 没有服务端推送时，回填只会停在"待发送"，要等**用户下一次操作**才带回浏览器 ——
 * 现象是"点了执行，状态永远停在『执行中…』"（本轮实测踩到）。{@code @Push} 写在
 * {@link AppShell} 上（必须写在 {@code AppShellConfigurator} 实现类上）。</p>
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
    private final Button newTab = new Button("+ 新建查询");
    private final Span connectionStatus = new Span("未连接");
    private final TabSheet tabs = new TabSheet();

    private int tabSequence;

    public SqlWorkbenchView() {
        setSizeFull();
        setPadding(true);
        setSpacing(true);

        H2 title = new H2("SQL 工作台");

        jdbcUrl.setValue(DEFAULT_JDBC_URL);
        jdbcUrl.setWidth("420px");
        jdbcUrl.setId("jdbc-url");

        connect.setId("connect-button");
        connect.addClickListener(event -> reconnect());

        newTab.setId("new-tab-button");
        newTab.addClickListener(event -> addQueryTab());

        connectionStatus.setId("connection-status");

        tabs.setId("query-tabs");
        tabs.setSizeFull();

        add(title, new HorizontalLayout(jdbcUrl, connect, newTab, connectionStatus), tabs);
        setFlexGrow(1, tabs);

        addQueryTab();
    }

    private void addQueryTab() {
        tabSequence++;
        String suffix = tabSequence == 1 ? "" : "-" + tabSequence;
        QueryPanel panel = new QueryPanel(jdbcUrl.getValue(), SAMPLE_SQL, suffix);

        com.vaadin.flow.component.tabs.Tab tab = tabs.add("查询 " + tabSequence, panel);
        tabs.setSelectedTab(tab);

        connectionStatus.setText("已连接：" + jdbcUrl.getValue() + " · " + tabSequence + " 个查询");
    }

    /** 换连接串：所有标签作废（它们各自持有旧连接），重新开一个。 */
    private void reconnect() {
        tabs.getChildren().toList().forEach(tabs::remove);
        tabSequence = 0;
        addQueryTab();
    }
}
