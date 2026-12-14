package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.BeforeLeaveEvent;
import com.vaadin.flow.router.BeforeLeaveObserver;
import com.vaadin.flow.router.Route;
import org.slackerdb.dbdesk.access.dashboard.Dashboard;
import org.slackerdb.dbdesk.access.dashboard.DashboardStore;
import org.slackerdb.dbdesk.access.dashboard.WidgetEdits;
import org.slackerdb.dbdesk.access.data.DataEndpoints;
import org.slackerdb.dbdesk.access.data.ServicePreview;
import org.slackerdb.dbdesk.access.portal.Portal;
import org.slackerdb.dbdesk.access.portal.PortalStore;
import org.slackerdb.dbdesk.jsbridge.DeskDashboard;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * 仪表板设计器（D3）：列表 | 画布（{@code <desk-dashboard>} 编辑态）| 组件配置抽屉。
 *
 * <ul>
 *   <li>从组件面板拖入组件 → 自动选中并打开配置抽屉；点组件标题栏 → 打开配置抽屉；</li>
 *   <li>抽屉里的每次改动立即增量更新画布（{@code updateWidget}），不重建其他组件；</li>
 *   <li>布局与配置改动先记为"未保存"，点"保存"一次写入；离开页面或切换仪表板前提示；</li>
 *   <li>"定义 JSON"仍保留为高级入口（应用即保存）。</li>
 * </ul>
 *
 * <p>画布经代理取数，代理按<b>已保存</b>的端点转发；改了数据端点后，试取数立即用新端点，画布在保存后切换。</p>
 */
@Route(value = "dashboards", layout = MainLayout.class)
public class DashboardsView extends HorizontalLayout implements BeforeLeaveObserver {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final DashboardStore dashboards = DashboardStore.defaultStore();

    private final Grid<Dashboard> list = new Grid<>(Dashboard.class, false);
    private final TextField filter = new TextField();
    private final TextField name = new TextField(I18n.t("dashboard.name"));
    private final TextField endpoint = new TextField(I18n.t("dashboard.endpoint"));
    private final Span status = new Span(I18n.t("dashboard.status.ready"));
    private final Span dirtyMark = new Span();
    private final Span legacy = new Span();
    private final Button purgeLegacy = new Button(I18n.t("dashboard.legacy.purge"));
    private final Button create = new Button(I18n.t("common.create"));
    private final Button save = new Button(I18n.t("common.save"));
    private final Button remove = new Button(I18n.t("common.delete"));
    private final Button print = new Button(I18n.t("dashboard.print"));
    private final Button refresh = new Button(I18n.t("dashboard.refreshData"));
    private final Button editJson = new Button(I18n.t("dashboard.json"));
    private final VerticalLayout canvasHolder = new VerticalLayout();
    private final WidgetEditor editor;

    private Dashboard current;
    private DeskDashboard canvas;
    private boolean dirty;
    private boolean loading;

