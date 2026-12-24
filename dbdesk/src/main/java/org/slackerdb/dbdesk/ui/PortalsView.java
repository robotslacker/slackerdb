package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.grid.GridVariant;
import com.vaadin.flow.component.grid.dnd.GridDropMode;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.component.treegrid.TreeGrid;
import com.vaadin.flow.data.provider.hierarchy.HierarchicalDataProvider.HierarchyFormat;
import com.vaadin.flow.data.provider.hierarchy.TreeData;
import com.vaadin.flow.data.provider.hierarchy.TreeDataProvider;
import com.vaadin.flow.data.value.ValueChangeMode;
import com.vaadin.flow.router.BeforeLeaveEvent;
import com.vaadin.flow.router.BeforeLeaveObserver;
import com.vaadin.flow.router.Route;
import org.slackerdb.dbdesk.access.dashboard.Dashboard;
import org.slackerdb.dbdesk.access.dashboard.DashboardStore;
import org.slackerdb.dbdesk.access.portal.MenuEdits;
import org.slackerdb.dbdesk.access.portal.Portal;
import org.slackerdb.dbdesk.access.portal.Portal.MenuItem;
import org.slackerdb.dbdesk.access.portal.PortalStore;
import org.slackerdb.dbdesk.i18n.LocalizedException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * 门户设计器（D6）：左侧门户列表；右侧名称/标题、菜单树设计器、发布。
 *
 * <ul>
 *   <li><b>菜单树</b>：添加页面/分组、删除、上移/下移、升级/降级、拖动排序（拖到行上方/下方 = 前/后，
 *       拖到分组上 = 放进分组）；选中节点后在右侧改名、为页面选仪表板。编辑规则在
 *       {@link MenuEdits}（纯函数），不合法的操作就地提示、菜单不变。</li>
 *   <li><b>检查</b>：未绑定仪表板的页面、仪表板已删除、空分组、超过 3 级——只提示，不阻止保存与发布。</li>
 *   <li><b>保存</b>是显式的，有"未保存"标记；切换门户、新建、离开页面前确认。"定义 JSON"对话框保留为高级入口。</li>
 *   <li><b>发布</b> = 配置访问地址 {@code /p/{path}}（有未保存改动时先保存）；撤销发布 = 清空，原地址立即失效。
 *       "预览"按已保存的版本打开 {@code /portal-preview/{id}}，未发布也能看。不做访问控制。</li>
 * </ul>
 */
@Route(value = "portals", layout = MainLayout.class)
public class PortalsView extends HorizontalLayout implements BeforeLeaveObserver {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PortalStore portals = PortalStore.defaultStore();
    private final DashboardStore dashboards = DashboardStore.defaultStore();

    private final Grid<Portal> list = new Grid<>(Portal.class, false);
    private final TextField filter = new TextField();
    private final TextField name = new TextField(I18n.t("portal.name"));
    private final TextField title = new TextField(I18n.t("portal.pageTitle"));
    private final TreeGrid<MenuItem> tree = new TreeGrid<>();
    private final TextField nodeLabel = new TextField(I18n.t("portal.node.label"));
    private final ComboBox<Dashboard> nodeDashboard = new ComboBox<>(I18n.t("portal.node.dashboard"));
    private final Span nodeHint = new Span();
    private final Div problems = new Div();
    private final TextField publishPath = new TextField(I18n.t("portal.publishPath"));
    private final Anchor link = new Anchor();
    private final Anchor preview = new Anchor();
    private final Span state = new Span();
    private final Span legacy = new Span();
    private final Button purgeLegacy = new Button(I18n.t("portal.legacy.purge"));
    private final Span dirtyMark = new Span();
    private final Span status = new Span(I18n.t("portal.status.ready"));

    private final Button create = new Button(I18n.t("common.create"));
    private final Button save = new Button(I18n.t("common.save"));
    private final Button remove = new Button(I18n.t("common.delete"));
    private final Button editJson = new Button(I18n.t("portal.menu.json"));
    private final Button addPage = new Button(I18n.t("portal.menu.addPage"), VaadinIcon.FILE.create());
    private final Button addGroup = new Button(I18n.t("portal.menu.addGroup"), VaadinIcon.FOLDER.create());
    private final Button up = new Button(VaadinIcon.ARROW_UP.create());
    private final Button down = new Button(VaadinIcon.ARROW_DOWN.create());
    private final Button outdent = new Button(VaadinIcon.OUTDENT.create());
    private final Button indent = new Button(VaadinIcon.INDENT.create());
    private final Button deleteNode = new Button(VaadinIcon.TRASH.create());
    private final Button publish = new Button(I18n.t("portal.publish"));
    private final Button unpublish = new Button(I18n.t("portal.unpublish"));
    private final Button copy = new Button(I18n.t("portal.copyLink"), VaadinIcon.COPY.create());

