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
import org.slackerdb.dbdesk.access.dashboard.Dashboard;
import org.slackerdb.dbdesk.access.dashboard.DashboardStore;
import org.slackerdb.dbdesk.jsbridge.DeskDashboard;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

/**
 * 仪表板（D1）：列表 + 名称/数据端点 + 浏览器端画布（{@code <desk-dashboard>} 编辑态）。
 *
 * <p>画布上的拖入、移动、缩放即时回写定义并保存（布局事件已在浏览器端去抖）。
 * 组件配置抽屉（选数据服务、字段映射、刷新、联动）是 D3 的内容；在那之前新拖入的组件没有数据源。</p>
 */
@Route(value = "dashboards", layout = MainLayout.class)
public class DashboardsView extends HorizontalLayout {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final DashboardStore dashboards = DashboardStore.defaultStore();

    private final Grid<Dashboard> list = new Grid<>(Dashboard.class, false);
    private final TextField name = new TextField(I18n.t("dashboard.name"));
    private final TextField endpoint = new TextField(I18n.t("dashboard.endpoint"));
    private final Span status = new Span(I18n.t("dashboard.status.ready"));
    private final Span legacy = new Span();
    private final Button purgeLegacy = new Button(I18n.t("dashboard.legacy.purge"));
    private final Button create = new Button(I18n.t("common.create"));
    private final Button save = new Button(I18n.t("common.save"));
    private final Button remove = new Button(I18n.t("common.delete"));
    private final Button print = new Button(I18n.t("dashboard.print"));
    private final VerticalLayout canvasHolder = new VerticalLayout();

    private Dashboard current;
    private DeskDashboard canvas;

    public DashboardsView() {
        I18n.setTitle("nav.dashboards");
        setSizeFull();
        setPadding(true);
        setSpacing(true);

        VerticalLayout left = new VerticalLayout();
        left.setWidth("280px");
        left.setHeightFull();
        left.setPadding(false);
        H2 title = new H2(I18n.t("nav.dashboards"));
        title.getStyle().set("margin", "0");
        create.setId("dashboard-new");
        create.addClickListener(event -> createDashboard());
        list.setId("dashboard-list");
        list.addColumn(Dashboard::name).setHeader(I18n.t("dashboard.column.name"));
        list.addColumn(dashboard -> dashboard.widgets().size()).setHeader(I18n.t("dashboard.column.widgets"))
                .setAutoWidth(true).setFlexGrow(0);
        list.asSingleSelect().addValueChangeListener(event -> {
            if (event.getValue() != null) {
                open(event.getValue());
            }
        });
        legacy.setId("dashboard-legacy");
        legacy.getStyle().set("color", "var(--lumo-secondary-text-color)").set("font-size", "var(--lumo-font-size-s)");
        purgeLegacy.setId("dashboard-legacy-purge");
        purgeLegacy.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        purgeLegacy.addClickListener(event -> {
            int removed = dashboards.purgeLegacy();
            status.setText(I18n.t("dashboard.legacy.purged", removed));
            reload();
        });
        left.add(title, create, list, legacy, purgeLegacy);
        left.setFlexGrow(1, list);

        name.setId("dashboard-name");
        endpoint.setId("dashboard-endpoint");
        endpoint.setPlaceholder(I18n.t("dashboard.endpoint.placeholder"));
        endpoint.setWidth("320px");
        save.setId("dashboard-save");
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        save.addClickListener(event -> saveHeader());
        remove.setId("dashboard-delete");
        remove.addThemeVariants(ButtonVariant.LUMO_ERROR);
        remove.addClickListener(event -> deleteCurrent());
        print.setId("dashboard-print");
        print.addClickListener(event -> {
            if (canvas != null && current != null) {
                canvas.print(current.name());
            }
        });
        status.setId("dashboard-status");
        HorizontalLayout header = new HorizontalLayout(name, endpoint, save, print, remove);
        header.setAlignItems(Alignment.BASELINE);
        header.setWrap(true);

        canvasHolder.setPadding(false);
        canvasHolder.setSizeFull();
        canvasHolder.setId("dashboard-canvas");

        VerticalLayout right = new VerticalLayout(header, status, canvasHolder);
        right.setPadding(false);
        right.setSizeFull();
        right.setFlexGrow(1, canvasHolder);

        add(left, right);
        setFlexGrow(1, right);
        reload();
        showEditor(false);
    }

