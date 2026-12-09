package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.combobox.MultiSelectComboBox;
import com.vaadin.flow.component.details.Details;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.radiobutton.RadioButtonGroup;
import com.vaadin.flow.component.select.Select;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import org.slackerdb.dbdesk.access.dashboard.WidgetEdits;
import org.slackerdb.dbdesk.access.dashboard.WidgetSchema;
import org.slackerdb.dbdesk.access.data.DataServiceClient;
import org.slackerdb.dbdesk.access.data.DataServiceDefinition;
import org.slackerdb.dbdesk.access.data.ServicePreview;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 组件配置抽屉（D3）：选服务 → 填参数 → 试取数预览 → 字段映射 → 样式 → 刷新 → 联动 → 高级。
 *
 * <p>表单按 {@link WidgetSchema} 生成；每次改动经 {@link WidgetEdits} 得到新定义后交给 {@code onChange}
 * （视图负责增量更新画布并标记未保存）。改类型、换服务、试取数、切换树形态这类"结构变化"会重建表单，
 * 其余改动不重建（不打断输入焦点）。</p>
 */
class WidgetEditor extends VerticalLayout {

    private static final int PREVIEW_ROWS = 20;

    private final Supplier<String> endpoint;
    private final Consumer<Map<String, Object>> onChange;
    private final Runnable onDuplicate;
    private final Runnable onDelete;
    private final Runnable onClose;
    private final ServicePreview previewer = new ServicePreview();

    private Map<String, Object> widget = Map.of();
    private List<DataServiceDefinition> services;
    private String servicesError;
    private String servicesEndpoint;
    /** 试取数结果，按 端点 + source 缓存（切换组件再切回来不重复请求）。 */
    private final Map<String, ServicePreview.Result> previews = new LinkedHashMap<>();
    /** 其他组件预览里出现过的列（无数据源的筛选器选字段用）。 */
    private final Supplier<List<String>> knownColumns;

    WidgetEditor(Supplier<String> endpoint, Supplier<List<String>> knownColumns, Consumer<Map<String, Object>> onChange,
                 Runnable onDuplicate, Runnable onDelete, Runnable onClose) {
        this.endpoint = endpoint;
        this.knownColumns = knownColumns;
        this.onChange = onChange;
        this.onDuplicate = onDuplicate;
        this.onClose = onClose;
        this.onDelete = onDelete;
        setId("widget-editor");
        setPadding(false);
        setSpacing(false);
        setWidth("400px");
        setHeightFull();
        getStyle().set("overflow", "auto").set("border-left", "1px solid var(--lumo-contrast-10pct)")
                .set("padding", "0 var(--lumo-space-s)");
    }

    void edit(Map<String, Object> widget) {
        this.widget = widget;
        if (source() != null && preview() == null) {
            runPreview(false);
        }
        render();
    }

    String widgetId() {
        return String.valueOf(widget.get("id"));
    }

    /** 端点变了：服务列表与预览都作废。 */
    void endpointChanged() {
        services = null;
        previews.clear();
        if (!widget.isEmpty()) {
            render();
        }
    }

    Map<String, ServicePreview.Result> previews() {
        return previews;
    }

    // ------------------------------------------------------------ 渲染

