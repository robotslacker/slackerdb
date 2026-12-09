package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.Route;
import org.slackerdb.dbdesk.access.dashboard.Dashboard;
import org.slackerdb.dbdesk.access.dashboard.DashboardStore;
import org.slackerdb.dbdesk.access.portal.Portal;
import org.slackerdb.dbdesk.access.portal.PortalStore;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 门户管理（D1）：名称、标题、菜单、发布/撤销发布。
 *
 * <p>菜单在 D1 用 JSON 编辑（{@code [{"label":…,"dashboardId":…}|{"label":…,"children":[…]}]}），
 * D6 换成树形设计器。保存时整份校验（叶子/分组互斥、id 唯一），失败不落盘。</p>
 *
 * <p>发布 = 配置访问地址 {@code /p/{path}}；撤销发布 = 清空，原地址立即失效。不做访问控制。</p>
 */
@Route(value = "portals", layout = MainLayout.class)
public class PortalsView extends HorizontalLayout {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PortalStore portals = PortalStore.defaultStore();
    private final DashboardStore dashboards = DashboardStore.defaultStore();

    private final Grid<Portal> list = new Grid<>(Portal.class, false);
    private final TextField name = new TextField(I18n.t("portal.name"));
    private final TextField title = new TextField(I18n.t("portal.pageTitle"));
    private final TextArea menu = new TextArea(I18n.t("portal.menu"));
    private final Span dashboardIds = new Span();
    private final TextField publishPath = new TextField(I18n.t("portal.publishPath"));
    private final Anchor link = new Anchor();
    private final Span state = new Span();
    private final Span legacy = new Span();
    private final Button purgeLegacy = new Button(I18n.t("portal.legacy.purge"));
    private final Span status = new Span(I18n.t("portal.status.ready"));

    private final Button create = new Button(I18n.t("common.create"));
    private final Button save = new Button(I18n.t("common.save"));
    private final Button remove = new Button(I18n.t("common.delete"));
    private final Button publish = new Button(I18n.t("portal.publish"));
    private final Button unpublish = new Button(I18n.t("portal.unpublish"));