    private void reload() {
        try {
            List<Dashboard> all = dashboards.all();
            list.setItems(all);
            int legacyCount = dashboards.legacyIds().size();
            legacy.setText(legacyCount == 0 ? "" : I18n.t("dashboard.legacy.ignored", legacyCount));
            purgeLegacy.setVisible(legacyCount > 0);
        } catch (RuntimeException e) {
            status.setText(I18n.t("dashboard.error.load", I18n.message(e)));
        }
    }

    private void showEditor(boolean visible) {
        name.setEnabled(visible);
        endpoint.setEnabled(visible);
        save.setEnabled(visible);
        remove.setEnabled(visible);
        print.setEnabled(visible);
    }

    private void createDashboard() {
        try {
            String base = I18n.t("dashboard.untitled");
            String candidate = base;
            int n = 2;
            while (nameTaken(candidate)) {
                candidate = base + " " + n++;
            }
            Dashboard saved = dashboards.save(Dashboard.create(candidate, ""));
            reload();
            list.select(saved);
            open(saved);
            status.setText(I18n.t("dashboard.status.created", saved.name()));
        } catch (RuntimeException e) {
            status.setText(I18n.t("dashboard.error.save", I18n.message(e)));
        }
    }

    private boolean nameTaken(String candidate) {
        return dashboards.all().stream().anyMatch(d -> d.name().equalsIgnoreCase(candidate));
    }

    private void open(Dashboard dashboard) {
        current = dashboard;
        name.setValue(dashboard.name());
        endpoint.setValue(dashboard.endpoint());
        showEditor(true);
        canvasHolder.removeAll();
        canvas = new DeskDashboard(false);
        canvas.setId("dashboard-designer");
        canvas.setLabels(DeskLabels.dashboard());
        canvas.setDataBase("desk/data/" + dashboard.id());
        canvas.setMode("edit");
        canvas.setDefinition(dashboard.definitionJson());
        canvas.addLayoutChangedListener(event -> persist(current.withLayout(event.getLayout())));
        canvas.addWidgetAddedListener(event -> persist(current.withWidget(
                JSON.readValue(event.getWidget(), new TypeReference<Map<String, Object>>() { }))));
        canvasHolder.add(canvas);
        status.setText(I18n.t("dashboard.status.loaded", dashboard.name()));
    }

    /** 画布事件触发的保存：不重建画布（浏览器端已经是最新状态）。 */
    private void persist(Dashboard updated) {
        try {
            current = dashboards.save(updated);
            status.setText(I18n.t("dashboard.status.saved", current.name()));
        } catch (RuntimeException e) {
            status.setText(I18n.t("dashboard.error.save", I18n.message(e)));
        }
    }

    private void saveHeader() {
        if (current == null) {
            return;
        }
        try {
            current = dashboards.save(current.withName(name.getValue()).withEndpoint(endpoint.getValue()));
            reload();
            status.setText(I18n.t("dashboard.status.saved", current.name()));
        } catch (RuntimeException e) {
            status.setText(I18n.t("dashboard.error.save", I18n.message(e)));
        }
    }

    private void deleteCurrent() {
        if (current == null) {
            return;
        }
        String deleted = current.name();
        try {
            dashboards.delete(current.id());
            current = null;
            canvas = null;
            canvasHolder.removeAll();
            name.clear();
            endpoint.clear();
            showEditor(false);
            reload();
            status.setText(I18n.t("dashboard.status.deleted", deleted));
        } catch (RuntimeException e) {
            status.setText(I18n.t("dashboard.error.delete", I18n.message(e)));
        }
    }
}
