package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.checkbox.Checkbox;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.formlayout.FormLayout;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.router.Route;
import org.slackerdb.dbdesk.access.data.ApiForwarder;
import org.slackerdb.dbdesk.access.data.DataServiceClient;
import org.slackerdb.dbdesk.access.data.DataServiceDefinition;
import org.slackerdb.dbdesk.access.data.DataServiceRules;
import org.slackerdb.dbdesk.access.data.ServicePreview;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * 数据服务管理：列出、查找、注册、修改、复制、试调用、注销，从 JSON 加载、保存到服务端、下载定义。
 */
@Route(value = "data-services", layout = MainLayout.class)
public class DataServicesView extends VerticalLayout {

    /** 试调用最多显示的行数（总行数照样显示）。 */
    static final int TEST_ROWS = 200;

    /** 注册对话框的三种用途：新注册、修改（名称/版本/类型不可改）、复制为新服务。 */
    private enum EditorMode { REGISTER, EDIT, COPY }

    private final Grid<DataServiceDefinition> grid = new Grid<>(DataServiceDefinition.class, false);
    private final Span endpoint = new Span();
    private final Span status = new Span(I18n.t("dataService.status.ready"));
    private final HorizontalLayout downloadLinks = new HorizontalLayout();
    private final TextField search = new TextField();
    private final ObjectMapper json = new ObjectMapper();
    private List<DataServiceDefinition> services = List.of();

    private final Button refresh = new Button(I18n.t("common.refresh"));
    private final Button register = new Button(I18n.t("dataService.button.register"));
    private final Button edit = new Button(I18n.t("dataService.button.edit"));
    private final Button copy = new Button(I18n.t("dataService.button.copy"));
    private final Button test = new Button(I18n.t("dataService.button.test"));
    private final Button unregister = new Button(I18n.t("dataService.button.unregister"));
    private final Button load = new Button(I18n.t("dataService.button.loadJson"));
    private final Button save = new Button(I18n.t("dataService.button.saveToServer"));
    private final Button download = new Button(I18n.t("dataService.button.downloadJson"));

    private transient DataServiceClient client;
    private transient ServicePreview previewer;

    public DataServicesView() {
        setSizeFull();
        setPadding(true);
        setSpacing(true);
        I18n.setTitle("nav.dataServices");

        H2 title = new H2(I18n.t("dataService.title"));
        if (!ConnectionManager.current().hasInstanceManagement()) {
            Span guard = new Span(I18n.t("dataService.guard"));
            guard.setId("data-service-guard");
            add(title, guard);
            return;
        }
        endpoint.setId("data-service-endpoint");
        endpoint.setText(ConnectionManager.current().managementUrl());
        status.setId("data-service-status");
        downloadLinks.setId("data-service-downloads");

        configureGrid();
        configureButtons();

        search.setId("data-service-search");
        search.setPlaceholder(I18n.t("dataService.search.placeholder"));
        search.setClearButtonVisible(true);
        search.setValueChangeMode(ValueChangeMode.LAZY);
        search.addValueChangeListener(event -> applySearch());
        search.setWidth("280px");

        HorizontalLayout serviceActions = new HorizontalLayout(refresh, register, edit, copy, test, unregister);
        HorizontalLayout fileActions = new HorizontalLayout(load, save, download);
        HorizontalLayout toolbar = new HorizontalLayout(serviceActions, fileActions, search);
        toolbar.setWidthFull();
        toolbar.setAlignItems(FlexComponent.Alignment.CENTER);
        toolbar.getStyle().set("flex-wrap", "wrap");
        search.getStyle().set("margin-left", "auto");

        add(title,
                new HorizontalLayout(new Span(I18n.t("management.label")), endpoint),
                toolbar,
                status,
                grid,
                downloadLinks);
        setFlexGrow(1, grid);

        updateSelectionButtons();
        refreshList();
    }