    private Portal current;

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
        create.addClickListener(event -> createPortal());
        list.setId("portal-list");
        list.addColumn(Portal::name).setHeader(I18n.t("portal.column.name"));
        list.addColumn(portal -> portal.published() ? "/p/" + portal.publishPath() : I18n.t("portal.unpublished"))
                .setHeader(I18n.t("portal.column.address")).setAutoWidth(true);
        list.asSingleSelect().addValueChangeListener(event -> {
            if (event.getValue() != null) {
                open(event.getValue());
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
        left.add(heading, create, list, legacy, purgeLegacy);
        left.setFlexGrow(1, list);

        name.setId("portal-name");
        title.setId("portal-page-title");
        menu.setId("portal-menu");
        menu.setWidthFull();
        menu.setMinHeight("260px");
        menu.setHelperText(I18n.t("portal.menu.help"));
        dashboardIds.setId("portal-dashboard-ids");
        dashboardIds.getStyle().set("font-size", "var(--lumo-font-size-s)").set("white-space", "pre-wrap");
        save.setId("portal-save");
        save.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        save.addClickListener(event -> saveCurrent());
        remove.setId("portal-delete");
        remove.addThemeVariants(ButtonVariant.LUMO_ERROR);
        remove.addClickListener(event -> deleteCurrent());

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
        state.setId("portal-state");
        status.setId("portal-status");

        HorizontalLayout names = new HorizontalLayout(name, title);
        HorizontalLayout publishRow = new HorizontalLayout(publishPath, publish, unpublish);
        publishRow.setAlignItems(Alignment.BASELINE);
        VerticalLayout right = new VerticalLayout(names, menu, dashboardIds,
                new HorizontalLayout(save, remove), new H3(I18n.t("portal.publishing")), publishRow,
                new HorizontalLayout(state, link), status);
        right.setPadding(false);
        add(left, right);
        setFlexGrow(1, right);
        reload();
        showEditor(false);
    }

    private void reload() {
        try {
            list.setItems(portals.all());
            int legacyCount = portals.legacyIds().size();
            legacy.setText(legacyCount == 0 ? "" : I18n.t("portal.legacy.ignored", legacyCount));
            purgeLegacy.setVisible(legacyCount > 0);
            List<Dashboard> all = dashboards.all();
            dashboardIds.setText(all.isEmpty() ? I18n.t("portal.noDashboards")
                    : I18n.t("portal.availableDashboards") + "\n" + all.stream()
                    .map(d -> d.id() + "  " + d.name()).collect(Collectors.joining("\n")));
        } catch (RuntimeException e) {
            status.setText(I18n.t("portal.error.load", I18n.message(e)));
        }
    }

    private void showEditor(boolean visible) {
        for (var field : List.of(name, title, publishPath)) {
            field.setEnabled(visible);
        }
        menu.setEnabled(visible);
        save.setEnabled(visible);
        remove.setEnabled(visible);
        publish.setEnabled(visible);
        unpublish.setEnabled(visible && current != null && current.published());
    }

    private void createPortal() {
        try {
            String base = I18n.t("portal.untitled");
            String candidate = base;
            int n = 2;
            while (taken(candidate)) {
                candidate = base + " " + n++;
            }
            List<Portal.MenuItem> initial = dashboards.all().stream().findFirst()
                    .map(d -> List.of(Portal.MenuItem.leaf(d.name(), d.id()))).orElse(List.of());
            Portal saved = portals.save(Portal.create(candidate, candidate, initial));
            reload();
            list.select(saved);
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
        current = portal;
        name.setValue(portal.name());
        title.setValue(portal.title());
        menu.setValue(JSON.writer(SerializationFeature.INDENT_OUTPUT)
                .writeValueAsString(portal.toMap().get("menu")));
        publishPath.setValue(portal.publishPath() == null ? "" : portal.publishPath());
        showEditor(true);
        showPublishState();
        status.setText(I18n.t("portal.status.loaded", portal.name()));
    }

    private void showPublishState() {
        if (current != null && current.published()) {
            String href = "p/" + current.publishPath();
            link.setHref(href);
            link.setText("/" + href);
            link.setVisible(true);
            state.setText(I18n.t("portal.state.published"));
        } else {
            link.setVisible(false);
            state.setText(I18n.t("portal.state.unpublished"));
        }
        unpublish.setEnabled(current != null && current.published());
    }

    /** 菜单 JSON → 模型（校验叶子/分组互斥、id 唯一；未知仪表板 id 给出提示但允许保存）。 */
    private List<Portal.MenuItem> parseMenu() {
        String text = menu.getValue() == null || menu.getValue().isBlank() ? "[]" : menu.getValue();
        List<Map<String, Object>> items = JSON.readValue(text, new TypeReference<>() { });
        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("name", "-");
        wrapper.put("menu", items);
        return Portal.fromMap(wrapper).menu();
    }

    private void saveCurrent() {
        if (current == null) {
            return;
        }
        try {
            Portal updated = current.withNameAndTitle(name.getValue(), title.getValue()).withMenu(parseMenu());
            current = portals.save(updated);
            open(current);
            reload();
            List<String> missing = missingDashboards(current);
            status.setText(missing.isEmpty() ? I18n.t("portal.status.saved", current.name())
                    : I18n.t("portal.status.savedMissing", current.name(), String.join(", ", missing)));
        } catch (RuntimeException e) {
            status.setText(I18n.t("portal.error.save", I18n.message(e)));
        }
    }

    private List<String> missingDashboards(Portal portal) {
        List<String> known = dashboards.all().stream().map(Dashboard::id).toList();
        return portal.leaves().stream().map(Portal.MenuItem::dashboardId)
                .filter(id -> id != null && !known.contains(id)).distinct().toList();
    }

    private void publishCurrent() {
        if (current == null) {
            return;
        }
        try {
            current = portals.publish(current.id(), publishPath.getValue());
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

    private void deleteCurrent() {
        if (current == null) {
            return;
        }
        String deleted = current.name();
        try {
            portals.delete(current.id());
            current = null;
            name.clear();
            title.clear();
            menu.clear();
            publishPath.clear();
            showEditor(false);
            showPublishState();
            reload();
            status.setText(I18n.t("portal.status.deleted", deleted));
        } catch (RuntimeException e) {
            status.setText(I18n.t("portal.error.delete", I18n.message(e)));
        }
    }
}