    private void render() {
        removeAll();
        String type = String.valueOf(widget.get("type"));
        WidgetSchema.Type schema = WidgetSchema.of(type).orElse(null);

        H4 heading = new H4(I18n.t("widget.editor.title", widgetId()));
        heading.getStyle().set("margin", "var(--lumo-space-s) 0").set("flex", "1");
        Button duplicate = small(I18n.t("widget.editor.duplicate"), "widget-duplicate", onDuplicate);
        Button delete = small(I18n.t("common.delete"), "widget-delete", onDelete);
        delete.addThemeVariants(ButtonVariant.LUMO_ERROR);
        Button close = small("✕", "widget-close", onClose);
        close.getElement().setAttribute("aria-label", I18n.t("common.close"));
        HorizontalLayout head = new HorizontalLayout(heading, duplicate, delete, close);
        head.setWidthFull();
        head.setAlignItems(FlexComponent.Alignment.CENTER);
        add(head);

        add(section("widget.section.basic", true, basicSection()));
        if (schema == null) {
            return;
        }
        add(section("widget.section.data", true, dataSection(schema)));
        if (!schema.roles().isEmpty()) {
            add(section("widget.section.mapping", true, mappingSection(schema)));
        }
        List<WidgetSchema.Option> style = schema.options().stream().filter(o -> !"maxRows".equals(o.key())).toList();
        if (!style.isEmpty()) {
            add(section("widget.section.style", false, optionsSection(style)));
        }
        add(section("widget.section.refresh", false, refreshSection()));
        add(section("widget.section.linkage", false, linkageSection()));
        add(section("widget.section.advanced", "custom".equals(type), advancedSection(schema)));
    }

    private Details section(String key, boolean opened, Component... content) {
        VerticalLayout body = new VerticalLayout(content);
        body.setPadding(false);
        body.setSpacing(false);
        Details details = new Details(label(key, ""), body);
        details.setOpened(opened);
        details.setWidthFull();
        details.setId(key.replace('.', '-'));
        return details;
    }

    private static Button small(String text, String id, Runnable action) {
        Button button = new Button(text, event -> action.run());
        button.setId(id);
        button.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        return button;
    }

    private void change(Map<String, Object> updated, boolean rebuild) {
        widget = updated;
        onChange.accept(updated);
        if (rebuild) {
            render();
        }
    }

    // ------------------------------------------------------------ 基本

    private Component basicSection() {
        TextField title = new TextField(I18n.t("widget.title"));
        title.setId("widget-title");
        title.setWidthFull();
        title.setValue(Objects.toString(widget.get("title"), ""));
        title.addValueChangeListener(e -> change(WidgetEdits.setTitle(widget, e.getValue()), false));

        Select<String> type = new Select<>();
        type.setId("widget-type");
        type.setLabel(I18n.t("widget.type"));
        type.setItems(WidgetSchema.types());
        type.setItemLabelGenerator(t -> label("widget.type.", t));
        type.setValue(String.valueOf(widget.get("type")));
        type.addValueChangeListener(e -> {
            if (e.isFromClient() && e.getValue() != null) {
                change(WidgetEdits.changeType(widget, e.getValue()), true);
            }
        });
        VerticalLayout layout = new VerticalLayout(title, type);
        layout.setPadding(false);
        return layout;
    }

    // ------------------------------------------------------------ 数据

