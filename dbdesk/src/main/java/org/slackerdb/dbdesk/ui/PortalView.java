package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H1;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.sidenav.SideNav;
import com.vaadin.flow.component.sidenav.SideNavItem;
import com.vaadin.flow.router.BeforeEnterEvent;
import com.vaadin.flow.router.BeforeEnterObserver;
import com.vaadin.flow.router.HasDynamicTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.router.RouteAlias;
import org.slackerdb.dbdesk.access.dashboard.Dashboard;
import org.slackerdb.dbdesk.access.dashboard.DashboardStore;
import org.slackerdb.dbdesk.access.portal.Portal;
import org.slackerdb.dbdesk.access.portal.PortalStore;
import org.slackerdb.dbdesk.jsbridge.DeskDashboard;

import java.util.List;
import java.util.Optional;

/**
 * 门户运行页（D1）：{@code /p/{publishPath}/{menuId?}}。左侧多级菜单，右侧当前菜单绑定的仪表板（浏览态）。
 * 不带菜单 id 时转到第一个页面（地址可收藏、菜单高亮当前项）。
 *
 * <p>预览（D6）：{@code /portal-preview/{portalId}/{menuId?}}，按已保存的版本显示，未发布也能看，顶部有"预览"横幅。</p>
 *
 * <p>不挂 {@link MainLayout}、不需要连接数据库：取数完全由浏览器端经 {@code /desk/data/{dashboardId}/…} 代理完成。
 * 未发布（或已撤销发布）的路径显示"未发布"，不泄露门户是否存在过。</p>
 */
@Route("p/:path/:menu?")
@RouteAlias("portal-preview/:id/:menu?")
public class PortalView extends HorizontalLayout implements BeforeEnterObserver, HasDynamicTitle {

    private final PortalStore portals = PortalStore.defaultStore();
    private final DashboardStore dashboards = DashboardStore.defaultStore();

    private final SideNav nav = new SideNav();
    private final H1 heading = new H1();
    private final Div content = new Div();
    private final Span banner = new Span();
    private final Button print = new Button(I18n.t("dashboard.print"));
    private DeskDashboard current;
    private String pageTitle = "";

    public PortalView() {
        setSizeFull();
        setPadding(false);
        setSpacing(false);
        nav.setId("portal-nav");
        nav.setWidth("240px");
        nav.getStyle().set("padding", "var(--lumo-space-m)")
                .set("border-right", "1px solid var(--lumo-contrast-10pct)");
        heading.setId("portal-heading");
        heading.getStyle().set("margin", "0").set("font-size", "var(--lumo-font-size-xl)");
        content.setId("portal-content");
        content.setWidthFull();
        // 打印 / PDF：浏览器端生成 A4 横向打印页（组件不跨页），在打印对话框里可另存为 PDF
        print.setId("portal-print");
        print.addThemeVariants(ButtonVariant.TERTIARY);
        print.addClickListener(event -> {
            if (current != null) {
                current.print(pageTitle + " · " + heading.getText());
            }
        });
        HorizontalLayout top = new HorizontalLayout(heading, print);
        top.setWidthFull();
        top.setAlignItems(Alignment.CENTER);
        top.setFlexGrow(1, heading);
        banner.setId("portal-preview-banner");
        banner.getStyle().set("background", "var(--lumo-warning-color-10pct, #fdf3e1)").set("padding", "4px 10px")
                .set("border-radius", "var(--lumo-border-radius-m)").set("font-size", "var(--lumo-font-size-s)");
        banner.setVisible(false);
        VerticalLayout main = new VerticalLayout(banner, top, content);
        main.setSizeFull();
        add(nav, main);
        setFlexGrow(1, main);
    }

    @Override
    public void beforeEnter(BeforeEnterEvent event) {
        Optional<String> previewId = event.getRouteParameters().get("id");
        String path = event.getRouteParameters().get("path").orElse("");
        String menuId = event.getRouteParameters().get("menu").orElse(null);
        nav.removeAll();
        content.removeAll();
        current = null;
        print.setVisible(false);
        banner.setVisible(false);

        Optional<Portal> found;
        try {
            found = previewId.isPresent() ? portals.find(previewId.get()) : portals.findPublished(path);
        } catch (RuntimeException e) {
            showMessage(I18n.t("portalPage.error"), I18n.message(e));
            return;
        }
        if (found.isEmpty()) {
            pageTitle = I18n.t("portalPage.unpublished.title");
            nav.setVisible(false);
            showMessage(pageTitle, I18n.t("portalPage.unpublished.body"));
            content.getChildren().findFirst().ifPresent(c -> c.setId("portal-unpublished"));
            return;
        }
        Portal portal = found.get();
        String base = previewId.isPresent() ? "portal-preview/" + portal.id() : "p/" + portal.publishPath();
        if (previewId.isPresent()) {
            banner.setText(I18n.t("portalPage.preview", portal.published()
                    ? I18n.t("portalPage.preview.published", "/p/" + portal.publishPath())
                    : I18n.t("portalPage.preview.unpublished")));
            banner.setVisible(true);
        }
        if (menuId == null && portal.firstLeaf().isPresent()) {
            // 转到第一个页面：地址带菜单 id，可收藏，菜单高亮当前项
            event.forwardTo(base + "/" + portal.firstLeaf().get().id());
            return;
        }
        pageTitle = portal.title();
        nav.setVisible(true);
        nav.setLabel(portal.title());
        addItems(base, portal.menu(), null);

        Optional<Portal.MenuItem> selected = menuId == null ? Optional.empty()
                : portal.findMenu(menuId).filter(Portal.MenuItem::isLeaf);
        if (selected.isEmpty()) {
            showMessage(portal.title(), I18n.t(menuId == null ? "portalPage.emptyMenu" : "portalPage.menuNotFound"));
            return;
        }
        Portal.MenuItem item = selected.get();
        Optional<Dashboard> dashboard = item.dashboardId() == null ? Optional.empty()
                : dashboards.find(item.dashboardId());
        if (dashboard.isEmpty()) {
            showMessage(item.label(), I18n.t("portalPage.dashboardMissing"));
            return;
        }
        heading.setText(item.label());
        DeskDashboard view = new DeskDashboard(false);
        view.setId("portal-dashboard");
        view.setLabels(DeskLabels.dashboard());
        view.setDataBase("desk/data/" + dashboard.get().id());
        view.setMode("view");
        view.setDefinition(dashboard.get().definitionJson());
        content.add(view);
        current = view;
        print.setVisible(true);
    }

    private void addItems(String base, List<Portal.MenuItem> items, SideNavItem parent) {
        for (Portal.MenuItem item : items) {
            // 分组（含空分组）不是链接，只展开子项
            SideNavItem navItem = item.isLeaf()
                    ? new SideNavItem(item.label(), base + "/" + item.id())
                    : new SideNavItem(item.label());
            navItem.getElement().setAttribute("data-menu-id", item.id());
            if (!item.isLeaf()) {
                navItem.setExpanded(true);
                addItems(base, item.children(), navItem);
            }
            if (parent == null) {
                nav.addItem(navItem);
            } else {
                parent.addItem(navItem);
            }
        }
    }

    private void showMessage(String title, String body) {
        heading.setText(title);
        Span text = new Span(body);
        text.getStyle().set("color", "var(--lumo-secondary-text-color)");
        content.add(text);
    }

    @Override
    public String getPageTitle() {
        return pageTitle;
    }
}