    private Portal current;
    private List<MenuItem> menu = List.of();
    private String selectedId;
    private String draggedId;
    private Map<String, Dashboard> dashboardsById = Map.of();
    private boolean dirty;
    private boolean loading;

    public PortalsView() {
        I18n.setTitle("nav.portals");
        setSizeFull();
        setPadding(true);
        setSpacing(true);

        VerticalLayout left = new VerticalLayout();
        left.setWidth("280px");
        left.setHeightFull();
        left.setPadding(false);
        H2 heading = new H2(I18n.t("nav.portals"));
        heading.getStyle().set("margin", "0");
        create.setId("portal-new");
        create.addClickListener(event -> confirmDiscard(this::createPortal));
        filter.setId("portal-filter");
        filter.setPlaceholder(I18n.t("portal.filter"));
        filter.setClearButtonVisible(true);
        filter.setWidthFull();
        filter.setValueChangeMode(ValueChangeMode.LAZY);
        filter.addValueChangeListener(e -> reload());
        list.setId("portal-list");
        list.addColumn(Portal::name).setHeader(I18n.t("portal.column.name"));
        list.addColumn(portal -> portal.published() ? "/p/" + portal.publishPath() : I18n.t("portal.unpublished"))
                .setHeader(I18n.t("portal.column.address")).setAutoWidth(true);
        list.asSingleSelect().addValueChangeListener(event -> {
            Portal target = event.getValue();
            if (event.isFromClient() && target != null && (current == null || !target.id().equals(current.id()))) {
                confirmDiscard(() -> open(target));
            }
        });
        legacy.setId("portal-legacy");
        legacy.getStyle().set("color", "var(--lumo-secondary-text-color)").set("font-size", "var(--lumo-font-size-s)");
        purgeLegacy.setId("portal-legacy-purge");
        purgeLegacy.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        purgeLegacy.addClickListener(event -> {
            status.setText(I18n.t("portal.legacy.purged", portals.purgeLegacy()));
            reload();
        });
        left.add(heading, create, filter, list, legacy, purgeLegacy);
        left.setFlexGrow(1, list);

        // ---- 名称与保存
        name.setId("portal-name");
        title.setId("portal-page-title");
        name.addValueChangeListener(e -> markDirty(e.isFromClient()));
        title.addValueChangeListener(e -> markDirty(e.isFromClient()));
        save.setId("portal-save");
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        save.addClickListener(event -> saveCurrent());
        remove.setId("portal-delete");
        remove.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_TERTIARY);
        remove.addClickListener(event -> confirmDelete());
        editJson.setId("portal-menu-json");
        editJson.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        editJson.addClickListener(event -> openJsonDialog());
        preview.setId("portal-preview");
        preview.setText(I18n.t("portal.preview"));
        preview.setTarget("_blank");
        dirtyMark.setId("portal-dirty");
        dirtyMark.getStyle().set("color", "var(--lumo-warning-text-color, #b9770e)").set("font-size", "var(--lumo-font-size-s)");
        HorizontalLayout header = new HorizontalLayout(name, title, save, preview, editJson, remove);
        header.setAlignItems(Alignment.BASELINE);
        header.setWrap(true);