    private void configureGrid() {
        grid.setId("data-service-grid");
        grid.setWidthFull();
        grid.setMinHeight("320px");
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);
        // 再点一次已选中的行不取消选中：否则按钮会随之置灰，用户以为功能失效
        ((com.vaadin.flow.component.grid.GridSingleSelectionModel<?>) grid.getSelectionModel())
                .setDeselectAllowed(false);
        grid.addColumn(DataServiceDefinition::serviceType)
                .setHeader(I18n.t("dataService.column.type")).setWidth("80px").setFlexGrow(0);
        grid.addColumn(DataServiceDefinition::serviceName)
                .setHeader(I18n.t("dataService.column.name")).setWidth("180px").setFlexGrow(0).setSortable(true)
                .setResizable(true);
        grid.addColumn(DataServiceDefinition::serviceVersion)
                .setHeader(I18n.t("dataService.column.version")).setWidth("80px").setFlexGrow(0);
        grid.addColumn(DataServiceDefinition::category)
                .setHeader(I18n.t("dataService.column.category")).setWidth("110px").setFlexGrow(0).setSortable(true);
        grid.addColumn(service -> shownDescription(service.description()))
                .setHeader(I18n.t("dataService.column.description")).setWidth("180px").setFlexGrow(0)
                .setResizable(true).setTooltipGenerator(service -> shownDescription(service.description()));
        grid.addColumn(service -> blankIfNoCache(service.snapshotLimit()))
                .setHeader(I18n.t("dataService.column.snapshotLimit")).setWidth("110px").setFlexGrow(0);
        grid.addColumn(DataServiceDefinition::maxExecutionTime)
                .setHeader(I18n.t("dataService.column.maxExecutionTime")).setWidth("110px").setFlexGrow(0);
        grid.addColumn(service -> parametersText(service.parameters()))
                .setHeader(I18n.t("dataService.column.parameters")).setWidth("150px").setFlexGrow(0)
                .setResizable(true).setTooltipGenerator(service -> parametersText(service.parameters()));
        grid.addColumn(DataServiceDefinition::filter)
                .setHeader(I18n.t("dataService.column.filter")).setWidth("160px").setFlexGrow(0)
                .setResizable(true).setTooltipGenerator(DataServiceDefinition::filter);
        grid.addColumn(DataServiceDefinition::sql).setHeader("SQL").setWidth("240px").setFlexGrow(1)
                .setResizable(true).setTooltipGenerator(DataServiceDefinition::sql);
        grid.addColumn(service -> ApiForwarder.callPath(service.serviceVersion(), service.serviceName()))
                .setHeader(I18n.t("dataService.column.path")).setAutoWidth(true).setFlexGrow(0);
        grid.addSelectionListener(event -> updateSelectionButtons());
        // 双击打开试调用：最常用、也不会改动任何东西
        grid.addItemDoubleClickListener(event -> openTestDialog(event.getItem()));
    }

    private void configureButtons() {
        refresh.setId("data-service-refresh");
        refresh.addClickListener(event -> refreshList());

        register.setId("data-service-register");
        register.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        register.addClickListener(event -> openEditor(EditorMode.REGISTER, null));

        edit.setId("data-service-edit");
        edit.addClickListener(event -> withSelection(service -> openEditor(EditorMode.EDIT, service)));

        copy.setId("data-service-copy");
        copy.addClickListener(event -> withSelection(service -> openEditor(EditorMode.COPY, service)));

        test.setId("data-service-test");
        test.addClickListener(event -> withSelection(this::openTestDialog));

        unregister.setId("data-service-unregister");
        unregister.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_TERTIARY);
        unregister.addClickListener(event -> confirmUnregister());

        load.setId("data-service-load");
        load.addClickListener(event -> openLoadDialog());

        save.setId("data-service-save");
        save.addClickListener(event -> saveDefinitions());

        download.setId("data-service-download");
        download.addClickListener(event -> downloadDefinitions());
    }

    private void updateSelectionButtons() {
        boolean selected = grid.asSingleSelect().getValue() != null;
        edit.setEnabled(selected);
        copy.setEnabled(selected);
        test.setEnabled(selected);
        unregister.setEnabled(selected);
    }

    private void withSelection(java.util.function.Consumer<DataServiceDefinition> action) {
        DataServiceDefinition selected = grid.asSingleSelect().getValue();
        if (selected == null) {
            status.setText(I18n.t("dataService.unregister.required"));
            return;
        }
        action.accept(selected);
    }

    private void refreshList() {
        status.setText(I18n.t("common.loading"));
        try {
            services = client().list().stream()
                    .sorted(java.util.Comparator
                            .comparing((DataServiceDefinition s) -> Objects.toString(s.category(), ""))
                            .thenComparing(s -> Objects.toString(s.serviceName(), ""))
                            .thenComparing(s -> Objects.toString(s.serviceVersion(), "")))
                    .toList();
            applySearch();
        } catch (Exception e) {
            services = List.of();
            grid.setItems(List.of());
            status.setText(I18n.t("dataService.error.loadFailed", I18n.message(e)));
        }
        updateSelectionButtons();
    }

    /** 按名称、分类、描述、SQL 过滤（不区分大小写）。 */
    private void applySearch() {
        String needle = search.getValue() == null ? "" : search.getValue().strip().toLowerCase(Locale.ROOT);
        List<DataServiceDefinition> shown = needle.isEmpty() ? services : services.stream()
                .filter(s -> contains(s.serviceName(), needle) || contains(s.category(), needle)
                        || contains(s.description(), needle) || contains(s.sql(), needle))
                .toList();
        grid.setItems(shown);
        if (services.isEmpty()) {
            status.setText(I18n.t("dataService.empty"));
        } else if (shown.size() == services.size()) {
            status.setText(I18n.t("dataService.count", services.size()));
        } else {
            status.setText(I18n.t("dataService.countFiltered", shown.size(), services.size()));
        }
    }

    private static boolean contains(String text, String needle) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(needle);
    }

    // ------------------------------------------------------------ 注册 / 修改 / 复制

    private void openEditor(EditorMode mode, DataServiceDefinition source) {
        Dialog dialog = new Dialog();
        dialog.setId("data-service-editor");
        dialog.setHeaderTitle(I18n.t(switch (mode) {
            case REGISTER -> "dataService.register.title";
            case EDIT -> "dataService.edit.title";
            case COPY -> "dataService.copy.title";
        }));
        dialog.setWidth("820px");

        TextField name = new TextField(I18n.t("dataService.field.name"));
        name.setId("data-service-name");
        TextField version = new TextField(I18n.t("dataService.field.version"));
        version.setId("data-service-version");
        ComboBox<String> type = new ComboBox<>(I18n.t("dataService.field.type"));
        type.setId("data-service-type");
        type.setItems("GET", "POST");
        type.setValue("GET");
        type.setHelperText(I18n.t("dataService.help.type"));
        TextField category = new TextField(I18n.t("dataService.field.category"));
        category.setId("data-service-category");
        category.setHelperText(I18n.t("dataService.help.category"));
        TextField searchPath = new TextField(I18n.t("dataService.field.searchPath"));
        searchPath.setId("data-service-search-path");
        searchPath.setHelperText(I18n.t("dataService.help.searchPath"));
        TextField snapshotLimit = new TextField(I18n.t("dataService.field.snapshotLimit"));
        snapshotLimit.setId("data-service-snapshot-limit");
        snapshotLimit.setPlaceholder("30 minutes");
        snapshotLimit.setHelperText(I18n.t("dataService.help.snapshotLimit"));
        TextField maxExecutionTime = new TextField(I18n.t("dataService.field.maxExecutionTime"));
        maxExecutionTime.setId("data-service-max-execution-time");
        maxExecutionTime.setHelperText(I18n.t("dataService.help.maxExecutionTime"));

        TextArea sql = new TextArea("SQL");
        sql.setId("data-service-sql");
        sql.setWidthFull();
        sql.setMinHeight("150px");
        sql.setHelperText(I18n.t("dataService.help.sql"));
        sql.getStyle().set("font-family", "var(--lumo-font-family-monospace, monospace)");
        TextArea filter = new TextArea(I18n.t("dataService.field.filter"));
        filter.setId("data-service-filter");
        filter.setWidthFull();
        filter.setPlaceholder("status IN ('paid','shipped') ORDER BY created_at DESC LIMIT 100");
        filter.setHelperText(I18n.t("dataService.help.filter"));
        TextArea description = new TextArea(I18n.t("dataService.field.description"));
        description.setId("data-service-description");
        description.setWidthFull();
        TextArea parameters = new TextArea(I18n.t("dataService.field.parameters"));
        parameters.setId("data-service-parameters");
        parameters.setWidthFull();
        parameters.setMinHeight("100px");
        parameters.setPlaceholder("[{\"name\":\"userId\",\"type\":\"integer\",\"description\":\"User id\",\"defaultValue\":\"1\"}]");
        parameters.setHelperText(I18n.t("dataService.help.parameters"));
        parameters.getStyle().set("font-family", "var(--lumo-font-family-monospace, monospace)");
        Button detect = new Button(I18n.t("dataService.button.detectParameters"));
        detect.setId("data-service-detect-parameters");
        detect.addThemeVariants(ButtonVariant.LUMO_SMALL);
        Span dialogStatus = new Span();
        dialogStatus.setId("data-service-dialog-status");
        dialogStatus.getStyle().set("color", "var(--lumo-error-text-color)");

        if (source != null) {
            name.setValue(Objects.toString(source.serviceName(), ""));
            version.setValue(Objects.toString(source.serviceVersion(), ""));
            type.setValue(source.serviceType() == null ? "GET" : source.serviceType().toUpperCase(Locale.ROOT));
            category.setValue(Objects.toString(source.category(), ""));
            searchPath.setValue(Objects.toString(source.searchPath(), ""));
            snapshotLimit.setValue(blankIfNoCache(source.snapshotLimit()));
            maxExecutionTime.setValue(Objects.toString(source.maxExecutionTime(), ""));
            sql.setValue(Objects.toString(source.sql(), ""));
            filter.setValue(Objects.toString(source.filter(), ""));
            description.setValue(shownDescription(source.description()));
            parameters.setValue(parametersJson(source.parameters()));
        }
        if (mode == EditorMode.EDIT) {
            name.setReadOnly(true);
            version.setReadOnly(true);
            type.setReadOnly(true);
        } else if (mode == EditorMode.COPY) {
            version.setValue(nextVersion(version.getValue()));
        }

        detect.addClickListener(event -> {
            try {
                parameters.setValue(DataServiceRules.mergeDetectedParameters(sql.getValue(), parameters.getValue()));
                dialogStatus.setText("");
            } catch (RuntimeException e) {
                dialogStatus.setText(I18n.t("dataService.error.parametersNotArray"));
            }
        });

        Button submit = new Button(I18n.t(mode == EditorMode.EDIT
                ? "dataService.button.saveChanges" : "dataService.button.register"), event -> {
            String problem = firstProblem(name, version, category, sql, snapshotLimit, maxExecutionTime);
            if (problem != null) {
                dialogStatus.setText(problem);
                return;
            }
            try {
                List<DataServiceDefinition.Parameter> parsed = parseParameters(parameters.getValue());
                DataServiceDefinition definition = new DataServiceDefinition(
                        name.getValue().strip(), version.getValue().strip(), category.getValue().strip(),
                        type.getValue(), sql.getValue(), description.getValue(), searchPath.getValue().strip(),
                        filter.getValue(), snapshotLimit.getValue().strip(), maxExecutionTime.getValue().strip(),
                        parsed);
                if (mode == EditorMode.EDIT) {
                    client().replace(source, definition);
                } else {
                    client().register(definition);
                }
                dialog.close();
                refreshList();
                select(definition);
                // 刷新列表会改写状态行，成功提示要放在它之后
                status.setText(I18n.t(mode == EditorMode.EDIT ? "dataService.status.updated"
                        : "dataService.status.registered", definition.serviceName() + "@" + definition.serviceVersion()));
            } catch (Exception e) {
                dialogStatus.setText(I18n.t(mode == EditorMode.EDIT
                        ? "dataService.error.updateFailed" : "dataService.error.registerFailed", I18n.message(e)));
            }
        });
        submit.setId("data-service-submit");
        submit.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        Button cancel = new Button(I18n.t("common.cancel"), event -> dialog.close());
        cancel.setId("data-service-cancel");

        FormLayout identity = new FormLayout(name, version, type, category, searchPath, snapshotLimit,
                maxExecutionTime);
        identity.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1),
                new FormLayout.ResponsiveStep("600px", 3));

        VerticalLayout body = new VerticalLayout(identity, sql, detect, parameters, filter, description);
        body.setPadding(false);
        if (mode == EditorMode.EDIT) {
            Span note = new Span(I18n.t("dataService.edit.note"));
            note.setId("data-service-edit-note");
            note.getStyle().set("font-size", "var(--lumo-font-size-s)")
                    .set("color", "var(--lumo-secondary-text-color)");
            body.addComponentAsFirst(note);
        }
        dialog.add(body);
        // 错误放在底栏：表单很长，放在正文末尾会被滚出视野
        dialogStatus.getStyle().set("margin-right", "auto").set("font-size", "var(--lumo-font-size-s)");
        dialog.getFooter().add(dialogStatus, cancel, submit);
        dialog.open();
    }

    /** 表单里的第一个问题（已翻译）；没有问题返回 null。 */
    private static String firstProblem(TextField name, TextField version, TextField category, TextArea sql,
                                       TextField snapshotLimit, TextField maxExecutionTime) {
        String[] keys = {
                DataServiceRules.checkName(name.getValue()),
                DataServiceRules.checkVersion(version.getValue()),
                DataServiceRules.checkCategory(category.getValue()),
                DataServiceRules.checkSql(sql.getValue()),
                DataServiceRules.checkSnapshotLimit(snapshotLimit.getValue()),
                DataServiceRules.checkMaxExecutionTime(maxExecutionTime.getValue()),
        };
        for (String key : keys) {
            if (key != null) {
                return I18n.t(key);
            }
        }
        return null;
    }

    /** 服务端把没写描述的服务记成 {@code NO DESCRIPTION.}，界面上留空。 */
    private static String shownDescription(String description) {
        return description == null || "NO DESCRIPTION.".equals(description) ? "" : description;
    }

    /** 服务端列表把"不缓存"写成 {@code 0 seconds}；界面上留空更清楚。 */
    private static String blankIfNoCache(String snapshotLimit) {
        if (snapshotLimit == null || snapshotLimit.isBlank() || snapshotLimit.strip().startsWith("0 ")) {
            return "";
        }
        return snapshotLimit;
    }

    /** 复制为新服务时的建议版本：末尾数字加一（1.0 → 1.1，2 → 3），否则原样。 */
    static String nextVersion(String version) {
        if (version == null) {
            return "";
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern.compile("^(.*?)(\\d+)$").matcher(version);
        if (!matcher.matches()) {
            return version;
        }
        return matcher.group(1) + (Long.parseLong(matcher.group(2)) + 1);
    }

    private void select(DataServiceDefinition definition) {
        grid.getListDataView().getItems()
                .filter(s -> Objects.equals(s.serviceName(), definition.serviceName())
                        && Objects.equals(s.serviceVersion(), definition.serviceVersion())
                        && Objects.equals(s.serviceType(), definition.serviceType()))
                .findFirst()
                .ifPresent(s -> grid.asSingleSelect().setValue(s));
    }

    // ------------------------------------------------------------ 试调用

    private void openTestDialog(DataServiceDefinition service) {
        Dialog dialog = new Dialog();
        dialog.setId("data-service-test-dialog");
        dialog.setHeaderTitle(I18n.t("dataService.test.title", service.serviceName()));
        dialog.setWidth("960px");

        String baseUrl = ConnectionManager.current().managementUrl();
        Span call = new Span(service.serviceType() + "  "
                + ApiForwarder.callPath(service.serviceVersion(), service.serviceName()));
        call.setId("data-service-test-call");
        call.getStyle().set("font-family", "var(--lumo-font-family-monospace, monospace)");

        Map<String, String> declared = DataServiceRules.callParameters(service);
        Map<String, TextField> inputs = new LinkedHashMap<>();
        FormLayout parameterForm = new FormLayout();
        parameterForm.setResponsiveSteps(new FormLayout.ResponsiveStep("0", 1),
                new FormLayout.ResponsiveStep("500px", 3));
        declared.forEach((parameter, defaultValue) -> {
            TextField input = new TextField(parameter);
            input.setId("data-service-test-param-" + parameter);
            if (defaultValue != null && !defaultValue.isEmpty()) {
                input.setPlaceholder(defaultValue);
                input.setHelperText(I18n.t("dataService.test.default", defaultValue));
            } else {
                input.setHelperText(I18n.t("dataService.test.required"));
            }
            inputs.put(parameter, input);
            parameterForm.add(input);
        });
        Span noParameters = new Span(I18n.t("dataService.test.noParameters"));
        noParameters.setVisible(declared.isEmpty());

        Checkbox bypassCache = new Checkbox(I18n.t("dataService.test.bypassCache"));
        bypassCache.setId("data-service-test-bypass-cache");
        bypassCache.setValue(true);

        TextField curl = new TextField(I18n.t("dataService.test.curl"));
        curl.setId("data-service-test-curl");
        curl.setReadOnly(true);
        curl.setWidthFull();
        Runnable updateCurl = () -> curl.setValue(DataServiceRules.curl(baseUrl, service, values(inputs),
                bypassCache.getValue()));
        inputs.values().forEach(input -> {
            input.setValueChangeMode(ValueChangeMode.EAGER);
            input.addValueChangeListener(e -> updateCurl.run());
        });
        bypassCache.addValueChangeListener(e -> updateCurl.run());
        updateCurl.run();

        Div result = new Div();
        result.setId("data-service-test-result");
        result.setWidthFull();

        Button run = new Button(I18n.t("dataService.button.run"), event -> {
            Map<String, String> headers = bypassCache.getValue() ? Map.of("snapshotLimit", "0") : Map.of();
            ServicePreview.Result outcome = previewer().fetch(baseUrl, service.serviceType(),
                    service.serviceVersion(), service.serviceName(), values(inputs), headers, TEST_ROWS);
            result.removeAll();
            result.add(resultView(outcome));
        });
        run.setId("data-service-test-run");
        run.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        Button close = new Button(I18n.t("common.close"), event -> dialog.close());

        VerticalLayout body = new VerticalLayout(call, noParameters, parameterForm, bypassCache, curl, result);
        body.setPadding(false);
        dialog.add(body);
        dialog.getFooter().add(close, run);
        dialog.open();
    }

    private static Map<String, String> values(Map<String, TextField> inputs) {
        Map<String, String> values = new LinkedHashMap<>();
        inputs.forEach((name, input) -> values.put(name, input.getValue()));
        return values;
    }

    private static Component resultView(ServicePreview.Result outcome) {
        if (!outcome.ok()) {
            Span failure = new Span(I18n.t("dataService.test.failed", outcome.error(), outcome.millis()));
            failure.setId("data-service-test-error");
            failure.getStyle().set("color", "var(--lumo-error-text-color)").set("white-space", "pre-wrap");
            return failure;
        }
        String info = I18n.t(outcome.cached() ? "dataService.test.infoCached" : "dataService.test.info",
                outcome.totalRows(), outcome.columns().size(), outcome.millis());
        if (outcome.totalRows() > outcome.rows().size()) {
            info += I18n.t("dataService.test.truncated", outcome.rows().size());
        }
        Span summary = new Span(info);
        summary.setId("data-service-test-info");
        Grid<List<Object>> rows = new Grid<>();
        rows.setId("data-service-test-grid");
        rows.addThemeName("compact");
        rows.setHeight("280px");
        rows.setWidthFull();
        for (int i = 0; i < outcome.columns().size(); i++) {
            int index = i;
            rows.addColumn(row -> Objects.toString(row.get(index), ""))
                    .setHeader(outcome.columns().get(i) + " · " + outcome.types().get(i))
                    .setAutoWidth(true).setResizable(true);
        }
        rows.setItems(outcome.rows());
        VerticalLayout box = new VerticalLayout(summary, rows);
        box.setPadding(false);
        return box;
    }

    // ------------------------------------------------------------ 文件

    private void openLoadDialog() {
        Dialog dialog = new Dialog();
        dialog.setHeaderTitle(I18n.t("dataService.load.title"));
        Span dialogStatus = new Span(I18n.t("dataService.load.hint"));
        dialogStatus.setId("data-service-load-status");

        Upload upload = new Upload(event -> {
            try (var in = event.getInputStream()) {
                String raw = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                DataServiceClient.LoadResult result = client().load(raw);
                dialog.close();
                refreshList();
                status.setText(loadSummary(result));
            } catch (IOException e) {
                dialogStatus.setText(I18n.t("dataService.error.readFileFailed", I18n.message(e)));
            } catch (Exception e) {
                dialogStatus.setText(I18n.t("dataService.error.loadJsonFailed", I18n.message(e)));
            }
        });
        upload.setId("data-service-upload");
        UploadTexts.apply(upload, dialogStatus::setText);
        upload.setMaxFiles(1);
        upload.setAcceptedFileExtensions(".service", ".json");
        upload.setMaxFileSize(20 * 1024 * 1024);

        Button close = new Button(I18n.t("common.close"), event -> dialog.close());
        dialog.add(new VerticalLayout(dialogStatus, upload, new HorizontalLayout(close)));
        dialog.open();
    }

    private static String loadSummary(DataServiceClient.LoadResult result) {
        if (result.loaded() == null) {
            return I18n.t("dataService.status.loadedJson");
        }
        if (result.skipped().isEmpty()) {
            return I18n.t("dataService.status.loadedCount", result.loaded());
        }
        return I18n.t("dataService.status.loadedSkipped", result.loaded(), result.skipped().size(),
                String.join("; ", result.skipped()));
    }

    private void saveDefinitions() {
        try {
            DataServiceClient.SaveResult result = client().save();
            status.setText(result.savedPath() == null
                    ? I18n.t("dataService.status.saved")
                    : I18n.t("dataService.status.savedTo", result.savedPath()));
        } catch (Exception e) {
            status.setText(I18n.t("dataService.error.saveFailed", I18n.message(e)));
        }
    }

    private void downloadDefinitions() {
        try {
            byte[] payload = client().download();
            downloadLinks.removeAll();
            downloadLinks.add(DownloadSupport.anchor("services.json", payload));
            status.setText(I18n.t("dataService.status.downloadReady", payload.length));
        } catch (Exception e) {
            status.setText(I18n.t("dataService.error.downloadFailed", I18n.message(e)));
        }
    }

    private void confirmUnregister() {
        DataServiceDefinition selected = grid.asSingleSelect().getValue();
        if (selected == null) {
            status.setText(I18n.t("dataService.unregister.required"));
            return;
        }
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader(I18n.t("dataService.unregister.title"));
        dialog.setText(I18n.t("dataService.unregister.text",
                selected.serviceType() + " " + selected.serviceName() + "@" + selected.serviceVersion()));
        dialog.setCancelable(true);
        dialog.setCancelText(I18n.t("common.cancel"));
        dialog.setConfirmText(I18n.t("dataService.button.unregister"));
        dialog.setConfirmButtonTheme("error primary");
        dialog.addConfirmListener(event -> {
            try {
                client().unregister(selected.serviceName(), selected.serviceVersion(), selected.serviceType());
                refreshList();
                status.setText(I18n.t("dataService.status.unregistered", selected.serviceName()));
            } catch (Exception e) {
                status.setText(I18n.t("dataService.error.unregisterFailed", I18n.message(e)));
            }
        });
        dialog.open();
    }

    // ------------------------------------------------------------ 参数 JSON

    private List<DataServiceDefinition.Parameter> parseParameters(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = json.readTree(text);
            if (!root.isArray()) {
                throw new IllegalArgumentException(I18n.t("dataService.error.parametersNotArray"));
            }
            List<DataServiceDefinition.Parameter> result = new ArrayList<>();
            for (JsonNode item : root) {
                if (!item.isObject() || item.path("name").asString("").isBlank()) {
                    throw new IllegalArgumentException(I18n.t("dataService.error.parametersNotArray"));
                }
                result.add(new DataServiceDefinition.Parameter(
                        item.path("name").asString(null),
                        item.path("defaultValue").isNull() ? null : item.path("defaultValue").asString(null),
                        optionalText(item, "type"),
                        optionalText(item, "description")));
            }
            return result;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(
                    I18n.t("dataService.error.parametersInvalid", I18n.message(e)), e);
        }
    }

    private static String optionalText(JsonNode item, String field) {
        JsonNode value = item.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return null;
        }
        String text = value.asString("");
        return text.isBlank() ? null : text.trim();
    }

    private String parametersJson(List<DataServiceDefinition.Parameter> parameters) {
        if (parameters == null || parameters.isEmpty()) {
            return "";
        }
        List<Map<String, String>> items = new ArrayList<>();
        for (DataServiceDefinition.Parameter parameter : parameters) {
            Map<String, String> item = new LinkedHashMap<>();
            item.put("name", parameter.name());
            if (parameter.defaultValue() != null) {
                item.put("defaultValue", parameter.defaultValue());
            }
            if (parameter.type() != null) {
                item.put("type", parameter.type());
            }
            if (parameter.description() != null) {
                item.put("description", parameter.description());
            }
            items.add(item);
        }
        return json.writerWithDefaultPrettyPrinter().writeValueAsString(items);
    }

    private static String parametersText(List<DataServiceDefinition.Parameter> parameters) {
        if (parameters == null || parameters.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (DataServiceDefinition.Parameter parameter : parameters) {
            parts.add(parameter.name() + (parameter.type() == null ? "" : ":" + parameter.type())
                    + (parameter.defaultValue() == null ? "" : "=" + parameter.defaultValue()));
        }
        return String.join(", ", parts);
    }

    private DataServiceClient client() {
        if (client == null) {
            client = new DataServiceClient(ConnectionManager.current().managementUrl());
        }
        return client;
    }

    private ServicePreview previewer() {
        if (previewer == null) {
            previewer = new ServicePreview();
        }
        return previewer;
    }

    @Override
    protected void onDetach(com.vaadin.flow.component.DetachEvent detachEvent) {
        super.onDetach(detachEvent);
        if (client != null) {
            client.close();
            client = null;
        }
    }

    /** 测试用。 */
    public int serviceCount() {
        return (int) grid.getListDataView().getItems().count();
    }
}
