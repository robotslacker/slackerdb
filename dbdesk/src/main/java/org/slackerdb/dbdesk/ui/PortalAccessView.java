package org.slackerdb.dbdesk.ui;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.Route;
import org.slackerdb.dbdesk.access.portal.Portal;
import org.slackerdb.dbdesk.access.portal.PortalAccessLog;
import org.slackerdb.dbdesk.access.portal.PortalStore;

import java.util.List;

/**
 * 门户访问日志（M6-3）：谁在什么时候打开了哪个分享链接。
 *
 * <p>默认显示最近 200 条；可以按门户过滤。数据来自 {@link PortalAccessLog}（服务端或本地文件），
 * 所以同一客户端/服务端配置下与管理页看到的一致。</p>
 */
@Route(value = "portal-access", layout = MainLayout.class)
public class PortalAccessView extends VerticalLayout {

    private final PortalStore portals = PortalStore.defaultStore();

    private final ComboBox<String> portalFilter = new ComboBox<>("按门户过滤");
    private final ComboBox<String> limit = new ComboBox<>("条数");
    private final Grid<PortalAccessLog.Entry> grid = new Grid<>(PortalAccessLog.Entry.class, false);
    private final Span status = new Span("就绪");
    private final Button refresh = new Button("刷新");

    /** 门户 id → 名字（表格里显示人话而不是 UUID）。 */
    private List<Portal> portalItems = List.of();

    public PortalAccessView() {
        setSizeFull();
        setPadding(true);
        setSpacing(true);

        H2 title = new H2("门户访问日志");
        title.getStyle().set("margin", "0");

        portalItems = portals.all();
        portalFilter.setId("access-portal-filter");
        portalFilter.setWidth("260px");
        portalFilter.setItems(portalItems.stream().map(Portal::name).toList());
        portalFilter.setClearButtonVisible(true);
        portalFilter.addValueChangeListener(event -> reload());

        limit.setId("access-limit");
        limit.setItems("50", "200", "500");
        limit.setValue("200");
        limit.setWidth("120px");
        limit.addValueChangeListener(event -> reload());

        refresh.setId("access-refresh");
        refresh.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        refresh.addClickListener(event -> reload());

        grid.setId("access-grid");
        grid.setWidthFull();
        grid.setHeightFull();
        grid.addColumn(entry -> portalName(entry.portalId())).setHeader("门户").setAutoWidth(true);
        grid.addColumn(PortalAccessLog.Entry::at).setHeader("时间").setAutoWidth(true);
        grid.addColumn(PortalAccessLog.Entry::path).setHeader("路径").setFlexGrow(1);
        grid.addColumn(entry -> shorten(entry.token())).setHeader("token").setAutoWidth(true);

        status.setId("access-status");
        add(title, new HorizontalLayout(portalFilter, limit, refresh, status), grid);
        setFlexGrow(1, grid);
        reload();
    }

    private String portalName(String portalId) {
        return portalItems.stream().filter(portal -> portal.id().equals(portalId))
                .map(Portal::name).findFirst().orElse(portalId);
    }

    private static String shorten(String token) {
        if (token == null || token.isBlank()) {
            return "";
        }
        return token.length() <= 8 ? token : token.substring(0, 8) + "…";
    }

    private void reload() {
        String portalName = portalFilter.getValue();
        String portalId = portalItems.stream().filter(portal -> portal.name().equals(portalName))
                .map(Portal::id).findFirst().orElse(null);
        int bound = limit.getValue() == null ? 200 : Integer.parseInt(limit.getValue());
        List<PortalAccessLog.Entry> entries = PortalAccessLog.defaultLog().recent(portalId, bound);
        grid.setItems(entries);
        status.setText(String.format("%s：最近 %d 条",
                portalFilter.getValue() == null ? "全部门户" : portalFilter.getValue(), entries.size()));
    }

    /** 测试用。 */
    public String statusText() {
        return status.getText();
    }
}
