package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.Route;
import org.slackerdb.dbdesk.access.ConnectionProfile;
import org.slackerdb.dbdesk.access.ConnectionStore;

import java.io.IOException;
import java.util.List;

/**
 * 连接配置管理（多实例）：列表 + 表单 + 保存/删除。
 *
 * <p>存储见 {@link ConnectionStore}（{@code ~/.dbdesk/connections.json}，原子写）。
 * 这一页只做"增删改查"，不负责连库；SQL 工作台的连接下拉框读同一份文件。</p>
 */
@Route(value = "connections", layout = MainLayout.class)
public class ConnectionsView extends VerticalLayout {

    private final ConnectionStore store = ConnectionStore.defaultStore();

    private final Grid<ConnectionProfile> grid = new Grid<>(ConnectionProfile.class, false);
    private final TextField name = new TextField("名称");
    private final TextField jdbcUrl = new TextField("JDBC URL");
    private final TextField managementUrl = new TextField("管理口 URL（可空）");
    private final Span status = new Span("就绪");
    private final Button save = new Button("保存");
    private final Button delete = new Button("删除");
    private final Button reset = new Button("新建");

    public ConnectionsView() {
        setPadding(true);
        setSpacing(true);

        H2 title = new H2("连接配置");
        Span hint = new Span("保存在 " + store.file());

        name.setId("profile-name");
        jdbcUrl.setId("profile-jdbc");
        managementUrl.setId("profile-management");
        jdbcUrl.setWidth("460px");
        managementUrl.setWidth("300px");

        save.setId("profile-save");
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        save.addClickListener(event -> saveCurrent());

        delete.setId("profile-delete");
        delete.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_TERTIARY);
        delete.addClickListener(event -> deleteCurrent());

        reset.setId("profile-new");
        reset.addClickListener(event -> clearForm());

        status.setId("profile-status");

        grid.setId("profile-grid");
        grid.setWidthFull();
        grid.setHeight("260px");
        grid.addColumn(ConnectionProfile::name).setHeader("名称").setAutoWidth(true);
        grid.addColumn(ConnectionProfile::jdbcUrl).setHeader("JDBC URL").setAutoWidth(true);
        grid.addColumn(ConnectionProfile::managementUrl).setHeader("管理口").setAutoWidth(true);
        grid.addSelectionListener(event -> event.getFirstSelectedItem().ifPresent(this::fillForm));

        add(title, hint,
                new HorizontalLayout(name, reset),
                new HorizontalLayout(jdbcUrl, managementUrl),
                new HorizontalLayout(save, delete, status),
                grid);

        reload();
    }

    private void reload() {
        List<ConnectionProfile> profiles = store.load();
        grid.setItems(profiles);
        if (profiles.isEmpty()) {
            clearForm();
        } else if (grid.getSelectedItems().isEmpty()) {
            fillForm(profiles.get(0));
        }
    }

    private void fillForm(ConnectionProfile profile) {
        name.setValue(profile.name());
        jdbcUrl.setValue(profile.jdbcUrl());
        managementUrl.setValue(profile.managementUrl());
        grid.select(profile);
    }

    private void clearForm() {
        name.clear();
        jdbcUrl.setValue("jdbc:postgresql://127.0.0.1:4409/m0");
        managementUrl.setValue("http://127.0.0.1:8409");
        grid.deselectAll();
    }

    private void saveCurrent() {
        try {
            ConnectionProfile profile = new ConnectionProfile(name.getValue(), jdbcUrl.getValue(), managementUrl.getValue());
            store.upsert(profile);
            reload();
            status.setText("已保存：" + profile.name());
        } catch (IllegalArgumentException e) {
            status.setText("校验失败：" + e.getMessage());
        } catch (IOException e) {
            status.setText("写入失败：" + e.getMessage());
        }
    }

    private void deleteCurrent() {
        String current = name.getValue();
        if (current == null || current.isBlank()) {
            status.setText("先选中一个连接");
            return;
        }
        try {
            store.remove(current);
            clearForm();
            reload();
            status.setText("已删除：" + current);
        } catch (IOException e) {
            status.setText("删除失败：" + e.getMessage());
        }
    }

    /** 测试用。 */
    public String statusText() {
        return status.getText();
    }
}
