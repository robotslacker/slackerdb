package org.slackerdb.dbdesk.jsbridge;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.ComponentEvent;
import com.vaadin.flow.component.ComponentEventListener;
import com.vaadin.flow.component.DebounceSettings;
import com.vaadin.flow.component.DomEvent;
import com.vaadin.flow.component.EventData;
import com.vaadin.flow.component.HasSize;
import com.vaadin.flow.component.Tag;
import com.vaadin.flow.component.dependency.JsModule;
import com.vaadin.flow.component.dependency.NpmPackage;
import com.vaadin.flow.dom.DebouncePhase;
import com.vaadin.flow.shared.Registration;

/**
 * 仪表板运行时的 Vaadin 包装件（S0 原型）。
 *
 * <p>Java 侧只做三件事：下发定义（{@link #setDefinition}）、增量改单个组件（{@link #updateWidget}）、
 * 接收布局/选中/新增事件。取数、渲染、刷新全部在浏览器里（{@code desk-dashboard.ts}），
 * 数据经同源代理 {@code /desk/data/**} 到达浏览器，不经过 Vaadin 会话。</p>
 *
 * <p>{@code dom} 特性只能在构造时定：元素连接到页面时一次性决定用 light DOM 还是 shadow DOM。</p>
 */
@Tag("desk-dashboard")
@JsModule("./src/desk-dashboard.ts")
@NpmPackage(value = "gridstack", version = "14.1.1")
@NpmPackage(value = "echarts", version = "6.1.0")
@NpmPackage(value = "write-excel-file", version = "4.1.7")
public class DeskDashboard extends Component implements HasSize {

    public DeskDashboard(boolean shadowDom) {
        getElement().setAttribute("dom", shadowDom ? "shadow" : "light");
        setWidthFull();
    }

    /** 整份定义（会重建全部组件）。 */
    public void setDefinition(String json) {
        getElement().setProperty("definitionJson", json == null ? "" : json);
    }

    /** 取数前缀，例如 {@code desk/data/<仪表板 id>}（相对页面根地址）。 */
    public void setDataBase(String dataBase) {
        getElement().setProperty("dataBase", dataBase);
    }

    /** 界面文案（按当前语言），键见 {@code desk-dashboard.ts} 的 DEFAULT_LABELS。 */
    public void setLabels(java.util.Map<String, String> labels) {
        getElement().setProperty("labelsJson", new tools.jackson.databind.ObjectMapper().writeValueAsString(labels));
    }

    /** {@code edit} 或 {@code view}。 */
    public void setMode(String mode) {
        getElement().setProperty("mode", "view".equals(mode) ? "view" : "edit");
    }

    public String getMode() {
        return getElement().getProperty("mode", "edit");
    }

    /** 增量更新一个组件（按 id），浏览器端不重建图表实例。 */
    public void updateWidget(String widgetJson) {
        getElement().callJsFunction("updateWidget", widgetJson);
    }

    /** 新增一个组件（复制等），浏览器端会选中它。 */
    public void addWidget(String widgetJson) {
        getElement().callJsFunction("addWidget", widgetJson);
    }

    public void removeWidget(String id) {
        getElement().callJsFunction("removeWidget", id);
    }

    /** 高亮选中（null 取消），不回发 widget-selected。 */
    public void selectWidget(String id) {
        getElement().callJsFunction("selectWidget", id);
    }

    public void refreshAll() {
        getElement().callJsFunction("refreshAll");
    }

    /** 打开浏览器打印对话框（只打印仪表板；"导出 PDF"即在对话框里另存为 PDF）。 */
    public void print(String title) {
        getElement().callJsFunction("printDashboard", title == null ? "" : title);
    }

    public Registration addLayoutChangedListener(ComponentEventListener<LayoutChangedEvent> listener) {
        return addListener(LayoutChangedEvent.class, listener);
    }

    public Registration addWidgetSelectedListener(ComponentEventListener<WidgetSelectedEvent> listener) {
        return addListener(WidgetSelectedEvent.class, listener);
    }

    public Registration addWidgetAddedListener(ComponentEventListener<WidgetAddedEvent> listener) {
        return addListener(WidgetAddedEvent.class, listener);
    }

    /** 布局变化：浏览器端连续拖动时只在停手 400 ms 后发一次。 */
    @DomEvent(value = "layout-changed",
            debounce = @DebounceSettings(timeout = 400, phases = DebouncePhase.TRAILING))
    public static class LayoutChangedEvent extends ComponentEvent<DeskDashboard> {
        private final String layout;

        public LayoutChangedEvent(DeskDashboard source, boolean fromClient,
                                  @EventData("event.detail.layout") String layout) {
            super(source, fromClient);
            this.layout = layout;
        }

        public String getLayout() {
            return layout;
        }
    }

    @DomEvent("widget-selected")
    public static class WidgetSelectedEvent extends ComponentEvent<DeskDashboard> {
        private final String widgetId;

        public WidgetSelectedEvent(DeskDashboard source, boolean fromClient,
                                   @EventData("event.detail.id") String widgetId) {
            super(source, fromClient);
            this.widgetId = widgetId;
        }

        public String getWidgetId() {
            return widgetId;
        }
    }

    @DomEvent("widget-added")
    public static class WidgetAddedEvent extends ComponentEvent<DeskDashboard> {
        private final String widget;

        public WidgetAddedEvent(DeskDashboard source, boolean fromClient,
                                @EventData("event.detail.widget") String widget) {
            super(source, fromClient);
            this.widget = widget;
        }

        public String getWidget() {
            return widget;
        }
    }
}