    public DashboardsView() {
        I18n.setTitle("nav.dashboards");
        setSizeFull();
        setPadding(true);
        setSpacing(true);

        editor = new WidgetEditor(this::editorEndpoint, this::knownColumns, this::onWidgetEdited,
                this::duplicateSelected, this::deleteSelected, this::closeEditor);
        editor.setVisible(false);

        VerticalLayout left = new VerticalLayout();
        left.setWidth("240px");
        left.setHeightFull();
        left.setPadding(false);
        H2 title = new H2(I18n.t("nav.dashboards"));
        title.getStyle().set("margin", "0");
        create.setId("dashboard-new");
        create.addClickListener(event -> confirmDiscard(this::createDashboard));
        list.setId("dashboard-list");
        list.addColumn(Dashboard::name).setHeader(I18n.t("dashboard.column.name"));
        list.addColumn(dashboard -> dashboard.widgets().size()).setHeader(I18n.t("dashboard.column.widgets"))
                .setAutoWidth(true).setFlexGrow(0);
        list.addItemClickListener(event -> {
            Dashboard target = event.getItem();
            // 筛选后列表重新加载期间点到的旧行取不到条目：忽略这次点击
            if (target != null && (current == null || !current.id().equals(target.id()))) {
                confirmDiscard(() -> open(target));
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
        filter.setId("dashboard-filter");
        filter.setPlaceholder(I18n.t("dashboard.filter"));
        filter.setClearButtonVisible(true);
        filter.setWidthFull();
        filter.setValueChangeMode(com.vaadin.flow.data.value.ValueChangeMode.LAZY);
        filter.addValueChangeListener(e -> reload());
        left.add(title, create, filter, list, legacy, purgeLegacy);
        left.setFlexGrow(1, list);

        name.setId("dashboard-name");
        name.addValueChangeListener(e -> {
            if (e.isFromClient()) {
                markDirty();
            }
        });
        endpoint.setId("dashboard-endpoint");
        endpoint.setPlaceholder(I18n.t("dashboard.endpoint.placeholder", DataEndpoints.defaultEndpoint()));
        endpoint.setWidth("300px");
        endpoint.addValueChangeListener(e -> {
            if (e.isFromClient()) {
                markDirty();
                editor.endpointChanged();
                status.setText(I18n.t("dashboard.endpoint.changed"));
            }
        });
        save.setId("dashboard-save");
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        save.addClickListener(event -> saveCurrent());
        remove.setId("dashboard-delete");
        remove.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_TERTIARY);
        remove.addClickListener(event -> confirmDelete());
        print.setId("dashboard-print");
        print.addClickListener(event -> {
            if (canvas != null && current != null) {
                canvas.print(current.name());
            }
        });
        refresh.setId("dashboard-refresh");
        refresh.addClickListener(event -> {
            if (canvas != null) {
                canvas.refreshAll();
            }
        });
        editJson.setId("dashboard-json");
        editJson.addClickListener(event -> openJsonEditor());
        status.setId("dashboard-status");
        dirtyMark.setId("dashboard-dirty");
        dirtyMark.getStyle().set("color", "var(--lumo-warning-text-color, #b9770e)").set("font-size", "var(--lumo-font-size-s)");
        HorizontalLayout header = new HorizontalLayout(name, endpoint, save, refresh, editJson, print, remove);
        header.setAlignItems(Alignment.BASELINE);
        header.setWrap(true);
        HorizontalLayout statusRow = new HorizontalLayout(dirtyMark, status);

        canvasHolder.setPadding(false);
        canvasHolder.setSizeFull();
        canvasHolder.setId("dashboard-canvas");
        canvasHolder.getStyle().set("overflow", "auto");

        VerticalLayout center = new VerticalLayout(header, statusRow, canvasHolder);
        center.setPadding(false);
        center.setSizeFull();
        center.setFlexGrow(1, canvasHolder);

        add(left, center, editor);
        setFlexGrow(1, center);
        reload();
        showEditor(false);
    }

    // ------------------------------------------------------------ 列表与打开

    private void reload() {
        try {
            String text = filter.getValue().strip().toLowerCase(java.util.Locale.ROOT);
            list.setItems(dashboards.all().stream()
                    .filter(d -> text.isEmpty() || d.name().toLowerCase(java.util.Locale.ROOT).contains(text)).toList());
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
        remove.setEnabled(visible);
        print.setEnabled(visible);
        refresh.setEnabled(visible);
        editJson.setEnabled(visible);
        save.setEnabled(visible);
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
        loading = true;
        current = dashboard;
        list.select(dashboard);
        name.setValue(dashboard.name());
        endpoint.setValue(dashboard.endpoint());
        setDirty(false);
        showEditor(true);
        closeEditor();
        editor.endpointChanged();
        canvasHolder.removeAll();
        canvas = new DeskDashboard(false);
        canvas.setId("dashboard-designer");
        canvas.getElement().setAttribute("data-dashboard-id", dashboard.id()); // 测试与排查用
        canvas.setLabels(DeskLabels.dashboard());
        canvas.setDataBase("desk/data/" + dashboard.id());
        canvas.setMode("edit");
        canvas.setDefinition(dashboard.definitionJson());
        canvas.addLayoutChangedListener(event -> {
            current = current.withLayout(event.getLayout());
            markDirty();
        });
        canvas.addWidgetAddedListener(event -> {
            Map<String, Object> widget = JSON.readValue(event.getWidget(), new TypeReference<Map<String, Object>>() { });
            current = current.withWidget(widget);
            markDirty();
            openEditor(String.valueOf(widget.get("id")));
        });
        canvas.addWidgetSelectedListener(event -> openEditor(event.getWidgetId()));
        canvasHolder.add(canvas);
        status.setText(I18n.t("dashboard.status.loaded", dashboard.name()));
        loading = false;
    }

    // ------------------------------------------------------------ 组件配置抽屉

    private String editorEndpoint() {
        return DataEndpoints.resolve(endpoint.getValue());
    }

    /** 已试取数过的所有列（无数据源筛选器选字段用）。 */
    private List<String> knownColumns() {
        LinkedHashSet<String> columns = new LinkedHashSet<>();
        for (ServicePreview.Result result : editor.previews().values()) {
            if (result.ok()) {
                columns.addAll(result.columns());
            }
        }
        return new ArrayList<>(columns);
    }

    private void openEditor(String widgetId) {
        if (current == null) {
            return;
        }
        current.widget(widgetId).ifPresent(widget -> {
            editor.setVisible(true);
            editor.edit(widget);
            canvas.selectWidget(widgetId);
        });
    }

    private void closeEditor() {
        editor.setVisible(false);
        if (canvas != null) {
            canvas.selectWidget(null);
        }
    }

    private void onWidgetEdited(Map<String, Object> widget) {
        current = current.withWidget(widget);
        canvas.updateWidget(WidgetEdits.toJson(widget, false));
        markDirty();
    }

    private void duplicateSelected() {
        current.widget(editor.widgetId()).ifPresent(widget -> {
            Map<String, Object> copy = WidgetEdits.duplicate(widget, WidgetEdits.nextId(current.widgets()));
            current = current.withWidget(copy);
            canvas.addWidget(WidgetEdits.toJson(copy, false));
            markDirty();
            editor.edit(copy);
        });
    }

    private void deleteSelected() {
        String id = editor.widgetId();
        current = current.withoutWidget(id);
        canvas.removeWidget(id);
        closeEditor();
        markDirty();
    }

    // ------------------------------------------------------------ 保存与未保存提示

    private void markDirty() {
        if (!loading) {
            setDirty(true);
        }
    }

    private void setDirty(boolean value) {
        dirty = value;
        dirtyMark.setText(value ? I18n.t("dashboard.unsaved") : "");
    }

    private void saveCurrent() {
        if (current == null) {
            return;
        }
        try {
            String endpointBefore = dashboards.find(current.id()).map(Dashboard::endpoint).orElse("");
            current = dashboards.save(current.withName(name.getValue()).withEndpoint(endpoint.getValue()));
            setDirty(false);
            reload();
            list.select(current);
            status.setText(I18n.t("dashboard.status.saved", current.name()));
            if (!endpointBefore.equals(current.endpoint())) {
                canvas.refreshAll(); // 代理按已保存的端点转发：保存后重新取数
            }
        } catch (RuntimeException e) {
            status.setText(I18n.t("dashboard.error.save", I18n.message(e)));
        }
    }

    /** 有未保存改动时先确认再执行 {@code action}。 */
    private void confirmDiscard(Runnable action) {
        if (!dirty) {
            action.run();
            return;
        }
        Dialog dialog = new Dialog();
        dialog.setId("dashboard-discard-dialog");
        dialog.setHeaderTitle(I18n.t("dashboard.discard.title"));
        dialog.add(new Span(I18n.t("dashboard.discard.body", current == null ? "" : current.name())));
        Button discard = new Button(I18n.t("dashboard.discard.confirm"), e -> {
            dialog.close();
            setDirty(false);
            action.run();
        });
        discard.setId("dashboard-discard-confirm");
        discard.addThemeVariants(ButtonVariant.LUMO_ERROR);
        Button cancel = new Button(I18n.t("common.cancel"), e -> {
            dialog.close();
            if (current != null) {
                list.select(current);
            }
        });
        cancel.setId("dashboard-discard-cancel");
        dialog.getFooter().add(cancel, discard);
        dialog.open();
    }

    @Override
    public void beforeLeave(BeforeLeaveEvent event) {
        if (!dirty) {
            return;
        }
        BeforeLeaveEvent.ContinueNavigationAction action = event.postpone();
        confirmDiscard(action::proceed);
    }

    // ------------------------------------------------------------ 定义 JSON

    /** 直接编辑组件数组（widgets）的 JSON；应用即保存（连同其他未保存改动），失败不落盘。 */
    private void openJsonEditor() {
        if (current == null) {
            return;
        }
        Dialog dialog = new Dialog();
        dialog.setHeaderTitle(I18n.t("dashboard.json.title", current.name()));
        dialog.setWidth("900px");
        TextArea text = new TextArea();
        text.setId("dashboard-json-text");
        text.setWidthFull();
        text.setHeight("520px");
        text.getStyle().set("font-family", "monospace");
        text.setHelperText(I18n.t("dashboard.json.help"));
        text.setValue(JSON.writer(SerializationFeature.INDENT_OUTPUT).writeValueAsString(current.widgets()));
        Span error = new Span();
        error.setId("dashboard-json-error");
        error.getStyle().set("color", "var(--lumo-error-text-color)");
        Button apply = new Button(I18n.t("dashboard.json.apply"), click -> {
            try {
                List<Map<String, Object>> widgets = JSON.readValue(text.getValue(),
                        new TypeReference<List<Map<String, Object>>>() { });
                Dashboard saved = dashboards.save(current.withName(name.getValue())
                        .withEndpoint(endpoint.getValue()).withWidgets(widgets));
                reload();
                open(saved);
                status.setText(I18n.t("dashboard.status.saved", saved.name()));
                dialog.close();
            } catch (RuntimeException e) {
                error.setText(I18n.t("dashboard.json.invalid", I18n.message(e)));
            }
        });
        apply.setId("dashboard-json-apply");
        apply.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        dialog.add(text, error);
        dialog.getFooter().add(new Button(I18n.t("common.cancel"), click -> dialog.close()), apply);
        dialog.open();
    }

    /** 删除前确认；被门户菜单引用时列出这些门户（删除后那些菜单项显示"仪表板已删除"）。 */
    private void confirmDelete() {
        if (current == null) {
            return;
        }
        List<String> users;
        try {
            users = PortalStore.defaultStore().referencing(current.id()).stream().map(Portal::name).toList();
        } catch (RuntimeException e) {
            users = List.of();
        }
        Dialog dialog = new Dialog();
        dialog.setId("dashboard-delete-dialog");
        dialog.setHeaderTitle(I18n.t("dashboard.delete.title", current.name()));
        Span body = new Span(users.isEmpty() ? I18n.t("dashboard.delete.body")
                : I18n.t("dashboard.delete.bodyUsed", String.join(", ", users)));
        body.setId("dashboard-delete-body");
        dialog.add(body);
        Button confirm = new Button(I18n.t("common.delete"), e -> {
            dialog.close();
            deleteCurrent();
        });
        confirm.setId("dashboard-delete-confirm");
        confirm.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_PRIMARY);
        dialog.getFooter().add(new Button(I18n.t("common.cancel"), e -> dialog.close()), confirm);
        dialog.open();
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
            closeEditor();
            name.clear();
            endpoint.clear();
            setDirty(false);
            showEditor(false);
            reload();
            status.setText(I18n.t("dashboard.status.deleted", deleted));
        } catch (RuntimeException e) {
            status.setText(I18n.t("dashboard.error.delete", I18n.message(e)));
        }
    }
}
