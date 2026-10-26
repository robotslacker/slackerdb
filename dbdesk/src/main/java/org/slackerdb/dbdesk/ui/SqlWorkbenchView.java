package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.TabSheet;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.router.RouteAlias;
import org.slackerdb.dbdesk.access.ConnectionProfile;
import org.slackerdb.dbdesk.access.ConnectionStore;

/**
 * M1 的 SQL 工作台：左侧元数据浏览器 + 右侧多标签查询面板。
 *
 * <p>每个标签是**独立连接**（各自的 {@link QueryPanel} 持有自己的 {@code JdbcSqlExecutor}），
 * 一个标签跑长查询不影响另一个；标签之间不共享事务状态。关闭标签/离开页面时面板会随组件
 * detach 关掉连接。</p>
 *
 * <p><b>为什么要 {@code @Push}</b>：查询在后台线程跑、结果用 {@code ui.access(...)} 回填。
 * 没有服务端推送时，回填只会停在"待发送"，要等**用户下一次操作**才带回浏览器 ——
 * 现象是"点了执行，状态永远停在『执行中…』"（本轮实测踩到）。{@code @Push} 写在
 * {@link AppShell} 上（必须写在 {@code AppShellConfigurator} 实现类上）。</p>
 */
@Route(value = "sql", layout = MainLayout.class)
@RouteAlias("console")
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
    private final ComboBox<ConnectionProfile> profileSelector = new ComboBox<>("已保存的连接");
    private final Button connect = new Button("重连");
    private final Button manageConnections = new Button("管理连接…");
    private final Button newTab = new Button("+ 新建查询");
    private final Button renameTab = new Button("重命名");
    private final Button closeTab = new Button("关闭标签");
    private final Span connectionStatus = new Span("未连接");
    private final TabSheet tabs = new TabSheet();
    private final MetadataPanel metadata;

    private int tabSequence;

    public SqlWorkbenchView() {
        setSizeFull();
        setPadding(true);
        setSpacing(true);

        H2 title = new H2("SQL 控制台");

        jdbcUrl.setValue(DEFAULT_JDBC_URL);
        jdbcUrl.setWidth("420px");
        jdbcUrl.setId("jdbc-url");

        ConnectionStore store = ConnectionStore.defaultStore();
        profileSelector.setId("connection-selector");
        profileSelector.setItems(store.load());
        profileSelector.setItemLabelGenerator(profile -> profile.name() + " · " + profile.jdbcUrl());
        profileSelector.setWidth("320px");
        profileSelector.setAllowCustomValue(false);
        profileSelector.addValueChangeListener(event -> {
            ConnectionProfile profile = event.getValue();
            if (profile != null) {
                jdbcUrl.setValue(profile.jdbcUrl());
                reconnect();
            }
        });

        manageConnections.setId("manage-connections-button");
        manageConnections.addClickListener(event -> getUI().ifPresent(ui -> ui.navigate("connections")));

        connect.setId("connect-button");
        connect.addClickListener(event -> reconnect());

        newTab.setId("new-tab-button");
        newTab.addClickListener(event -> addQueryTab());

        renameTab.setId("rename-tab-button");
        renameTab.addClickListener(event -> openRenameDialog());

        closeTab.setId("close-tab-button");
        closeTab.addClickListener(event -> closeCurrentTab());

        connectionStatus.setId("connection-status");

        tabs.setId("query-tabs");
        tabs.setSizeFull();

        metadata = new MetadataPanel(jdbcUrl.getValue(), this::insertIntoActiveTab, this::exportFromMetadata);
        metadata.setId("metadata-panel");

        HorizontalLayout body = new HorizontalLayout(metadata, tabs);
        body.setWidthFull();
        // 明确给一个高度：VerticalLayout + 100% 子组件在 Vaadin 里很容易算成"内容高度"，
        // 结果页面被撑到 2000+ px（实测）。用视口高度减掉标题/工具栏，布局才稳定。
        body.setHeight("calc(100vh - 190px)");
        body.setFlexGrow(1, tabs);
        body.setPadding(false);

        add(title, new HorizontalLayout(profileSelector, jdbcUrl, connect, manageConnections, newTab, renameTab, closeTab, connectionStatus), body);

        // 默认选中第一条已保存连接（它的监听器会建出第一个标签）；没有配置就手工 URL 起一个
        ConnectionProfile initial = store.load().stream().findFirst().orElse(null);
        if (initial != null) {
            profileSelector.setValue(initial);
        } else {
            addQueryTab();
        }
    }

    private void addQueryTab() {
        tabSequence++;
        String suffix = tabSequence == 1 ? "" : "-" + tabSequence;
        QueryPanel panel = new QueryPanel(jdbcUrl.getValue(), SAMPLE_SQL, suffix);

        Tab tab = tabs.add("查询 " + tabSequence, panel);
        tabs.setSelectedTab(tab);

        connectionStatus.setText("已连接：" + jdbcUrl.getValue() + " · " + tabSequence + " 个查询");
    }

    /** 重命名当前标签。 */
    private void openRenameDialog() {
        Tab tab = tabs.getSelectedTab();
        if (tab == null) {
            return;
        }
        TextField name = new TextField("标签名");
        name.setValue(tab.getLabel());
        name.setId("rename-field");

        Dialog dialog = new Dialog();
        dialog.setHeaderTitle("重命名标签");
        Button confirm = new Button("确定", event -> {
            if (name.getValue() != null && !name.getValue().isBlank()) {
                tab.setLabel(name.getValue().strip());
                updateStatus();
            }
            dialog.close();
        });
        confirm.setId("rename-confirm");
        Button cancel = new Button("取消", event -> dialog.close());
        dialog.add(new VerticalLayout(name, new HorizontalLayout(confirm, cancel)));
        dialog.open();
    }

    /** 关闭当前标签；关完最后一个就自动补一个新的。 */
    private void closeCurrentTab() {
        Tab tab = tabs.getSelectedTab();
        if (tab == null) {
            return;
        }
        com.vaadin.flow.component.Component content = tabs.getComponent(tab);
        if (content != null) {
            tabs.remove(content);
        }
        if (tabs.getChildren().findAny().isEmpty()) {
            tabSequence = 0;
            addQueryTab();
        } else {
            updateStatus();
        }
    }

    private void updateStatus() {
        long count = tabs.getChildren().count();
        connectionStatus.setText("已连接：" + jdbcUrl.getValue() + " · " + count + " 个查询");
    }

    /** 把元数据面板选中的表名插到当前标签的编辑器里。 */
    private void insertIntoActiveTab(String sql) {        Tab selected = tabs.getSelectedTab();
        if (selected == null) {
            return;
        }
        if (tabs.getComponent(selected) instanceof QueryPanel panel) {
            panel.appendSql(sql);
        }
    }

    /** 元数据树的"导出该表"：复用当前标签的导出流程（进度/取消/下载链接都在那边）。 */
    private void exportFromMetadata(String sql) {
        Tab selected = tabs.getSelectedTab();
        if (selected == null) {
            return;
        }
        if (tabs.getComponent(selected) instanceof QueryPanel panel) {
            panel.exportSql(sql, org.slackerdb.dbdesk.access.sql.ResultExporter.Format.CSV);
        }
    }

    /** 换连接串：所有标签作废（它们各自持有旧连接），重新开一个；元数据也跟着重读。 */
    private void reconnect() {
        tabs.getChildren().toList().forEach(tabs::remove);
        tabSequence = 0;
        metadata.setJdbcUrl(jdbcUrl.getValue());
        addQueryTab();
    }
}