        // ---- 菜单树
        H3 menuHeading = new H3(I18n.t("portal.menu"));
        menuHeading.getStyle().set("margin", "0");
        addPage.setId("portal-add-page");
        addPage.addClickListener(e -> addNode(false));
        addGroup.setId("portal-add-group");
        addGroup.addClickListener(e -> addNode(true));
        configureNodeButton(up, "portal-node-up", "portal.menu.up", () -> MenuEdits.moveUp(menu, selectedId));
        configureNodeButton(down, "portal-node-down", "portal.menu.down", () -> MenuEdits.moveDown(menu, selectedId));
        configureNodeButton(outdent, "portal-node-outdent", "portal.menu.outdent", () -> MenuEdits.outdent(menu, selectedId));
        configureNodeButton(indent, "portal-node-indent", "portal.menu.indent", () -> MenuEdits.indent(menu, selectedId));
        deleteNode.setId("portal-node-delete");
        deleteNode.setTooltipText(I18n.t("portal.menu.delete"));
        deleteNode.getElement().setAttribute("aria-label", I18n.t("portal.menu.delete"));
        deleteNode.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_TERTIARY);
        deleteNode.addClickListener(e -> {
            String removed = selectedId;
            if (removed != null && edit(() -> MenuEdits.remove(menu, removed))) {
                select(null);
            }
        });
        HorizontalLayout menuTools = new HorizontalLayout(addPage, addGroup, up, down, outdent, indent, deleteNode);
        menuTools.setSpacing(false);
        menuTools.getStyle().set("gap", "var(--lumo-space-xs)").set("flex-wrap", "wrap");

        configureTree();

        nodeLabel.setId("portal-node-label");
        nodeLabel.setWidthFull();
        nodeLabel.addValueChangeListener(e -> {
            if (e.isFromClient() && selectedId != null) {
                edit(() -> MenuEdits.rename(menu, selectedId, e.getValue()));
            }
        });
        nodeDashboard.setId("portal-node-dashboard");
        nodeDashboard.setWidthFull();
        nodeDashboard.setItemLabelGenerator(Dashboard::name);
        nodeDashboard.setClearButtonVisible(true);
        nodeDashboard.addValueChangeListener(e -> {
            if (!e.isFromClient() || selectedId == null) {
                return;
            }
            String id = selectedId;
            Dashboard chosen = e.getValue();
            edit(() -> {
                List<MenuItem> next = MenuEdits.setDashboard(menu, id, chosen == null ? null : chosen.id());
                // 还是默认名字的新页面：顺手用仪表板名做菜单名
                MenuItem item = MenuEdits.find(next, id).orElseThrow();
                if (chosen != null && I18n.t("portal.newPage").equals(item.label())) {
                    next = MenuEdits.rename(next, id, chosen.name());
                }
                return next;
            });
            MenuEdits.find(menu, id).ifPresent(item -> nodeLabel.setValue(item.label()));
        });
        nodeHint.setId("portal-node-hint");
        nodeHint.getStyle().set("color", "var(--lumo-secondary-text-color)").set("font-size", "var(--lumo-font-size-s)");
        VerticalLayout nodeForm = new VerticalLayout(nodeLabel, nodeDashboard, nodeHint);
        nodeForm.setPadding(false);
        nodeForm.setWidth("300px");
        problems.setId("portal-problems");
        problems.getStyle().set("font-size", "var(--lumo-font-size-s)").set("color", "var(--lumo-warning-text-color, #b9770e)")
                .set("white-space", "pre-line");

        HorizontalLayout menuArea = new HorizontalLayout(tree, nodeForm);
        menuArea.setWidthFull();
        menuArea.setFlexGrow(1, tree);

        // ---- 发布
        publishPath.setId("portal-publish-path");
        publishPath.setPrefixComponent(new Span("/p/"));
        publishPath.setHelperText(I18n.t("portal.publishPath.help"));
        publish.setId("portal-publish");
        publish.addClickListener(event -> publishCurrent());
        unpublish.setId("portal-unpublish");
        unpublish.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_TERTIARY);
        unpublish.addClickListener(event -> unpublishCurrent());
        link.setId("portal-link");
        link.setTarget("_blank");
        copy.setId("portal-copy");
        copy.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        copy.addClickListener(event -> copyLink());
        state.setId("portal-state");
        status.setId("portal-status");

        HorizontalLayout publishRow = new HorizontalLayout(publishPath, publish, unpublish);
        publishRow.setAlignItems(Alignment.BASELINE);
        HorizontalLayout linkRow = new HorizontalLayout(state, link, copy);
        linkRow.setAlignItems(Alignment.BASELINE);
        VerticalLayout right = new VerticalLayout(header, menuHeading, menuTools, menuArea, problems,
                new H3(I18n.t("portal.publishing")), publishRow, linkRow, new HorizontalLayout(dirtyMark, status));
        right.setPadding(false);
        add(left, right);
        setFlexGrow(1, right);
        reload();
        showEditor(false);
    }

    private void configureTree() {
        tree.setId("portal-menu-tree");
        tree.setHeight("320px");
        tree.addThemeVariants(GridVariant.LUMO_COMPACT, GridVariant.LUMO_ROW_STRIPES);
        tree.addComponentHierarchyColumn(item -> {
            Span icon = new Span((item.group() ? VaadinIcon.FOLDER : VaadinIcon.FILE).create());
            Span label = new Span(item.label());
            HorizontalLayout cell = new HorizontalLayout(icon, label);
            cell.setSpacing(false);
            cell.getStyle().set("gap", "6px");
            cell.getElement().setAttribute("data-menu-id", item.id());
            return cell;
        }).setHeader(I18n.t("portal.menu.column.label")).setFlexGrow(2);
        tree.addColumn(this::dashboardText).setHeader(I18n.t("portal.menu.column.dashboard")).setFlexGrow(1);
        // 再点一次选中行不取消选中：否则"添加"会意外落到顶层
        ((com.vaadin.flow.component.grid.GridSingleSelectionModel<MenuItem>) tree.getSelectionModel()).setDeselectAllowed(false);
        tree.asSingleSelect().addValueChangeListener(e -> {
            if (e.isFromClient()) {
                select(e.getValue() == null ? null : e.getValue().id());
            }
        });
        // 拖动排序：行的上/下半部 = 放到前/后；拖到分组上 = 放进分组末尾；拖到空白 = 顶层末尾
        tree.setRowsDraggable(true);
        tree.setDropMode(GridDropMode.ON_TOP_OR_BETWEEN);
        tree.addDragStartListener(e -> draggedId = e.getDraggedItems().stream().findFirst().map(MenuItem::id).orElse(null));
        tree.addDragEndListener(e -> draggedId = null);
        tree.addDropListener(e -> {
            String moving = draggedId;
            if (moving == null) {
                return;
            }
            Optional<MenuItem> target = e.getDropTargetItem();
            if (target.isEmpty()) {
                if (!menu.isEmpty()) {
                    edit(() -> MenuEdits.move(menu, moving, menu.get(menu.size() - 1).id(), MenuEdits.Position.AFTER));
                }
            } else {
                MenuItem on = target.get();
                MenuEdits.Position position = switch (e.getDropLocation()) {
                    case ABOVE -> MenuEdits.Position.BEFORE;
                    case BELOW -> MenuEdits.Position.AFTER;
                    default -> on.group() ? MenuEdits.Position.INSIDE : MenuEdits.Position.AFTER;
                };
                edit(() -> MenuEdits.move(menu, moving, on.id(), position));
            }
            select(moving);
        });
    }

    private void configureNodeButton(Button button, String id, String key, Supplier<List<MenuItem>> change) {
        button.setId(id);
        button.setTooltipText(I18n.t(key));
        button.getElement().setAttribute("aria-label", I18n.t(key));
        button.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        button.addClickListener(e -> {
            if (selectedId != null) {
                edit(change);
            }
        });
    }

    private String dashboardText(MenuItem item) {
        if (item.group()) {
            return item.children().isEmpty() ? I18n.t("portal.problem.short.emptyGroup") : "";
        }
        if (item.dashboardId() == null) {
            return I18n.t("portal.problem.short.noDashboard");
        }
        Dashboard dashboard = dashboardsById.get(item.dashboardId());
        return dashboard == null ? I18n.t("portal.problem.short.missingDashboard") : dashboard.name();
    }

    // ------------------------------------------------------------ 列表与打开

    private void reload() {
        try {
            String text = filter.getValue().strip().toLowerCase(Locale.ROOT);
            list.setItems(portals.all().stream()
                    .filter(p -> text.isEmpty() || p.name().toLowerCase(Locale.ROOT).contains(text)).toList());
            if (current != null) {
                list.select(current);
            }
            int legacyCount = portals.legacyIds().size();
            legacy.setText(legacyCount == 0 ? "" : I18n.t("portal.legacy.ignored", legacyCount));
            purgeLegacy.setVisible(legacyCount > 0);
            Map<String, Dashboard> byId = new LinkedHashMap<>();
            dashboards.all().forEach(d -> byId.put(d.id(), d));
            dashboardsById = byId;
            nodeDashboard.setItems(byId.values());
        } catch (RuntimeException e) {
            status.setText(I18n.t("portal.error.load", I18n.message(e)));
        }
    }

    private void showEditor(boolean visible) {
        for (var component : List.of(name, title, publishPath, nodeLabel)) {
            component.setEnabled(visible);
        }
        for (Button button : List.of(save, remove, publish, editJson, addPage, addGroup)) {
            button.setEnabled(visible);
        }
        tree.setEnabled(visible);
        preview.setEnabled(visible);
        preview.setVisible(visible);
        unpublish.setEnabled(visible && current != null && current.published());
        updateNodeForm();
    }

    private void createPortal() {
        try {
            String base = I18n.t("portal.untitled");
            String candidate = base;
            int n = 2;
            while (taken(candidate)) {
                candidate = base + " " + n++;
            }
            Portal saved = portals.save(Portal.create(candidate, candidate, List.of()));
            reload();
            open(saved);
            status.setText(I18n.t("portal.status.created", saved.name()));
        } catch (RuntimeException e) {
            status.setText(I18n.t("portal.error.save", I18n.message(e)));
        }
    }

    private boolean taken(String candidate) {
        return portals.all().stream().anyMatch(p -> p.name().equalsIgnoreCase(candidate));
    }

    private void open(Portal portal) {
        loading = true;
        try {
            current = portal;
            list.select(portal);
            name.setValue(portal.name());
            title.setValue(portal.title());
            publishPath.setValue(portal.publishPath() == null ? "" : portal.publishPath());
            menu = portal.menu();
            preview.setHref("portal-preview/" + portal.id());
            String keep = selectedId != null && MenuEdits.find(menu, selectedId).isPresent() ? selectedId : null;
            refreshTree();
            select(keep);
            setDirty(false);
            showEditor(true);
            showPublishState();
            status.setText(I18n.t("portal.status.loaded", portal.name()));
        } finally {
            loading = false;
        }
    }

    // ------------------------------------------------------------ 菜单编辑

    /** 执行一次菜单编辑；不合法时提示、菜单不变。返回是否成功。 */
    private boolean edit(Supplier<List<MenuItem>> change) {
        try {
            List<MenuItem> next = change.get();
            if (next != menu) {
                menu = next;
                markDirty(true);
                refreshTree();
            }
            return true;
        } catch (LocalizedException | IllegalArgumentException e) {
            status.setText(I18n.t("portal.error.menu", I18n.message(e)));
            return false;
        }
    }

    private void addNode(boolean group) {
        String id = MenuEdits.nextId(menu);
        MenuItem item = new MenuItem(id, I18n.t(group ? "portal.newGroup" : "portal.newPage"), null, List.of(), group);
        if (edit(() -> MenuEdits.add(menu, item, selectedId))) {
            select(id);
            nodeLabel.focus();
        }
    }

    private void refreshTree() {
        TreeData<MenuItem> data = new TreeData<>();
        addTreeItems(data, null, menu);
        tree.setDataProvider(new TreeDataProvider<>(data, HierarchyFormat.NESTED));
        tree.expandRecursively(menu, Integer.MAX_VALUE);
        if (selectedId != null) {
            MenuEdits.find(menu, selectedId).ifPresentOrElse(tree::select, () -> selectedId = null);
        }
        updateNodeForm();
        updateProblems();
    }

    private static void addTreeItems(TreeData<MenuItem> data, MenuItem parent, List<MenuItem> items) {
        for (MenuItem item : items) {
            data.addItem(parent, item);
            addTreeItems(data, item, item.children());
        }
    }

    private void select(String id) {
        selectedId = id;
        Optional<MenuItem> item = id == null ? Optional.empty() : MenuEdits.find(menu, id);
        item.ifPresentOrElse(tree::select, tree::deselectAll);
        updateNodeForm();
    }

    private void updateNodeForm() {
        Optional<MenuItem> item = selectedId == null ? Optional.empty() : MenuEdits.find(menu, selectedId);
        boolean editable = current != null && item.isPresent();
        nodeLabel.setEnabled(editable);
        nodeDashboard.setEnabled(editable && !item.get().group());
        for (Button button : List.of(up, down, outdent, indent, deleteNode)) {
            button.setEnabled(editable);
        }
        if (item.isEmpty()) {
            nodeLabel.clear();
            nodeDashboard.clear();
            nodeHint.setText(current == null ? "" : I18n.t("portal.node.hint.none"));
            return;
        }
        MenuItem node = item.get();
        nodeLabel.setValue(node.label());
        nodeDashboard.setValue(node.dashboardId() == null ? null : dashboardsById.get(node.dashboardId()));
        int level = MenuEdits.depthOf(menu, node.id());
        nodeHint.setText(node.group() ? I18n.t("portal.node.hint.group", level) : I18n.t("portal.node.hint.page", level));
    }

    private void updateProblems() {
        List<MenuEdits.Problem> found = MenuEdits.problems(menu, dashboardsById.keySet());
        if (menu.isEmpty() && current != null) {
            problems.setText(I18n.t("portal.problem.emptyMenu"));
            return;
        }
        problems.setText(found.stream().map(p -> switch (p.kind()) {
            case NO_DASHBOARD -> I18n.t("portal.problem.noDashboard", p.label());
            case MISSING_DASHBOARD -> I18n.t("portal.problem.missingDashboard", p.label());
            case EMPTY_GROUP -> I18n.t("portal.problem.emptyGroup", p.label());
            case TOO_DEEP -> I18n.t("portal.problem.tooDeep", p.label(), MenuEdits.SUGGESTED_DEPTH);
        }).collect(Collectors.joining("\n")));
    }

    // ------------------------------------------------------------ 定义 JSON

    private void openJsonDialog() {
        if (current == null) {
            return;
        }
        Dialog dialog = new Dialog();
        dialog.setId("portal-menu-json-dialog");
        dialog.setHeaderTitle(I18n.t("portal.menu.json"));
        dialog.setWidth("720px");
        TextArea text = new TextArea();
        text.setId("portal-menu-json-text");
        text.setWidthFull();
        text.setMinHeight("300px");
        text.setHelperText(I18n.t("portal.menu.help"));
        text.setValue(JSON.writer(SerializationFeature.INDENT_OUTPUT)
                .writeValueAsString(current.withMenu(menu).toMap().get("menu")));
        Span ids = new Span(dashboardsById.isEmpty() ? I18n.t("portal.noDashboards")
                : I18n.t("portal.availableDashboards") + "\n" + dashboardsById.values().stream()
                .map(d -> d.id() + "  " + d.name()).collect(Collectors.joining("\n")));
        ids.setId("portal-dashboard-ids");
        ids.getStyle().set("font-size", "var(--lumo-font-size-s)").set("white-space", "pre-wrap");
        Span error = new Span();
        error.setId("portal-menu-json-error");
        error.getStyle().set("color", "var(--lumo-error-text-color)");
        Button apply = new Button(I18n.t("portal.menu.json.apply"), click -> {
            try {
                List<MenuItem> parsed = parseMenu(text.getValue());
                dialog.close();
                edit(() -> parsed);
                select(null);
            } catch (RuntimeException e) {
                error.setText(I18n.t("portal.error.menu", I18n.message(e)));
            }
        });
        apply.setId("portal-menu-json-apply");
        apply.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        dialog.add(new VerticalLayout(text, error, ids));
        dialog.getFooter().add(new Button(I18n.t("common.cancel"), click -> dialog.close()), apply);
        dialog.open();
    }

    /** 菜单 JSON → 模型（校验叶子/分组互斥、id 唯一）。 */
    private static List<MenuItem> parseMenu(String value) {
        String text = value == null || value.isBlank() ? "[]" : value;
        List<Map<String, Object>> items = JSON.readValue(text, new TypeReference<>() { });
        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("name", "-");
        wrapper.put("menu", items);
        return Portal.fromMap(wrapper).menu();
    }

    // ------------------------------------------------------------ 保存、删除

    private void markDirty(boolean fromUser) {
        if (fromUser && !loading && current != null) {
            setDirty(true);
        }
    }

    private void setDirty(boolean value) {
        dirty = value;
        dirtyMark.setText(value ? I18n.t("portal.unsaved") : "");
    }

    /** 保存当前编辑；成功返回 true。 */
    private boolean saveCurrent() {
        if (current == null) {
            return false;
        }
        try {
            Portal updated = current.withNameAndTitle(name.getValue(), title.getValue()).withMenu(menu);
            Portal saved = portals.save(updated);
            open(saved);
            reload();
            status.setText(I18n.t("portal.status.saved", saved.name()));
            return true;
        } catch (RuntimeException e) {
            status.setText(I18n.t("portal.error.save", I18n.message(e)));
            return false;
        }
    }

    private void confirmDiscard(Runnable action) {
        if (!dirty) {
            action.run();
            return;
        }
        Dialog dialog = new Dialog();
        dialog.setId("portal-discard-dialog");
        dialog.setHeaderTitle(I18n.t("portal.discard.title"));
        dialog.add(new Span(I18n.t("portal.discard.body", current == null ? "" : current.name())));
        Button discard = new Button(I18n.t("portal.discard.confirm"), e -> {
            dialog.close();
            setDirty(false);
            action.run();
        });
        discard.setId("portal-discard-confirm");
        discard.addThemeVariants(ButtonVariant.LUMO_ERROR);
        Button cancel = new Button(I18n.t("common.cancel"), e -> {
            dialog.close();
            if (current != null) {
                list.select(current);
            }
        });
        cancel.setId("portal-discard-cancel");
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

    private void confirmDelete() {
        if (current == null) {
            return;
        }
        Dialog dialog = new Dialog();
        dialog.setId("portal-delete-dialog");
        dialog.setHeaderTitle(I18n.t("portal.delete.title", current.name()));
        dialog.add(new Span(current.published()
                ? I18n.t("portal.delete.bodyPublished", "/p/" + current.publishPath()) : I18n.t("portal.delete.body")));
        Button confirm = new Button(I18n.t("common.delete"), e -> {
            dialog.close();
            deleteCurrent();
        });
        confirm.setId("portal-delete-confirm");
        confirm.addThemeVariants(ButtonVariant.LUMO_ERROR, ButtonVariant.LUMO_PRIMARY);
        dialog.getFooter().add(new Button(I18n.t("common.cancel"), e -> dialog.close()), confirm);
        dialog.open();
    }

    private void deleteCurrent() {
        String deleted = current.name();
        try {
            portals.delete(current.id());
            current = null;
            menu = List.of();
            selectedId = null;
            loading = true;
            name.clear();
            title.clear();
            publishPath.clear();
            loading = false;
            setDirty(false);
            refreshTree();
            problems.setText("");
            showEditor(false);
            showPublishState();
            reload();
            status.setText(I18n.t("portal.status.deleted", deleted));
        } catch (RuntimeException e) {
            status.setText(I18n.t("portal.error.delete", I18n.message(e)));
        }
    }

    // ------------------------------------------------------------ 发布

    private void showPublishState() {
        boolean published = current != null && current.published();
        if (published) {
            String href = "p/" + current.publishPath();
            link.setHref(href);
            link.setText("/" + href);
            state.setText(I18n.t("portal.state.published"));
        } else {
            state.setText(current == null ? "" : I18n.t("portal.state.unpublished"));
        }
        link.setVisible(published);
        copy.setVisible(published);
        unpublish.setEnabled(published);
    }

    private void publishCurrent() {
        // 先记下地址：保存会重新打开门户，把地址框恢复成已保存的值
        String path = publishPath.getValue();
        if (current == null || (dirty && !saveCurrent())) {
            return;
        }
        try {
            current = portals.publish(current.id(), path);
            publishPath.setValue(current.publishPath());
            reload();
            showPublishState();
            status.setText(I18n.t("portal.status.published", "/p/" + current.publishPath()));
        } catch (RuntimeException e) {
            status.setText(I18n.t("portal.error.publish", I18n.message(e)));
        }
    }

    private void unpublishCurrent() {
        if (current == null) {
            return;
        }
        try {
            current = portals.unpublish(current.id());
            reload();
            showPublishState();
            status.setText(I18n.t("portal.status.unpublished", current.name()));
        } catch (RuntimeException e) {
            status.setText(I18n.t("portal.error.publish", I18n.message(e)));
        }
    }

    /** 复制完整访问地址（按页面的 base URI 解析，带上下文路径）；剪贴板 API 不可用时退回 execCommand。 */
    private void copyLink() {
        if (current == null || !current.published()) {
            return;
        }
        getElement().executeJs("""
                const url = new URL($0, document.baseURI).href;
                const fallback = () => { const t = document.createElement('textarea'); t.value = url;
                  document.body.appendChild(t); t.select(); document.execCommand('copy'); t.remove(); };
                const write = navigator.clipboard ? navigator.clipboard.writeText(url) : Promise.reject();
                return write.catch(fallback).then(() => url);""", "p/" + current.publishPath())
                .then(String.class, url -> status.setText(I18n.t("portal.status.copied", url)));
    }
}
