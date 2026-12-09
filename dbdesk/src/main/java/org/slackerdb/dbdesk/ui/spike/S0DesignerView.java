package org.slackerdb.dbdesk.ui.spike;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Pre;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextField;
import com.vaadin.flow.router.BeforeEnterEvent;
import com.vaadin.flow.router.BeforeEnterObserver;
import com.vaadin.flow.router.Route;
import org.slackerdb.dbdesk.jsbridge.DeskDashboard;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * S0 设计器原型（不进导航）：{@code /s0-designer?dom=light|shadow}。
 *
 * <p>左侧是可拖拽的仪表板，右侧是 Vaadin Java 表单。验证点：</p>
 * <ol>
 *   <li>拖动/缩放/拖入后 {@code layout-changed} 回到 Java（去抖后计数 +1）；</li>
 *   <li>点组件标题 → Java 知道选中了谁；改标题/刷新间隔 → {@code updateWidget} 增量下发，
 *       浏览器端不重建图表实例；</li>
 *   <li>编辑态/浏览态切换。</li>
 * </ol>
 */
@Route("s0-designer")
public class S0DesignerView extends HorizontalLayout implements BeforeEnterObserver {

    private final List<Map<String, Object>> widgets = new ArrayList<>();
    private final Span selected = new Span("-");
    private final Span layoutSaves = new Span("0");
    private final Span widgetCount = new Span();
    private final Pre lastLayout = new Pre();
    private final TextField title = new TextField("Title");
    private final IntegerField refresh = new IntegerField("Refresh seconds (0 = off)");
    private DeskDashboard dashboard;
    private int saves;

    @Override
    public void beforeEnter(BeforeEnterEvent event) {
        if (dashboard != null) {
            return;
        }
        boolean shadow = event.getLocation().getQueryParameters().getSingleParameter("dom")
                .map("shadow"::equals).orElse(false);
        boolean many = event.getLocation().getQueryParameters().getSingleParameter("many")
                .map("1"::equals).orElse(false);
        widgets.addAll(many ? S0Fixtures.manyWidgets() : S0Fixtures.designerWidgets());
        widgetCount.setText(String.valueOf(widgets.size()));
        build(shadow);
    }

    private void build(boolean shadow) {
        setSizeFull();
        dashboard = new DeskDashboard(shadow);
        dashboard.setId("s0-dashboard");
        dashboard.setDefinition(S0Fixtures.definition(widgets));

        dashboard.addLayoutChangedListener(event -> {
            saves++;
            layoutSaves.setText(String.valueOf(saves));
            lastLayout.setText(event.getLayout());
            mergeLayout(event.getLayout());
        });
        dashboard.addWidgetSelectedListener(event -> {
            selected.setText(event.getWidgetId());
            find(event.getWidgetId()).ifPresent(widget -> {
                title.setValue(String.valueOf(widget.get("title")));
                refresh.setValue(((Number) widget.get("refreshSeconds")).intValue());
            });
        });
        dashboard.addWidgetAddedListener(event -> {
            widgets.add(S0Fixtures.JSON.readValue(event.getWidget(), new TypeReference<Map<String, Object>>() { }));
            widgetCount.setText(String.valueOf(widgets.size()));
        });

        Button apply = new Button("Apply to selected", click -> find(selected.getText()).ifPresent(widget -> {
            widget.put("title", title.getValue());
            widget.put("refreshSeconds", refresh.getValue() == null ? 0 : refresh.getValue());
            dashboard.updateWidget(S0Fixtures.JSON.writeValueAsString(widget));
        }));
        apply.setId("s0-apply");
        Button reload = new Button("Reload whole definition",
                click -> dashboard.setDefinition(S0Fixtures.definition(widgets)));
        reload.setId("s0-reload");
        Button mode = new Button("Toggle edit/view",
                click -> dashboard.setMode("view".equals(dashboard.getMode()) ? "edit" : "view"));
        mode.setId("s0-mode");
        Button print = new Button("Print / PDF", click -> dashboard.print("S0 dashboard"));
        print.setId("s0-print");

        selected.setId("s0-selected");
        layoutSaves.setId("s0-layout-saves");
        widgetCount.setId("s0-widget-count");
        lastLayout.setId("s0-last-layout");
        title.setId("s0-title");
        refresh.setId("s0-refresh");

        Div canvas = new Div(dashboard);
        canvas.getStyle().set("flex", "1").set("overflow", "auto").set("min-width", "0");
        VerticalLayout side = new VerticalLayout(new H3("S0 designer (" + (shadow ? "shadow" : "light") + " DOM)"),
                new Div(new Span("Selected: "), selected),
                new Div(new Span("Layout saves: "), layoutSaves),
                new Div(new Span("Widgets in Java model: "), widgetCount),
                title, refresh, apply, reload, mode, print, lastLayout);
        side.setWidth("320px");
        side.getStyle().set("flex-shrink", "0");
        add(canvas, side);
    }

    private java.util.Optional<Map<String, Object>> find(String id) {
        return widgets.stream().filter(widget -> id.equals(widget.get("id"))).findFirst();
    }

    private void mergeLayout(String layoutJson) {
        List<Map<String, Object>> layout = S0Fixtures.JSON.readValue(layoutJson,
                new TypeReference<List<Map<String, Object>>>() { });
        for (Map<String, Object> item : layout) {
            find(String.valueOf(item.get("id"))).ifPresent(widget -> {
                Map<String, Object> copy = new LinkedHashMap<>(item);
                copy.remove("id");
                widget.put("layout", copy);
            });
        }
    }
}