    @SuppressWarnings("unchecked")
    private Map<String, Object> source() {
        return widget.get("source") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    private String previewKey() {
        Map<String, Object> source = source();
        return source == null ? null : endpoint.get() + " " + WidgetEdits.toJson(source, false);
    }

    private ServicePreview.Result preview() {
        String key = previewKey();
        return key == null ? null : previews.get(key);
    }

    private List<DataServiceDefinition> services() {
        String current = endpoint.get();
        if (services == null || !current.equals(servicesEndpoint)) {
            servicesEndpoint = current;
            try (DataServiceClient client = new DataServiceClient(current)) {
                services = client.list().stream()
                        .sorted((a, b) -> a.serviceName().compareToIgnoreCase(b.serviceName())).toList();
                servicesError = null;
            } catch (Exception e) {
                services = List.of();
                servicesError = I18n.message(e);
            }
        }
        return services;
    }

    private Component[] dataSection(WidgetSchema.Type schema) {
        List<Component> parts = new ArrayList<>();
        Map<String, Object> source = source();
        ComboBox<DataServiceDefinition> service = new ComboBox<>(I18n.t("widget.service"));
        service.setId("widget-service");
        service.setWidthFull();
        service.setClearButtonVisible(true);
        service.setItems(services());
        service.setItemLabelGenerator(d -> d.serviceName() + "  ·  v" + d.serviceVersion() + "  ·  " + d.serviceType());
        if (!schema.needsSource()) {
            service.setHelperText(I18n.t("widget.service.optionalForFilter"));
        }
        DataServiceDefinition selected = source == null ? null : services().stream()
                .filter(d -> d.serviceName().equals(source.get("service")) && d.serviceVersion().equals(source.get("version")))
                .findFirst().orElse(null);
        service.setValue(selected);
        if (source != null && selected == null) {
            service.setHelperText(I18n.t("widget.service.notRegistered", source.get("service"), source.get("version")));
        }
        service.addValueChangeListener(e -> {
            if (!e.isFromClient()) {
                return;
            }
            DataServiceDefinition d = e.getValue();
            Map<String, Object> updated = d == null ? WidgetEdits.setSource(widget, null, null, null)
                    : WidgetEdits.setSource(widget, d.serviceName(), d.serviceVersion(), d.serviceType());
            widget = updated;
            onChange.accept(updated);
            if (d != null) {
                runPreview(false);
            }
            render();
        });
        Button reload = small(I18n.t("widget.service.reload"), "widget-service-reload", () -> {
            services = null;
            render();
        });
        parts.add(service);
        if (servicesError != null) {
            parts.add(error(I18n.t("widget.service.listFailed", servicesError)));
        }
        parts.add(reload);

        // 参数：每个声明的参数一个输入框，空 = 用服务的默认值
        if (selected != null && !selected.parameters().isEmpty()) {
            Map<String, Object> params = source.get("params") instanceof Map<?, ?> m ? WidgetEditorSupport.map(m) : Map.of();
            for (DataServiceDefinition.Parameter parameter : selected.parameters()) {
                TextField field = new TextField(I18n.t("widget.param", parameter.name()));
                field.setId("widget-param-" + parameter.name());
                field.setWidthFull();
                field.setPlaceholder(Objects.toString(parameter.defaultValue(), ""));
                field.setValue(Objects.toString(params.get(parameter.name()), ""));
                field.addValueChangeListener(e -> {
                    widget = WidgetEdits.setParam(widget, parameter.name(), e.getValue());
                    onChange.accept(widget);
                });
                parts.add(field);
            }
        }

        if (source != null) {
            Button fetch = new Button(I18n.t("widget.preview.run"), e -> {
                runPreview(true);
                render();
            });
            fetch.setId("widget-preview");
            fetch.addThemeVariants(ButtonVariant.LUMO_SMALL);
            parts.add(fetch);
            ServicePreview.Result result = preview();
            if (result != null) {
                parts.add(previewView(result));
            }
        }
        return parts.toArray(Component[]::new);
    }

    private void runPreview(boolean force) {
        Map<String, Object> source = source();
        if (source == null) {
            return;
        }
        String key = previewKey();
        if (!force && previews.containsKey(key)) {
            return;
        }
        Map<String, Object> params = source.get("params") instanceof Map<?, ?> m ? WidgetEditorSupport.map(m) : Map.of();
        previews.put(key, previewer.fetch(endpoint.get(), Objects.toString(source.get("method"), "GET"),
                String.valueOf(source.get("version")), String.valueOf(source.get("service")), params, PREVIEW_ROWS));
    }

    private Component previewView(ServicePreview.Result result) {
        if (!result.ok()) {
            Span failure = error(I18n.t("widget.preview.failed", result.error()));
            failure.setId("widget-preview-error");
            return failure;
        }
        Span info = new Span(I18n.t("widget.preview.info", result.totalRows(), result.columns().size(), result.millis()));
        info.setId("widget-preview-info");
        info.getStyle().set("font-size", "var(--lumo-font-size-s)").set("color", "var(--lumo-secondary-text-color)");
        Grid<List<Object>> grid = new Grid<>();
        grid.setId("widget-preview-grid");
        grid.setHeight("190px");
        grid.setWidthFull();
        grid.addThemeName("compact");
        for (int i = 0; i < result.columns().size(); i++) {
            int index = i;
            grid.addColumn(row -> Objects.toString(row.get(index), ""))
                    .setHeader(result.columns().get(i)).setAutoWidth(true).setResizable(true)
                    .setTooltipGenerator(row -> result.types().get(index));
        }
        grid.setItems(result.rows());
        VerticalLayout box = new VerticalLayout(info, grid);
        box.setPadding(false);
        box.setSpacing(false);
        return box;
    }

    // ------------------------------------------------------------ 字段映射

    /** 可选字段：本组件的预览列；没有数据源时用其他组件的预览列。 */
    private List<String> columns() {
        ServicePreview.Result result = preview();
        if (result != null && result.ok()) {
            return result.columns();
        }
        return source() == null ? knownColumns.get() : List.of();
    }

    private String columnLabel(String column) {
        ServicePreview.Result result = preview();
        if (result != null && result.ok()) {
            int i = result.columns().indexOf(column);
            if (i >= 0) {
                return column + "  (" + result.types().get(i) + ")";
            }
        }
        return column;
    }

    private Component[] mappingSection(WidgetSchema.Type schema) {
        List<Component> parts = new ArrayList<>();
        Map<String, Object> mapping = widget.get("mapping") instanceof Map<?, ?> m ? WidgetEditorSupport.map(m) : Map.of();
        List<String> visibleRoles = schema.roles().stream().map(WidgetSchema.Role::key).toList();
        if ("tree".equals(schema.type())) {
            RadioButtonGroup<String> shape = new RadioButtonGroup<>(I18n.t("widget.tree.shape"));
            shape.setId("widget-tree-shape");
            shape.setItems("parent", "path");
            shape.setItemLabelGenerator(s -> label("widget.tree.shape.", s));
            String current = WidgetEdits.treeShape(widget);
            shape.setValue(current);
            shape.addValueChangeListener(e -> {
                if (e.isFromClient()) {
                    change(WidgetEdits.setTreeShape(widget, e.getValue()), true);
                }
            });
            parts.add(shape);
            visibleRoles = "path".equals(current) ? WidgetSchema.TREE_PATH_ROLES : WidgetSchema.TREE_PARENT_ROLES;
        }
        List<String> columns = columns();
        if (columns.isEmpty()) {
            parts.add(hint(I18n.t("widget.mapping.noColumns")));
        }
        for (String key : visibleRoles) {
            WidgetSchema.Role role = schema.role(key).orElseThrow();
            String label = label("widget.role.", key) + (role.required() ? " *" : "");
            Object value = mapping.get(key);
            if (role.multi()) {
                MultiSelectComboBox<String> box = new MultiSelectComboBox<>(label);
                box.setId("widget-role-" + key);
                box.setWidthFull();
                LinkedHashSet<String> selected = new LinkedHashSet<>(WidgetEditorSupport.strings(value));
                List<String> items = new ArrayList<>(columns);
                selected.stream().filter(s -> !items.contains(s)).forEach(items::add);
                box.setItems(items);
                box.setItemLabelGenerator(this::columnLabel);
                box.setValue(selected);
                box.setAllowCustomValue(true);
                box.addCustomValueSetListener(e -> {
                    LinkedHashSet<String> values = new LinkedHashSet<>(box.getValue());
                    values.add(e.getDetail().strip());
                    change(WidgetEdits.setRole(widget, key, new ArrayList<>(values)), true);
                });
                box.addValueChangeListener(e -> {
                    if (e.isFromClient()) {
                        // 保持数据列顺序（表格列、多条系列的先后）
                        List<String> ordered = new ArrayList<>(items);
                        ordered.retainAll(e.getValue());
                        change(WidgetEdits.setRole(widget, key, ordered), false);
                        refreshMissing();
                    }
                });
                parts.add(box);
            } else {
                ComboBox<String> box = new ComboBox<>(label);
                box.setId("widget-role-" + key);
                box.setWidthFull();
                List<String> items = new ArrayList<>(columns);
                if (value != null && !items.contains(String.valueOf(value))) {
                    items.add(String.valueOf(value));
                }
                box.setItems(items);
                box.setItemLabelGenerator(this::columnLabel);
                box.setClearButtonVisible(true);
                box.setAllowCustomValue(true);
                box.setValue(value == null ? null : String.valueOf(value));
                box.addCustomValueSetListener(e -> change(WidgetEdits.setRole(widget, key, e.getDetail().strip()), true));
                box.addValueChangeListener(e -> {
                    if (e.isFromClient()) {
                        change(WidgetEdits.setRole(widget, key, e.getValue()), false);
                        refreshMissing();
                    }
                });
                parts.add(box);
            }
        }
        Span missing = new Span();
        missing.setId("widget-missing");
        missing.getStyle().set("color", "var(--lumo-error-text-color)").set("font-size", "var(--lumo-font-size-s)");
        parts.add(missing);
        missingLabel = missing;
        refreshMissing();
        return parts.toArray(Component[]::new);
    }

    private Span missingLabel;

    private void refreshMissing() {
        if (missingLabel == null) {
            return;
        }
        List<String> missing = WidgetEdits.missingRoles(widget);
        missingLabel.setText(missing.isEmpty() ? "" : I18n.t("widget.mapping.missing",
                String.join(", ", missing.stream().map(k -> label("widget.role.", k)).toList())));
    }

    // ------------------------------------------------------------ 样式

    private Component[] optionsSection(List<WidgetSchema.Option> options) {
        Map<String, Object> values = widget.get("options") instanceof Map<?, ?> m ? WidgetEditorSupport.map(m) : Map.of();
        List<Component> parts = new ArrayList<>();
        for (WidgetSchema.Option option : options) {
            parts.add(optionField(option, values.get(option.key())));
        }
        return parts.toArray(Component[]::new);
    }

    private Component optionField(WidgetSchema.Option option, Object value) {
        String key = option.key();
        String label = label("widget.option.", key);
        String id = "widget-option-" + key;
        switch (option.kind()) {
            case BOOLEAN -> {
                Checkbox box = new Checkbox(label);
                box.setId(id);
                box.setValue(value instanceof Boolean b ? b : Boolean.TRUE.equals(option.defaultValue()));
                box.addValueChangeListener(e -> change(WidgetEdits.setOption(widget, key, e.getValue()), false));
                return box;
            }
            case CHOICE -> {
                Select<String> select = new Select<>();
                select.setId(id);
                select.setLabel(label);
                select.setItems(option.choices());
                select.setItemLabelGenerator(c -> label("widget.choice.", key + "." + (c.isEmpty() ? "none" : c)));
                select.setValue(value == null ? Objects.toString(option.defaultValue(), "") : String.valueOf(value));
                select.addValueChangeListener(e -> {
                    if (e.isFromClient()) {
                        change(WidgetEdits.setOption(widget, key, e.getValue()), false);
                    }
                });
                return select;
            }
            case INTEGER -> {
                IntegerField field = new IntegerField(label);
                field.setId(id);
                field.setMin(0);
                field.setWidthFull();
                if (option.defaultValue() != null) {
                    field.setPlaceholder(String.valueOf(option.defaultValue()));
                }
                field.setValue(value instanceof Number n ? n.intValue() : null);
                field.addValueChangeListener(e -> change(WidgetEdits.setOption(widget, key, e.getValue()), false));
                return field;
            }
            case FORMAT -> {
                return formatField(label, id, value);
            }
            default -> {
                TextField field = new TextField(label);
                field.setId(id);
                field.setWidthFull();
                field.setValue(value == null ? "" : String.valueOf(value));
                field.addValueChangeListener(e -> change(WidgetEdits.setOption(widget, key, e.getValue()), false));
                return field;
            }
        }
    }

    private Component formatField(String label, String id, Object value) {
        Map<String, Object> current = value instanceof Map<?, ?> m ? WidgetEditorSupport.map(m) : Map.of();
        IntegerField digits = new IntegerField(I18n.t("widget.format.digits"));
        digits.setId(id + "-digits");
        digits.setMin(0);
        digits.setMax(10);
        digits.setWidth("90px");
        digits.setValue(current.get("digits") instanceof Number n ? n.intValue() : null);
        TextField prefix = new TextField(I18n.t("widget.format.prefix"));
        prefix.setId(id + "-prefix");
        prefix.setWidth("80px");
        prefix.setValue(Objects.toString(current.get("prefix"), ""));
        TextField unit = new TextField(I18n.t("widget.format.unit"));
        unit.setId(id + "-unit");
        unit.setWidth("80px");
        unit.setValue(Objects.toString(current.get("unit"), ""));
        Checkbox thousands = new Checkbox(I18n.t("widget.format.thousands"), !Boolean.FALSE.equals(current.get("thousands")));
        thousands.setId(id + "-thousands");
        Checkbox percent = new Checkbox(I18n.t("widget.format.percent"), Boolean.TRUE.equals(current.get("percent")));
        percent.setId(id + "-percent");
        Runnable apply = () -> change(WidgetEdits.setOption(widget, "format", WidgetEdits.format(digits.getValue(),
                thousands.getValue(), percent.getValue(), prefix.getValue(), unit.getValue())), false);
        digits.addValueChangeListener(e -> apply.run());
        prefix.addValueChangeListener(e -> apply.run());
        unit.addValueChangeListener(e -> apply.run());
        thousands.addValueChangeListener(e -> apply.run());
        percent.addValueChangeListener(e -> apply.run());
        Span caption = new Span(label);
        caption.getStyle().set("font-size", "var(--lumo-font-size-s)").set("color", "var(--lumo-secondary-text-color)");
        HorizontalLayout row1 = new HorizontalLayout(digits, prefix, unit);
        HorizontalLayout row2 = new HorizontalLayout(thousands, percent);
        VerticalLayout box = new VerticalLayout(caption, row1, row2);
        box.setPadding(false);
        box.setSpacing(false);
        return box;
    }

    // ------------------------------------------------------------ 刷新、联动、高级

    private Component refreshSection() {
        ComboBox<Integer> refresh = new ComboBox<>(I18n.t("widget.refresh"));
        refresh.setId("widget-refresh");
        List<Integer> items = new ArrayList<>(WidgetSchema.REFRESH_PRESETS);
        int current = widget.get("refreshSeconds") instanceof Number n ? n.intValue() : 0;
        if (!items.contains(current)) {
            items.add(current);
            items.sort(Integer::compareTo);
        }
        refresh.setItems(items);
        refresh.setItemLabelGenerator(s -> s == 0 ? I18n.t("widget.refresh.off") : I18n.t("widget.refresh.seconds", s));
        refresh.setValue(current);
        refresh.setAllowCustomValue(true);
        refresh.setHelperText(I18n.t("widget.refresh.help"));
        refresh.addCustomValueSetListener(e -> {
            try {
                change(WidgetEdits.setRefresh(widget, Integer.parseInt(e.getDetail().strip())), true);
            } catch (NumberFormatException ignored) {
                refresh.setValue(current);
            }
        });
        refresh.addValueChangeListener(e -> {
            if (e.isFromClient() && e.getValue() != null) {
                change(WidgetEdits.setRefresh(widget, e.getValue()), false);
            }
        });
        return refresh;
    }

    private Component[] linkageSection() {
        Map<String, Object> linkage = widget.get("linkage") instanceof Map<?, ?> m ? WidgetEditorSupport.map(m) : Map.of();
        Checkbox emit = new Checkbox(I18n.t("widget.linkage.emit"), !Boolean.FALSE.equals(linkage.get("emit")));
        emit.setId("widget-linkage-emit");
        Checkbox listen = new Checkbox(I18n.t("widget.linkage.listen"), !Boolean.FALSE.equals(linkage.get("listen")));
        listen.setId("widget-linkage-listen");
        emit.addValueChangeListener(e -> change(WidgetEdits.setLinkage(widget, emit.getValue(), listen.getValue()), false));
        listen.addValueChangeListener(e -> change(WidgetEdits.setLinkage(widget, emit.getValue(), listen.getValue()), false));
        TextField fields = new TextField(I18n.t("widget.linkage.fields"));
        fields.setId("widget-linkage-fields");
        fields.setWidthFull();
        fields.setPlaceholder("region=area");
        fields.setHelperText(I18n.t("widget.linkage.fields.help"));
        fields.setValue(WidgetEdits.linkageFieldsText(widget));
        fields.addValueChangeListener(e -> {
            try {
                change(WidgetEdits.setLinkageFields(widget, e.getValue()), false);
                fields.setInvalid(false);
            } catch (RuntimeException ex) {
                fields.setErrorMessage(I18n.message(ex));
                fields.setInvalid(true);
            }
        });
        return new Component[] {emit, listen, fields, hint(I18n.t("widget.linkage.help"))};
    }

    private Component[] advancedSection(WidgetSchema.Type schema) {
        List<Component> parts = new ArrayList<>();
        Map<String, Object> options = widget.get("options") instanceof Map<?, ?> m ? WidgetEditorSupport.map(m) : Map.of();
        schema.option("maxRows").ifPresent(option -> parts.add(optionField(option, options.get("maxRows"))));
        if ("custom".equals(schema.type())) {
            parts.add(jsonField("option", "widget.custom.option", "widget.custom.help"));
        } else if (schema.chart()) {
            parts.add(jsonField("optionOverride", "widget.override", "widget.override.help"));
        }
        return parts.toArray(Component[]::new);
    }

    private Component jsonField(String field, String labelKey, String helpKey) {
        TextArea text = new TextArea(I18n.t(labelKey));
        text.setId("widget-json-" + field);
        text.setWidthFull();
        text.setMinHeight("180px");
        // 只有输入区用等宽字体（标签、说明保持正常字体）
        text.getElement().executeJs("this.inputElement.style.fontFamily='monospace';"
                + "this.inputElement.style.fontSize='var(--lumo-font-size-s)'");
        text.setHelperText(I18n.t(helpKey));
        Object value = widget.get(field);
        text.setValue(value == null ? "" : WidgetEdits.toJson(value, true));
        Span failure = error("");
        failure.setId("widget-json-" + field + "-error");
        Button apply = new Button(I18n.t("widget.json.apply"), e -> {
            try {
                change(WidgetEdits.setJson(widget, field, text.getValue()), false);
                failure.setText("");
            } catch (RuntimeException ex) {
                failure.setText(I18n.message(ex));
            }
        });
        apply.setId("widget-json-" + field + "-apply");
        apply.addThemeVariants(ButtonVariant.LUMO_SMALL);
        VerticalLayout box = new VerticalLayout(text, apply, failure);
        box.setPadding(false);
        box.setSpacing(false);
        return box;
    }

    /** 由前缀 + 取值拼出的文案键（键清单由 WidgetSchemaTest 校验两份资源文件都有）。 */
    static String label(String prefix, String value) {
        return I18n.t(prefix + value);
    }

    private static Span error(String text) {
        Span span = new Span(text);
        span.getStyle().set("color", "var(--lumo-error-text-color)").set("font-size", "var(--lumo-font-size-s)");
        return span;
    }

    private static Span hint(String text) {
        Span span = new Span(text);
        span.getStyle().set("color", "var(--lumo-secondary-text-color)").set("font-size", "var(--lumo-font-size-s)");
        return span;
    }
}
