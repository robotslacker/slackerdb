import { GridStack } from 'gridstack';
import type { GridItemHTMLElement, GridStackNode } from 'gridstack';
import gridstackCss from 'gridstack/dist/gridstack.min.css?inline';
import * as echarts from 'echarts/core';
import {
    BarChart, FunnelChart, GaugeChart, HeatmapChart, LineChart, PieChart, RadarChart, ScatterChart, TreeChart, TreemapChart
} from 'echarts/charts';
import {
    DatasetComponent, DataZoomComponent, GridComponent, LegendComponent, MarkAreaComponent, MarkLineComponent,
    MarkPointComponent, PolarComponent, RadarComponent, TitleComponent, TooltipComponent, TransformComponent,
    VisualMapComponent
} from 'echarts/components';
import { CanvasRenderer, SVGRenderer } from 'echarts/renderers';
import { DataStore } from './desk/data-store';
import { DEFAULT_MAX_ROWS, toLabel } from './desk/data';
import { escapeHtml, fill, formatValue } from './desk/format';
import { buildWidget, kindFor, MappingError, optionFor, sortRows, WIDGETS } from './desk/widgets';
import { applyLinkage, clickTarget, describe, emits, highlightFor, LinkageState, matches } from './desk/linkage';
import type { ClickParams, Predicate, Selection } from './desk/linkage';
import type { FilterModel, KpiModel, TableModel, WidgetKind, WidgetModel } from './desk/widgets';
import { A4_LANDSCAPE, cellHeight, paginate, printDocument, tableRowsFit } from './desk/print';
import type { PrintCell } from './desk/print';
import { WIDGET_TYPES } from './desk/types';
import type { DashboardDef, Frame, WidgetDef, WidgetType } from './desk/types';

// 内置组件用到的图表 + 高级自定义模式常用的类型与组件（清单见 docs/DBDESK-WIDGET-DATA-GUIDE.md）。
// 增减图表类型时同步改 desk/widgets.ts 的 SUPPORTED_SERIES / UNSUPPORTED_COMPONENTS。
echarts.use([
    BarChart, LineChart, PieChart, ScatterChart, TreeChart, TreemapChart, RadarChart, GaugeChart, FunnelChart, HeatmapChart,
    GridComponent, LegendComponent, TitleComponent, TooltipComponent, DatasetComponent, TransformComponent, DataZoomComponent,
    VisualMapComponent, MarkLineComponent, MarkPointComponent, MarkAreaComponent, PolarComponent, RadarComponent,
    CanvasRenderer, SVGRenderer
]);

/**
 * 仪表板运行时（D2）：GridStack 布局 + 组件注册表（desk/widgets.ts）+ DataStore 取数（经同源代理）。
 *
 * 与 Java 侧 `org.slackerdb.dbdesk.jsbridge.DeskDashboard` 的约定：
 *  - 属性 `definitionJson`：整份仪表板定义（整体重建所有组件）；
 *  - 属性 `mode`：`edit`（可拖拽、显示组件面板）/ `view`（静态）；
 *  - 属性 `dataBase`：取数前缀（相对 document.baseURI），如 `desk/data/<仪表板 id>`；
 *  - 属性 `labelsJson`：界面文案（Java 侧按当前语言下发），缺省用英文；
 *  - 特性 `dom`：`light`（默认）/ `shadow`；
 *  - 方法 `updateWidget(json)`：增量更新一个组件（同类渲染方式时不重建 ECharts 实例）；
 *  - 方法 `refreshAll()`：所有组件立即重新取数；
 *  - 方法 `addWidget(json)` / `removeWidget(id)` / `selectWidget(id)`：设计器增删组件、高亮选中（不触发 widget-selected）；
 *  - 方法 `getStats()` / `getRequestCount()`：测试用；`whenSettled(timeoutMs)`：等所有图表动画结束（截图/测试用）；
 *  - 方法 `exportSvg(id)` / `downloadSvg(id)` / `exportExcel(id)` / `buildPrintHtml(title)` / `printDashboard(title)`；
 *    测试用 `printPageCount()`。打印分页见 desk/print.ts；
 *  - 方法 `getLinkage()` / `clearLinkage()` / `setRefreshPaused(bool)` / `isRefreshPaused()`；测试用 `itemPoint(id, s, i)`；
 *  - 事件 `layout-changed`（detail.layout）、`widget-selected`（detail.id）、`widget-added`（detail.widget）、
 *    `filter-changed`（detail = {widgetId, field, control, values}）、`linkage-changed`（detail.selections，JSON）。
 *
 * 联动（D4，desk/linkage.ts）：点击柱/扇区/散点/树节点/表格单元格或操作筛选器发出选择，其他组件对已缓存的行
 * 过滤后重绘、不重新取数；发出者只高亮。组件上方的联动条列出当前选择，可逐个去掉或全部清除，并可暂停全部自动刷新。
 *
 * 取数失败时保留上一次的数据，只在组件头部显示错误角标；映射错误（字段名不对等）显示在组件内。
 */

interface WidgetRuntime {
    def: WidgetDef;
    kind: WidgetKind | null;
    item: GridItemHTMLElement;
    titleEl: HTMLElement;
    metaEl: HTMLElement;
    badgeEl: HTMLElement;
    actionsEl: HTMLElement;
    body: HTMLElement;
    chart: echarts.ECharts | null;
    instanceSeq: number;
    fetches: number;
    lastError: string | null;
    mappingError: string | null;
    frame: Frame | null;
    /** 联动过滤后的数据（没有适用的选择时就是 frame） */
    view: Frame | null;
    model: WidgetModel | null;
    /** 当前画的是不是窄组件的替代 option（ChartModel.compact） */
    compact: boolean;
    timer: number | null;
    observer: ResizeObserver | null;
    loadSeq: number;
    // 表格状态
    sortField: string | null;
    sortDir: 'asc' | 'desc';
    page: number;
    // 筛选器当前值
    filterValues: unknown[];
    // 表格当前页的行（点击单元格发出联动用）
    pageRows: Record<string, unknown>[];
}

const LOCAL_CSS = `
:host, desk-dashboard { display: block; position: relative; }
.dd-toolbar { display: flex; flex-wrap: wrap; gap: 6px; padding: 6px 0 10px; align-items: center; font-size: 13px; }
.dd-toolbar[hidden] { display: none; }
.dd-palette-item { padding: 3px 9px; border: 1px dashed #8a94a6; border-radius: 4px; cursor: grab;
  background: #f6f8fb; user-select: none; }
.dd-grid { min-height: 200px; background: #fafbfc; }
.grid-stack-item-content { background: #fff; border: 1px solid #d5d9e0; border-radius: 6px;
  display: flex; flex-direction: column; overflow: hidden; }
.dd-head { padding: 4px 8px; font-size: 13px; font-weight: 600; border-bottom: 1px solid #eef0f3;
  display: flex; gap: 6px; align-items: center; min-height: 22px; }
.dd-edit .dd-head, :host(.dd-edit) .dd-head { cursor: move; }
.dd-head .dd-title { flex: 1; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dd-head .dd-meta { font-weight: 400; color: #8a94a6; font-size: 11px; white-space: nowrap; }
.dd-badge { font-weight: 400; font-size: 11px; white-space: nowrap; }
.dd-badge.dd-error-badge { color: #c0392b; }
.dd-badge.dd-trunc-badge { color: #b9770e; }
.dd-body { flex: 1; min-height: 0; position: relative; container-type: size; }
.dd-message { color: #8a94a6; padding: 10px; font-size: 12px; }
.dd-message.dd-mapping-error { color: #c0392b; }
.dd-kpi { display: flex; flex-direction: column; align-items: center; justify-content: center; height: 100%; gap: 2px; }
.dd-kpi-label { font-size: 12px; color: #5c6573; }
.dd-kpi-value { font-size: clamp(18px, 38cqh, 52px); font-weight: 700; line-height: 1.1; }
.dd-kpi-compare { font-size: 12px; color: #5c6573; }
.dd-up { color: #1e8e3e; } .dd-down { color: #c0392b; }
.dd-kpi.dd-invert .dd-up { color: #c0392b; } .dd-kpi.dd-invert .dd-down { color: #1e8e3e; }
.dd-table-wrap { height: 100%; display: flex; flex-direction: column; }
.dd-table-scroll { flex: 1; overflow: auto; }
.dd-table { border-collapse: collapse; width: 100%; font-size: 12px; }
.dd-table th { position: sticky; top: 0; background: #f6f8fb; text-align: left; cursor: pointer; user-select: none;
  padding: 4px 6px; border-bottom: 1px solid #d5d9e0; white-space: nowrap; }
.dd-table td { padding: 3px 6px; border-bottom: 1px solid #eef0f3; white-space: nowrap; }
.dd-table .dd-num { text-align: right; font-variant-numeric: tabular-nums; }
.dd-pager { display: flex; gap: 6px; align-items: center; justify-content: flex-end; padding: 3px 6px; font-size: 11px;
  color: #5c6573; border-top: 1px solid #eef0f3; }
.dd-pager button, .dd-actions button { font-size: 11px; padding: 0 6px; cursor: pointer; border: 1px solid #c8cdd6;
  background: #fff; border-radius: 3px; }
.dd-filter { padding: 6px 8px; display: flex; flex-direction: column; gap: 4px; height: 100%; box-sizing: border-box; font-size: 12px; }
.dd-filter select, .dd-filter input { font-size: 12px; padding: 2px 4px; }
.dd-filter-multi { overflow: auto; flex: 1; display: flex; flex-direction: column; gap: 2px; }
.dd-filter-range { display: flex; gap: 4px; align-items: center; }
.dd-selected > .grid-stack-item-content { outline: 2px solid #2f6fed; }
.dd-actions { display: flex; gap: 4px; }
.dd-linkbar { display: flex; flex-wrap: wrap; gap: 6px; align-items: center; font-size: 12px; padding: 0 0 6px; color: #5c6573; }
.dd-linkbar[hidden] { display: none; }
.dd-chip { display: inline-flex; gap: 4px; align-items: center; background: #e8effd; color: #1f4fb5; border-radius: 10px; padding: 1px 4px 1px 8px; }
.dd-chip button { border: 0; background: transparent; cursor: pointer; color: inherit; padding: 0 3px; font-size: 12px; }
.dd-linkbar > button { font-size: 12px; padding: 1px 8px; cursor: pointer; border: 1px solid #c8cdd6; background: #fff; border-radius: 3px; }
.dd-linkbar .dd-spacer { flex: 1; }
.dd-table td.dd-click { cursor: pointer; }
.dd-table tr.dd-dim td { opacity: 0.4; }
.dd-table td.dd-hl { background: #e8effd; font-weight: 600; }
.dd-head .dd-linked { color: #1f4fb5; font-weight: 400; font-size: 11px; }
`;

const DEFAULT_LABELS: Record<string, string> = {
    palette: 'Drag in:',
    bar: 'Bar', line: 'Line', pie: 'Pie', scatter: 'Scatter', kpi: 'KPI', table: 'Table',
    filter: 'Filter', tree: 'Tree', custom: 'Custom',
    newWidget: 'New widget',
    noSource: 'No data source configured',
    rows: '{0} rows · fetch #{1}',
    loading: 'Loading…',
    truncated: 'Showing first {0} of {1} rows',
    fetchFailed: 'Refresh failed: {0}',
    page: '{0}–{1} of {2}',
    all: '(all)',
    vs: 'vs {0}',
    'err.missingField': 'Field mapping "{0}" is not set',
    'err.unknownField': 'Field "{0}" is not in the data (columns: {1})',
    'err.unknownType': 'Unknown widget type "{0}"',
    'err.missingOption': 'Custom widget has no ECharts option',
    'err.unsupported': 'ECharts feature "{0}" is not available in dbDesk',
    'err.render': 'Chart error: {0}',
    rowsFiltered: '{0} of {1} rows · fetch #{2}',
    truncatedLinked: 'Only the first {0} of {1} rows reached the browser; linked results may be incomplete',
    linkage: 'Linked:',
    clearLinkage: 'Clear all',
    removeSelection: 'Remove',
    pauseRefresh: 'Pause refresh',
    resumeRefresh: 'Resume refresh',
    refreshPaused: 'Auto refresh paused',
    printedAt: 'Printed {0}',
    noData: 'No data'
};

let instanceCounter = 0;
let lightCssInjected = false;

class DeskDashboardElement extends HTMLElement {

    private root: HTMLElement | ShadowRoot | null = null;
    private gridHost: HTMLElement | null = null;
    private toolbar: HTMLElement | null = null;
    private grid: GridStack | null = null;
    private widgets = new Map<string, WidgetRuntime>();
    private definitionValue = '';
    private modeValue: 'edit' | 'view' = 'edit';
    private dataBaseValue = 'desk/data';
    private suppressChange = false;
    private labels: Record<string, string> = { ...DEFAULT_LABELS };
    private readonly linkage = new LinkageState();
    private linkBar: HTMLElement | null = null;
    private refreshPaused = false;
    private readonly store = new DataStore('desk/data', (url, init) => fetch(url, init), document.baseURI);
    private readonly onVisibility = () => {
        // 回到前台立即补刷一次开了自动刷新的组件（暂停全部刷新时不补）
        if (document.visibilityState === 'visible' && !this.refreshPaused) {
            for (const runtime of this.widgets.values()) {
                if ((runtime.def.refreshSeconds ?? 0) > 0) {
                    void this.load(runtime);
                }
            }
        }
    };

    get labelsJson(): string {
        return JSON.stringify(this.labels);
    }

    set labelsJson(value: string) {
        try {
            this.labels = { ...DEFAULT_LABELS, ...(value ? JSON.parse(value) : {}) };
        } catch {
            this.labels = { ...DEFAULT_LABELS };
        }
        this.renderPalette();
        this.renderLinkBar();
    }

    private label(key: string, ...args: unknown[]): string {
        return fill(this.labels[key] ?? DEFAULT_LABELS[key] ?? key, ...args);
    }

    get definitionJson(): string {
        return this.definitionValue;
    }

    set definitionJson(value: string) {
        this.definitionValue = value ?? '';
        if (this.grid) {
            this.rebuild();
        }
    }

    get mode(): string {
        return this.modeValue;
    }

    set mode(value: string) {
        this.modeValue = value === 'view' ? 'view' : 'edit';
        this.applyMode();
    }

    get dataBase(): string {
        return this.dataBaseValue;
    }

    set dataBase(value: string) {
        this.dataBaseValue = value || 'desk/data';
        this.store.setBase(this.dataBaseValue);
    }

    connectedCallback(): void {
        if (this.grid) {
            return;
        }
        const useShadow = this.getAttribute('dom') === 'shadow';
        if (useShadow) {
            const shadow = this.shadowRoot ?? this.attachShadow({ mode: 'open' });
            const style = document.createElement('style');
            style.textContent = (gridstackCss as unknown as string) + LOCAL_CSS;
            shadow.appendChild(style);
            this.root = shadow;
        } else {
            if (!lightCssInjected) {
                const style = document.createElement('style');
                style.id = 'desk-dashboard-styles';
                style.textContent = (gridstackCss as unknown as string) + LOCAL_CSS;
                document.head.appendChild(style);
                lightCssInjected = true;
            }
            this.root = this;
        }

        this.toolbar = document.createElement('div');
        this.toolbar.className = 'dd-toolbar';
        this.toolbar.innerHTML = '<span class="dd-palette-title"></span>' + WIDGET_TYPES.map(type => {
            const size = WIDGETS[type].defaults;
            return `<div class="dd-palette-item" data-type="${type}" gs-w="${size.w}" gs-h="${size.h}"></div>`;
        }).join('');
        this.renderPalette();
        this.gridHost = document.createElement('div');
        this.gridHost.className = 'grid-stack dd-grid';
        // GridStack 在初始化时用 el.parentElement.clientWidth 兜底取宽度；shadow root 不是元素，
        // grid 直接挂在 shadow root 下会因 parentElement 为 null 而抛错 —— 必须包一层容器。
        const frame = document.createElement('div');
        frame.className = 'dd-frame';
        frame.appendChild(this.gridHost);
        this.linkBar = document.createElement('div');
        this.linkBar.className = 'dd-linkbar';
        this.linkBar.hidden = true;
        this.root.appendChild(this.toolbar);
        this.root.appendChild(this.linkBar);
        this.root.appendChild(frame);

        const grid = GridStack.init({
            column: 12,
            cellHeight: 80,
            margin: 6,
            acceptWidgets: (el: Element) => el.classList.contains('dd-palette-item'),
            columnOpts: { breakpoints: [{ w: 768, c: 1 }] },
            draggable: { handle: '.dd-head', cancel: 'button,select,input,label' },
            resizable: { handles: 'se,e,s' }
        }, this.gridHost);
        if (!grid) {
            return;
        }
        this.grid = grid;

        const paletteItems = Array.from(this.toolbar.querySelectorAll<HTMLElement>('.dd-palette-item'));
        // 拖入源必须带尺寸，否则 GridStack 拖到网格上时没有 w/h 可用
        GridStack.setupDragIn(paletteItems, { appendTo: 'body', helper: 'clone' },
            paletteItems.map(item => WIDGETS[item.dataset.type as WidgetType].defaults));

        grid.on('change', () => this.emitLayout());
        grid.on('resizestop', (_event: Event, el: GridItemHTMLElement) => {
            const id = el.gridstackNode?.id;
            if (id) {
                this.widgets.get(String(id))?.chart?.resize();
            }
        });
        grid.on('dropped', (_event: Event, _previous: GridStackNode | undefined, node: GridStackNode | undefined) => {
            if (node) {
                this.onDropped(node);
            }
        });
        document.addEventListener('visibilitychange', this.onVisibility);

        this.applyMode();
        this.rebuild();
    }

    disconnectedCallback(): void {
        document.removeEventListener('visibilitychange', this.onVisibility);
        for (const runtime of this.widgets.values()) {
            this.disposeRuntime(runtime);
        }
        this.widgets.clear();
        this.grid?.destroy(false);
        this.grid = null;
        if (this.root) {
            this.root.replaceChildren();
        }
    }

    /** 增量更新：只改这一个组件，渲染方式（图表/HTML）不变时不重建 ECharts 实例。 */
    updateWidget(json: string): void {
        const def = JSON.parse(json) as WidgetDef;
        const runtime = this.widgets.get(def.id);
        if (!runtime) {
            return;
        }
        const previousRender = runtime.kind?.render;
        runtime.def = { ...def, layout: runtime.def.layout };
        if (!emits(runtime.def) && this.linkage.removeSource(def.id)) {
            this.linkageChanged();
        }
        runtime.kind = this.safeKind(runtime.def.type);
        runtime.titleEl.textContent = runtime.def.title ?? runtime.def.id;
        this.renderActions(runtime);
        if (runtime.kind?.render !== previousRender) {
            this.mountBody(runtime);
        }
        this.schedule(runtime);
        void this.load(runtime);
    }

    /** 所有图表都触发过 finished（动画结束）后 resolve；超时也 resolve，返回是否全部结束。 */
    whenSettled(timeoutMs = 5000): Promise<boolean> {
        const charts = Array.from(this.widgets.values()).map(r => r.chart).filter((c): c is echarts.ECharts => c !== null);
        const waits = charts.map(chart => new Promise<void>(resolve => {
            let timer = 0;
            const done = () => {
                window.clearTimeout(timer);
                chart.off('finished', onFinished);
                resolve();
            };
            // finished 在每次渲染完成后触发；300 ms 内没有新的渲染就认为已结束
            const onFinished = () => {
                window.clearTimeout(timer);
                timer = window.setTimeout(done, 300);
            };
            chart.on('finished', onFinished);
            timer = window.setTimeout(done, 600);
        }));
        return Promise.race([
            Promise.all(waits).then(() => true),
            new Promise<boolean>(resolve => window.setTimeout(() => resolve(false), timeoutMs))
        ]);
    }

    /** 设计器新增组件（如"复制"）：放到定义里的位置，GridStack 有冲突时自动下移。 */
    addWidget(json: string): void {
        const def = JSON.parse(json) as WidgetDef;
        if (!this.grid || this.widgets.has(def.id)) {
            return;
        }
        this.addRuntime(def);
        this.selectWidget(def.id);
        this.emitLayout();
    }

    removeWidget(id: string): void {
        const runtime = this.widgets.get(id);
        if (!runtime || !this.grid) {
            return;
        }
        this.disposeRuntime(runtime);
        this.widgets.delete(id);
        this.grid.removeWidget(runtime.item, true, false);
        if (this.linkage.removeSource(id)) {
            this.linkageChanged();
        } else {
            this.renderLinkBar();
        }
        this.emitLayout();
    }

    selectWidget(id: string | null): void {
        for (const runtime of this.widgets.values()) {
            runtime.item.classList.toggle('dd-selected', runtime.def.id === id);
        }
    }

    refreshAll(): void {
        for (const runtime of this.widgets.values()) {
            void this.load(runtime);
        }
    }

    /** 当前联动选择（JSON 数组：{source, field, predicate}）。 */
    getLinkage(): string {
        return JSON.stringify(this.linkage.list());
    }

    clearLinkage(): void {
        if (this.linkage.clear()) {
            this.linkageChanged();
        }
    }

    /** 暂停/恢复全部自动刷新；恢复时立即补刷开了自动刷新的组件。 */
    setRefreshPaused(paused: boolean): void {
        if (this.refreshPaused === paused) {
            return;
        }
        this.refreshPaused = paused;
        if (!paused) {
            for (const runtime of this.widgets.values()) {
                if ((runtime.def.refreshSeconds ?? 0) > 0) {
                    void this.load(runtime);
                }
            }
        }
        this.renderLinkBar();
    }

    isRefreshPaused(): boolean {
        return this.refreshPaused;
    }

    /** 测试用：第 seriesIndex 个系列第 dataIndex 项在页面上的坐标（柱/扇区/散点/树节点的中心）。 */
    itemPoint(id: string, seriesIndex: number, dataIndex: number): { x: number; y: number } | null {
        const runtime = this.widgets.get(id);
        const chart = runtime?.chart as unknown as { getModel(): any } | null;
        if (!runtime || !chart) {
            return null;
        }
        const layout = chart.getModel().getSeriesByIndex(seriesIndex)?.getData().getItemLayout(dataIndex);
        if (!layout) {
            return null;
        }
        let x: number;
        let y: number;
        if (Array.isArray(layout)) {
            [x, y] = layout;
        } else if (layout.cx !== undefined) {
            const angle = (layout.startAngle + layout.endAngle) / 2;
            const r = ((layout.r0 ?? 0) + layout.r) / 2;
            x = layout.cx + r * Math.cos(angle);
            y = layout.cy + r * Math.sin(angle);
        } else if (layout.width !== undefined) {
            x = layout.x + layout.width / 2;
            y = layout.y + layout.height / 2;
        } else {
            x = layout.x;
            y = layout.y;
        }
        const box = runtime.body.getBoundingClientRect();
        return { x: box.left + x, y: box.top + y };
    }

    getStats(): Record<string, unknown> {
        const result: Record<string, unknown> = {};
        for (const [id, runtime] of this.widgets) {
            result[id] = {
                type: runtime.def.type,
                instance: runtime.instanceSeq,
                fetches: runtime.fetches,
                lastError: runtime.lastError,
                mappingError: runtime.mappingError,
                rows: runtime.frame?.rows.length ?? 0,
                viewRows: runtime.view?.rows.length ?? 0,
                truncated: runtime.frame?.truncated ?? false,
                title: runtime.titleEl.textContent,
                width: runtime.body.clientWidth,
                height: runtime.body.clientHeight,
                canvasWidth: runtime.body.querySelector('canvas')?.clientWidth ?? 0,
                rendered: runtime.model !== null && runtime.mappingError === null,
                compact: runtime.compact
            };
        }
        return result;
    }

    /** 实际发出的取数请求数（合并后的），测试用。 */
    getRequestCount(): number {
        return this.store.requests;
    }

    getLayout(): string {
        return JSON.stringify(this.currentLayout());
    }

    // ------------------------------------------------------------ 导出与打印

    /** 组件的 SVG（带标题），尺寸取组件当前显示尺寸。表格/筛选器没有 SVG。 */
    exportSvg(id: string): string {
        const runtime = this.widgets.get(id);
        if (!runtime || !runtime.model || !runtime.kind?.svg) {
            return '';
        }
        const width = Math.max(runtime.body.clientWidth, 200);
        const height = Math.max(runtime.body.clientHeight, 120) + 32;
        const title = runtime.def.title ?? runtime.def.id;
        if (runtime.model.kind === 'kpi') {
            const kpi = runtime.model;
            const compare = kpi.compareText ? `${this.label('vs', kpi.compareText)}  ${kpi.deltaText}` : '';
            return `<svg xmlns="http://www.w3.org/2000/svg" width="${width}" height="${height}" viewBox="0 0 ${width} ${height}">`
                + `<rect width="100%" height="100%" fill="#fff"/>`
                + `<text x="${width / 2}" y="22" text-anchor="middle" font-size="14" font-weight="600" font-family="sans-serif">${escapeHtml(title)}</text>`
                + (kpi.label ? `<text x="${width / 2}" y="${height / 2 - 14}" text-anchor="middle" font-size="12" fill="#5c6573" font-family="sans-serif">${escapeHtml(kpi.label)}</text>` : '')
                + `<text x="${width / 2}" y="${height / 2 + 22}" text-anchor="middle" font-size="36" font-weight="700" font-family="sans-serif">${escapeHtml(kpi.text)}</text>`
                + (compare ? `<text x="${width / 2}" y="${height / 2 + 46}" text-anchor="middle" font-size="12" fill="#5c6573" font-family="sans-serif">${escapeHtml(compare)}</text>` : '')
                + `</svg>`;
        }
        if (runtime.model.kind !== 'chart') {
            return '';
        }
        const chart = echarts.init(null, undefined, { renderer: 'svg', ssr: true, width, height });
        try {
            const option = optionFor(runtime.model, runtime.body.clientWidth);
            const grid = option.grid && !Array.isArray(option.grid) ? option.grid as Record<string, unknown> : undefined;
            chart.setOption({
                ...option,
                animation: false,
                backgroundColor: '#fff',
                title: { text: title, left: 'center', top: 4, textStyle: { fontSize: 14 } },
                ...(option.legend && !Array.isArray(option.legend) ? { legend: { ...(option.legend as Record<string, unknown>), top: 28 } } : {}),
                ...(grid ? { grid: { ...grid, top: 60 } } : {})
            });
            return chart.renderToSVGString();
        } catch (e) {
            console.error('desk-dashboard: svg export failed', e);
            return '';
        } finally {
            chart.dispose();
        }
    }

    downloadSvg(id: string): void {
        const svg = this.exportSvg(id);
        if (svg) {
            this.download(new Blob([svg], { type: 'image/svg+xml' }), `${this.fileBase(id)}.svg`);
        }
    }

    /** 当前数据写成 xlsx 并下载（表格按显示列与排序）。返回 JSON 字符串 {bytes, ms, rows}，测试用。 */
    async exportExcel(id: string): Promise<string> {
        const runtime = this.widgets.get(id);
        const data = runtime?.view ?? runtime?.frame;
        if (!runtime || !data) {
            return '{}';
        }
        const started = performance.now();
        let header: string[];
        let fields: string[];
        // 导出看到的数据：联动过滤后的行
        let rows = data.rows;
        if (runtime.model?.kind === 'table') {
            header = runtime.model.columns.map(c => c.label);
            fields = runtime.model.columns.map(c => c.field);
            rows = sortRows(rows, runtime.sortField, runtime.sortDir);
        } else {
            header = data.columns;
            fields = data.columns;
        }
        const cell = (value: unknown): string | number | boolean | null =>
            value === null || value === undefined ? null
                : typeof value === 'number' || typeof value === 'boolean' || typeof value === 'string' ? value
                    : JSON.stringify(value);
        const body = rows.map(row => fields.map(field => cell(row[field])));
        const writeExcelFile = (await import('write-excel-file/browser')).default;
        const blob = await writeExcelFile([header, ...body]).toBlob();
        const ms = Math.round(performance.now() - started);
        this.download(blob, `${this.fileBase(id)}.xlsx`);
        return JSON.stringify({ bytes: blob.size, ms, rows: body.length });
    }

    /**
     * 独立打印页（A4 横向，desk/print.ts 分页，组件不跨页）：图表/KPI 为 SVG 图片，表格从当前页起打印放得下的行，
     * 筛选器打印当前取值；第一页标题下是打印时间与联动选择。所见即所得：联动过滤、高亮与表格排序都照当前状态。
     */
    buildPrintHtml(title: string): string {
        const runtimes = Array.from(this.widgets.values());
        const boxes = runtimes.map(r => r.def.layout);
        const pages = paginate(boxes).map(page => ({
            page,
            cells: page.items.map(i => this.printCell(runtimes[i], cellHeight(boxes[i].h, page.rowPx, A4_LANDSCAPE.gap)))
        }));
        const selections = this.linkage.list();
        const meta = [
            this.label('printedAt', new Date().toLocaleString()),
            selections.length ? `${this.label('linkage')} ${selections.map(describe).join('; ')}` : ''
        ];
        return printDocument({ title, meta, pages });
    }

    /** 打印页的页数（测试用）。 */
    printPageCount(): number {
        return paginate(Array.from(this.widgets.values()).map(r => r.def.layout)).length;
    }

    private printCell(runtime: WidgetRuntime, height: number): PrintCell {
        const box = runtime.def.layout;
        const heading = `<h2>${escapeHtml(runtime.def.title ?? runtime.def.id)}</h2>`;
        const model = runtime.model;
        if (model?.kind === 'table') {
            const fit = tableRowsFit(height);
            const total = model.rows.length;
            const start = Math.min(runtime.page * model.pageSize, total);
            const count = Math.min(model.pageSize, fit, total - start);
            return {
                box, cls: 'table',
                html: heading + this.tableHtml(runtime, model, false, count)
                    + `<div class="foot">${escapeHtml(this.label('page', count ? start + 1 : 0, start + count, total))}</div>`
            };
        }
        if (model?.kind === 'filter') {
            return { box, cls: 'filter', html: heading + `<div class="value">${escapeHtml(this.filterText(runtime, model))}</div>` };
        }
        const svg = this.exportSvg(runtime.def.id);
        if (svg) {
            return {
                box, cls: 'image',
                html: `<img alt="${escapeHtml(runtime.def.title ?? runtime.def.id)}" src="data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg)}">`
            };
        }
        // 没有数据或映射错误：仍占位，写明原因
        const reason = runtime.mappingError ?? (runtime.lastError ? this.label('fetchFailed', runtime.lastError) : this.label('noData'));
        return { box, cls: 'filter', html: heading + `<div class="value">${escapeHtml(reason)}</div>` };
    }

    private filterText(runtime: WidgetRuntime, model: FilterModel): string {
        const values = runtime.filterValues.filter(v => v !== null && v !== undefined && v !== '');
        if (model.control === 'date-range') {
            const [from, to] = runtime.filterValues;
            return from || to ? `${from || '…'} – ${to || '…'}` : this.label('all');
        }
        return values.length ? values.map(toLabel).join(', ') : this.label('all');
    }

    printDashboard(title: string): void {
        const frame = document.createElement('iframe');
        frame.style.cssText = 'position:fixed;width:0;height:0;border:0;right:0;bottom:0';
        document.body.appendChild(frame);
        const doc = frame.contentDocument!;
        doc.open();
        doc.write(this.buildPrintHtml(title));
        doc.close();
        const images = Array.from(doc.images);
        Promise.all(images.map(img => img.complete ? Promise.resolve() : new Promise(done => { img.onload = img.onerror = done; })))
            .then(() => {
                frame.contentWindow!.focus();
                frame.contentWindow!.print();
                window.setTimeout(() => frame.remove(), 1000);
            });
    }

    private download(blob: Blob, name: string): void {
        const url = URL.createObjectURL(blob);
        const link = document.createElement('a');
        link.href = url;
        link.download = name;
        document.body.appendChild(link);
        link.click();
        link.remove();
        window.setTimeout(() => URL.revokeObjectURL(url), 10_000);
    }

    private fileBase(id: string): string {
        const runtime = this.widgets.get(id);
        const title = runtime?.def.title ?? id;
        return title.replace(/[\\/:*?"<>|\s]+/g, '_').slice(0, 60) || id;
    }

    // ------------------------------------------------------------ 构建

    private renderPalette(): void {
        if (!this.toolbar) {
            return;
        }
        const title = this.toolbar.querySelector('.dd-palette-title');
        if (title) {
            title.textContent = this.label('palette');
        }
        this.toolbar.querySelectorAll<HTMLElement>('.dd-palette-item').forEach(item => {
            item.textContent = this.label(item.dataset.type ?? '');
        });
    }

    private rebuild(): void {
        if (!this.grid) {
            return;
        }
        for (const runtime of this.widgets.values()) {
            this.disposeRuntime(runtime);
        }
        this.widgets.clear();
        this.linkage.clear();
        this.suppressChange = true;
        this.grid.removeAll(true);
        let def: DashboardDef = { widgets: [] };
        if (this.definitionValue) {
            try {
                def = JSON.parse(this.definitionValue) as DashboardDef;
            } catch (e) {
                console.error('desk-dashboard: invalid definition JSON', e);
            }
        }
        this.grid.batchUpdate(true);
        for (const widget of def.widgets ?? []) {
            this.addRuntime(widget);
        }
        this.grid.batchUpdate(false);
        this.suppressChange = false;
    }

    private safeKind(type: string): WidgetKind | null {
        try {
            return kindFor(type);
        } catch {
            return null;
        }
    }

    private addRuntime(def: WidgetDef): WidgetRuntime {
        const item = document.createElement('div') as unknown as GridItemHTMLElement;
        item.className = 'grid-stack-item';
        const content = document.createElement('div');
        content.className = 'grid-stack-item-content';
        const head = document.createElement('div');
        head.className = 'dd-head';
        const titleEl = document.createElement('span');
        titleEl.className = 'dd-title';
        titleEl.textContent = def.title ?? def.id;
        const badgeEl = document.createElement('span');
        badgeEl.className = 'dd-badge';
        const metaEl = document.createElement('span');
        metaEl.className = 'dd-meta';
        const actionsEl = document.createElement('span');
        actionsEl.className = 'dd-actions';
        head.append(titleEl, badgeEl, metaEl, actionsEl);
        const body = document.createElement('div');
        body.className = 'dd-body';
        content.append(head, body);
        item.appendChild(content);
        item.dataset.widgetId = def.id;
        item.dataset.widgetType = def.type;
        head.addEventListener('click', () => this.select(def.id));

        const layout = def.layout ?? { x: 0, y: 0, ...(WIDGETS[def.type]?.defaults ?? { w: 4, h: 3 }) };
        def = { ...def, layout };
        this.grid!.makeWidget(item, { id: def.id, ...layout });
        const runtime: WidgetRuntime = {
            def, kind: this.safeKind(def.type), item, titleEl, metaEl, badgeEl, actionsEl, body,
            chart: null, instanceSeq: 0, fetches: 0, lastError: null, mappingError: null, frame: null, view: null, model: null, compact: false,
            timer: null, observer: null, loadSeq: 0, sortField: null, sortDir: 'asc', page: 0, filterValues: [], pageRows: []
        };
        this.widgets.set(def.id, runtime);
        this.renderActions(runtime);
        this.mountBody(runtime);
        this.schedule(runtime);
        void this.load(runtime);
        this.renderLinkBar();
        return runtime;
    }

    private renderActions(runtime: WidgetRuntime): void {
        runtime.actionsEl.replaceChildren();
        const actions: Array<[string, string]> = [];
        if (runtime.kind?.svg) {
            actions.push(['svg', 'SVG']);
        }
        if (runtime.kind?.excel) {
            actions.push(['xlsx', 'XLSX']);
        }
        for (const [action, text] of actions) {
            const button = document.createElement('button');
            button.type = 'button';
            button.dataset.action = action;
            button.textContent = text;
            // 按钮不参与拖拽与选中
            button.addEventListener('mousedown', event => event.stopPropagation());
            button.addEventListener('click', event => {
                event.stopPropagation();
                if (action === 'svg') {
                    this.downloadSvg(runtime.def.id);
                } else {
                    void this.exportExcel(runtime.def.id);
                }
            });
            runtime.actionsEl.appendChild(button);
        }
    }

    private mountBody(runtime: WidgetRuntime): void {
        runtime.observer?.disconnect();
        runtime.observer = null;
        runtime.chart?.dispose();
        runtime.chart = null;
        runtime.body.replaceChildren();
        if (runtime.kind?.render !== 'chart') {
            return;
        }
        runtime.chart = echarts.init(runtime.body, undefined, { renderer: 'canvas' });
        runtime.instanceSeq = ++instanceCounter;
        runtime.chart.on('click', params => this.onChartClick(runtime, params as unknown as ClickParams & { event?: { event?: MouseEvent } }));
        runtime.observer = new ResizeObserver(() => {
            runtime.chart?.resize();
            // 跨过窄组件阈值时换 option（例如饼图外侧标签改为图例）
            const model = runtime.model;
            if (runtime.chart && model?.kind === 'chart' && model.compact) {
                const option = optionFor(model, runtime.body.clientWidth);
                if ((option === model.compact.option) !== runtime.compact) {
                    runtime.compact = !runtime.compact;
                    runtime.chart.setOption(option, true);
                }
            }
        });
        runtime.observer.observe(runtime.body);
    }

    private schedule(runtime: WidgetRuntime): void {
        if (runtime.timer !== null) {
            window.clearInterval(runtime.timer);
            runtime.timer = null;
        }
        const seconds = runtime.def.refreshSeconds ?? 0;
        if (seconds > 0) {
            runtime.timer = window.setInterval(() => {
                if (document.visibilityState === 'visible' && !this.refreshPaused) {
                    void this.load(runtime);
                }
            }, seconds * 1000);
        }
        this.renderLinkBar();
    }

    // ------------------------------------------------------------ 取数与渲染

    private async load(runtime: WidgetRuntime): Promise<void> {
        const source = runtime.def.source;
        if (!runtime.kind) {
            this.showMessage(runtime, this.label('err.unknownType', runtime.def.type), true);
            return;
        }
        if (!source || !source.service) {
            if (runtime.def.type === 'filter') {
                // 没有数据源的筛选器：候选值取自其他组件已到达的数据
                runtime.frame = this.pooledFrame(runtime.def.mapping?.field);
                runtime.metaEl.textContent = '';
                this.render(runtime);
            } else {
                runtime.metaEl.textContent = '';
                this.showMessage(runtime, this.label('noSource'), false);
            }
            return;
        }
        const seq = ++runtime.loadSeq;
        runtime.fetches++;
        if (!runtime.frame) {
            runtime.metaEl.textContent = this.label('loading');
        }
        const maxRows = Number(runtime.def.options?.maxRows ?? DEFAULT_MAX_ROWS);
        try {
            const frame = await this.store.load(source, maxRows);
            if (seq !== runtime.loadSeq || !this.widgets.has(runtime.def.id)) {
                return; // 有更新的请求或组件已删除
            }
            runtime.frame = frame;
            runtime.lastError = null;
            this.render(runtime);
            this.refreshPooledFilters(runtime);
        } catch (e) {
            if (seq !== runtime.loadSeq) {
                return;
            }
            // 刷新失败：保留旧数据，只显示错误角标
            runtime.lastError = e instanceof Error ? e.message : String(e);
            this.updateHead(runtime);
            if (!runtime.frame) {
                this.showMessage(runtime, this.label('fetchFailed', runtime.lastError), true);
            }
        }
    }

    private render(runtime: WidgetRuntime): void {
        const frame = runtime.frame;
        if (!frame || !runtime.kind) {
            return;
        }
        try {
            runtime.view = applyLinkage(runtime.def, frame, this.linkage);
            runtime.model = buildWidget(runtime.def, runtime.view, highlightFor(runtime.def, this.linkage));
            runtime.mappingError = null;
        } catch (e) {
            runtime.model = null;
            runtime.mappingError = e instanceof MappingError ? this.label(`err.${e.key}`, ...e.args)
                : this.label('err.render', e instanceof Error ? e.message : String(e));
            this.updateHead(runtime);
            this.showMessage(runtime, runtime.mappingError, true);
            return;
        }
        this.updateHead(runtime);
        const model = runtime.model;
        if (model.kind === 'chart') {
            if (!runtime.chart) {
                this.mountBody(runtime);
            }
            runtime.body.querySelector(':scope > .dd-message')?.remove();
            try {
                const option = optionFor(model, runtime.body.clientWidth);
                runtime.compact = option !== model.option;
                runtime.chart!.setOption(option, true);
            } catch (e) {
                runtime.mappingError = this.label('err.render', e instanceof Error ? e.message : String(e));
                this.showMessage(runtime, runtime.mappingError, true);
            }
            return;
        }
        if (model.kind === 'kpi') {
            this.renderKpi(runtime, model);
        } else if (model.kind === 'table') {
            this.renderTable(runtime, model);
        } else {
            this.renderFilter(runtime, model);
        }
    }

    private updateHead(runtime: WidgetRuntime): void {
        const frame = runtime.frame;
        const view = runtime.view;
        const filtered = !!frame && !!view && view !== frame;
        runtime.metaEl.textContent = !frame || !runtime.def.source?.service ? ''
            : filtered ? this.label('rowsFiltered', view!.rows.length, frame.rows.length, runtime.fetches)
                : this.label('rows', frame.rows.length, runtime.fetches);
        runtime.metaEl.classList.toggle('dd-linked', filtered);
        runtime.badgeEl.className = 'dd-badge';
        runtime.badgeEl.textContent = '';
        runtime.badgeEl.title = '';
        if (runtime.lastError) {
            runtime.badgeEl.classList.add('dd-error-badge');
            runtime.badgeEl.textContent = '⚠';
            runtime.badgeEl.title = this.label('fetchFailed', runtime.lastError);
        } else if (frame?.truncated) {
            runtime.badgeEl.classList.add('dd-trunc-badge');
            runtime.badgeEl.textContent = '⋯';
            runtime.badgeEl.title = filtered ? this.label('truncatedLinked', frame.rows.length, frame.totalRows)
                : this.label('truncated', frame.rows.length, frame.totalRows);
        }
    }

    private showMessage(runtime: WidgetRuntime, text: string, error: boolean): void {
        let message = runtime.body.querySelector<HTMLElement>(':scope > .dd-message');
        if (runtime.kind?.render !== 'chart') {
            runtime.body.replaceChildren();
            message = null;
        }
        if (!message) {
            message = document.createElement('div');
            message.className = 'dd-message';
            if (runtime.chart) {
                // 图表实例保留（下次成功渲染直接复用），消息盖在上面
                message.style.cssText = 'position:absolute;inset:0;background:#fff;z-index:1';
                runtime.chart.clear();
            }
            runtime.body.appendChild(message);
        }
        message.classList.toggle('dd-mapping-error', error);
        message.textContent = text;
    }

    private renderKpi(runtime: WidgetRuntime, model: KpiModel): void {
        const invert = runtime.def.options?.invertColors === true;
        const trend = model.delta === null ? '' : model.delta >= 0 ? 'dd-up' : 'dd-down';
        runtime.body.innerHTML = `<div class="dd-kpi${invert ? ' dd-invert' : ''}">`
            + (model.label ? `<div class="dd-kpi-label">${escapeHtml(model.label)}</div>` : '')
            + `<div class="dd-kpi-value">${escapeHtml(model.text)}</div>`
            + (model.compareText ? `<div class="dd-kpi-compare">${escapeHtml(this.label('vs', model.compareText))} `
                + `<span class="${trend}">${escapeHtml(model.deltaText)}</span></div>` : '')
            + `</div>`;
    }

    /** 当前页的表格；limit 给出时只取前 limit 行（打印页按格子高度裁行）。 */
    private tableHtml(runtime: WidgetRuntime, model: TableModel, interactive: boolean, limit?: number): string {
        const rows = sortRows(model.rows, runtime.sortField, runtime.sortDir);
        const start = runtime.page * model.pageSize;
        const pageRows = rows.slice(start, start + Math.min(model.pageSize, limit ?? model.pageSize));
        if (interactive) {
            runtime.pageRows = pageRows;
        }
        // 本表格发出的选择：选中单元格高亮，同字段未选中的行变淡
        const own = interactive ? highlightFor(runtime.def, this.linkage) : [];
        const clickable = interactive && emits(runtime.def);
        const head = model.columns.map(c => {
            const arrow = runtime.sortField === c.field ? (runtime.sortDir === 'asc' ? ' ▲' : ' ▼') : '';
            const width = c.width ? ` style="width:${Number(c.width)}px"` : '';
            return `<th data-field="${escapeHtml(c.field)}"${width} class="${c.numeric ? 'dd-num' : ''}">${escapeHtml(c.label)}${interactive ? arrow : ''}</th>`;
        }).join('');
        const body = pageRows.map((row, r) => {
            const dim = own.length > 0 && own.some(h => model.columns.some(c => c.field === h.field) && !matches(row[h.field], h.predicate));
            return `<tr${dim ? ' class="dd-dim"' : ''}>` + model.columns.map(c => {
                const value = row[c.field];
                const text = value === null || value === undefined ? ''
                    : c.numeric || c.format ? formatValue(value, c.format) : toLabel(value);
                const hl = own.some(h => h.field === c.field && matches(value, h.predicate));
                const cls = [c.numeric ? 'dd-num' : '', clickable ? 'dd-click' : '', hl ? 'dd-hl' : ''].filter(Boolean).join(' ');
                const data = clickable ? ` data-r="${r}" data-f="${escapeHtml(c.field)}"` : '';
                return `<td class="${cls}"${data}>${escapeHtml(text)}</td>`;
            }).join('') + '</tr>';
        }).join('');
        return `<table class="dd-table"><thead><tr>${head}</tr></thead><tbody>${body}</tbody></table>`;
    }

    private renderTable(runtime: WidgetRuntime, model: TableModel): void {
        const total = model.rows.length;
        const pages = Math.max(1, Math.ceil(total / model.pageSize));
        runtime.page = Math.min(runtime.page, pages - 1);
        const start = runtime.page * model.pageSize;
        runtime.body.innerHTML = `<div class="dd-table-wrap"><div class="dd-table-scroll">${this.tableHtml(runtime, model, true)}</div>`
            + `<div class="dd-pager"><button type="button" data-page="prev"${runtime.page === 0 ? ' disabled' : ''}>‹</button>`
            + `<span>${escapeHtml(this.label('page', total ? start + 1 : 0, Math.min(start + model.pageSize, total), total))}</span>`
            + `<button type="button" data-page="next"${runtime.page >= pages - 1 ? ' disabled' : ''}>›</button></div></div>`;
        runtime.body.querySelectorAll<HTMLElement>('th[data-field]').forEach(th => th.addEventListener('click', () => {
            const field = th.dataset.field!;
            if (runtime.sortField === field) {
                runtime.sortDir = runtime.sortDir === 'asc' ? 'desc' : 'asc';
            } else {
                runtime.sortField = field;
                runtime.sortDir = 'asc';
            }
            runtime.page = 0;
            this.renderTable(runtime, model);
        }));
        runtime.body.querySelectorAll<HTMLElement>('td[data-f]').forEach(td => td.addEventListener('click', event => {
            const row = runtime.pageRows[Number(td.dataset.r)];
            const field = td.dataset.f!;
            if (row && this.linkage.toggle(runtime.def.id, field, row[field], event.ctrlKey || event.metaKey)) {
                this.linkageChanged();
            }
        }));
        runtime.body.querySelectorAll<HTMLButtonElement>('button[data-page]').forEach(button => {
            button.addEventListener('mousedown', event => event.stopPropagation());
            button.addEventListener('click', () => {
                runtime.page += button.dataset.page === 'next' ? 1 : -1;
                this.renderTable(runtime, model);
            });
        });
    }

    private renderFilter(runtime: WidgetRuntime, model: FilterModel): void {
        const id = `dd-f-${runtime.def.id}`;
        // 按 toLabel 比较：别的组件（如图表点击）发来的值可能是类目文字，候选值是原始类型
        const selected = new Set(runtime.filterValues.map(v => toLabel(v)));
        let control = '';
        if (model.control === 'multi') {
            control = `<div class="dd-filter-multi">` + model.choices.map((c, i) =>
                `<label><input type="checkbox" data-index="${i}"${selected.has(toLabel(c.value)) ? ' checked' : ''}> ${escapeHtml(c.label)}</label>`).join('') + `</div>`;
        } else if (model.control === 'text') {
            control = `<input type="search" id="${id}" value="${escapeHtml(String(runtime.filterValues[0] ?? ''))}">`;
        } else if (model.control === 'date-range') {
            control = `<div class="dd-filter-range"><input type="date" data-bound="0" value="${escapeHtml(String(runtime.filterValues[0] ?? ''))}">`
                + `–<input type="date" data-bound="1" value="${escapeHtml(String(runtime.filterValues[1] ?? ''))}"></div>`;
        } else {
            control = `<select id="${id}"><option value="-1">${escapeHtml(this.label('all'))}</option>` + model.choices.map((c, i) =>
                `<option value="${i}"${selected.has(toLabel(c.value)) ? ' selected' : ''}>${escapeHtml(c.label)}</option>`).join('') + `</select>`;
        }
        // 组件有标题时不再重复字段名
        const caption = runtime.def.title ? '' : `<label for="${id}">${escapeHtml(model.field)}</label>`;
        runtime.body.innerHTML = `<div class="dd-filter">${caption}${control}</div>`;
        const emit = (values: unknown[]) => {
            runtime.filterValues = values;
            this.dispatchEvent(new CustomEvent('filter-changed', {
                detail: { widgetId: runtime.def.id, field: model.field, control: model.control, values }
            }));
            if (!emits(runtime.def)) {
                return;
            }
            const predicate: Predicate = model.control === 'text' ? { op: 'contains', text: String(values[0] ?? '') }
                : model.control === 'date-range' ? { op: 'between', from: (values[0] as string | null) ?? null, to: (values[1] as string | null) ?? null }
                    : { op: 'in', values };
            const changed = this.linkage.set({ source: runtime.def.id, field: model.field, predicate });
            if (changed) {
                this.linkageChanged();
            }
        };
        runtime.body.querySelectorAll<HTMLElement>('input,select').forEach(el => el.addEventListener('mousedown', e => e.stopPropagation()));
        if (model.control === 'multi') {
            runtime.body.querySelectorAll<HTMLInputElement>('input[type=checkbox]').forEach(box => box.addEventListener('change', () => {
                emit(Array.from(runtime.body.querySelectorAll<HTMLInputElement>('input[type=checkbox]:checked'))
                    .map(b => model.choices[Number(b.dataset.index)].value));
            }));
        } else if (model.control === 'text') {
            runtime.body.querySelector('input')!.addEventListener('change', e => {
                const text = (e.target as HTMLInputElement).value;
                emit(text ? [text] : []);
            });
        } else if (model.control === 'date-range') {
            runtime.body.querySelectorAll<HTMLInputElement>('input[type=date]').forEach(input => input.addEventListener('change', () => {
                const bounds = Array.from(runtime.body.querySelectorAll<HTMLInputElement>('input[type=date]')).map(i => i.value || null);
                emit(bounds.every(b => b === null) ? [] : bounds);
            }));
        } else {
            runtime.body.querySelector('select')!.addEventListener('change', e => {
                const index = Number((e.target as HTMLSelectElement).value);
                emit(index < 0 ? [] : [model.choices[index].value]);
            });
        }
    }

    /** 无数据源筛选器的候选：所有含该字段的组件数据合起来。 */
    private pooledFrame(field: string | undefined): Frame {
        const rows: Record<string, unknown>[] = [];
        if (field) {
            for (const other of this.widgets.values()) {
                if (other.frame && other.def.type !== 'filter' && other.frame.columns.includes(field)) {
                    for (const row of other.frame.rows) {
                        rows.push({ [field]: row[field] });
                    }
                }
            }
        }
        return { columns: field ? [field] : [], types: [''], kinds: ['other'], rows, totalRows: rows.length, truncated: false };
    }

    private refreshPooledFilters(changed: WidgetRuntime): void {
        if (changed.def.type === 'filter') {
            return;
        }
        for (const runtime of this.widgets.values()) {
            const field = runtime.def.mapping?.field;
            if (runtime.def.type === 'filter' && !runtime.def.source?.service && field && changed.frame?.columns.includes(field)) {
                runtime.frame = this.pooledFrame(field);
                this.render(runtime);
            }
        }
    }

    // ------------------------------------------------------------ 联动

    private onChartClick(runtime: WidgetRuntime, params: ClickParams & { event?: { event?: MouseEvent } }): void {
        const target = clickTarget(runtime.def, params);
        if (!target) {
            return;
        }
        const native = params.event?.event;
        const additive = !!native && (native.ctrlKey || native.metaKey);
        let changed: boolean;
        if (target.predicate) {
            // 路径树：再次点击同一节点取消
            const current = this.linkage.get(target.field);
            const same = current?.source === runtime.def.id && JSON.stringify(current.predicate) === JSON.stringify(target.predicate);
            changed = same ? this.linkage.remove(target.field)
                : this.linkage.set({ source: runtime.def.id, field: target.field, predicate: target.predicate });
        } else {
            changed = this.linkage.toggle(runtime.def.id, target.field, target.value, additive);
        }
        if (changed) {
            this.linkageChanged();
        }
    }

    /** 选择变了：同步筛选器控件、所有组件在已缓存数据上重绘、更新联动条、通知外部。 */
    private linkageChanged(): void {
        for (const runtime of this.widgets.values()) {
            const field = runtime.def.mapping?.field;
            if (runtime.def.type === 'filter' && field) {
                runtime.filterValues = this.filterValuesFor(runtime.def.id, field, runtime.filterValues);
            }
        }
        for (const runtime of this.widgets.values()) {
            if (runtime.frame) {
                this.render(runtime);
            }
        }
        this.renderLinkBar();
        this.dispatchEvent(new CustomEvent('linkage-changed', { detail: { selections: this.getLinkage() } }));
    }

    /** 筛选器控件应显示的值：别的组件改了同一字段时跟着变，字段的选择被清除时清空。 */
    private filterValuesFor(id: string, field: string, current: unknown[]): unknown[] {
        const selection: Selection | undefined = this.linkage.get(field);
        if (!selection) {
            return [];
        }
        if (selection.source === id) {
            return current;
        }
        return selection.predicate.op === 'in' ? selection.predicate.values : [];
    }

    private renderLinkBar(): void {
        const bar = this.linkBar;
        if (!bar) {
            return;
        }
        const selections = this.linkage.list();
        const refreshing = Array.from(this.widgets.values()).some(r => (r.def.refreshSeconds ?? 0) > 0);
        bar.hidden = selections.length === 0 && !refreshing && !this.refreshPaused;
        bar.replaceChildren();
        if (selections.length) {
            const caption = document.createElement('span');
            caption.textContent = this.label('linkage');
            bar.appendChild(caption);
            for (const selection of selections) {
                const chip = document.createElement('span');
                chip.className = 'dd-chip';
                chip.dataset.field = selection.field;
                const text = document.createElement('span');
                text.textContent = describe(selection);
                const remove = document.createElement('button');
                remove.type = 'button';
                remove.textContent = '✕';
                remove.title = this.label('removeSelection');
                remove.addEventListener('click', () => {
                    if (this.linkage.remove(selection.field)) {
                        this.linkageChanged();
                    }
                });
                chip.append(text, remove);
                bar.appendChild(chip);
            }
            const clear = document.createElement('button');
            clear.type = 'button';
            clear.className = 'dd-clear-linkage';
            clear.textContent = this.label('clearLinkage');
            clear.addEventListener('click', () => this.clearLinkage());
            bar.appendChild(clear);
        }
        const spacer = document.createElement('span');
        spacer.className = 'dd-spacer';
        bar.appendChild(spacer);
        if (refreshing || this.refreshPaused) {
            if (this.refreshPaused) {
                const note = document.createElement('span');
                note.textContent = this.label('refreshPaused');
                bar.appendChild(note);
            }
            const pause = document.createElement('button');
            pause.type = 'button';
            pause.className = 'dd-pause-refresh';
            pause.textContent = this.label(this.refreshPaused ? 'resumeRefresh' : 'pauseRefresh');
            pause.addEventListener('click', () => this.setRefreshPaused(!this.refreshPaused));
            bar.appendChild(pause);
        }
    }

    // ------------------------------------------------------------ 编辑

    private onDropped(node: GridStackNode): void {
        const placeholder = node.el;
        // 与 Java 端 WidgetEdits.nextId 相同：w1、w2……取第一个没用过的
        let n = this.widgets.size + 1;
        while (this.widgets.has('w' + n)) {
            n++;
        }
        const id = 'w' + n;
        const type = (placeholder?.dataset.type ?? 'bar') as WidgetType;
        if (placeholder) {
            this.grid?.removeWidget(placeholder, true, false);
        }
        const size = WIDGETS[type]?.defaults ?? { w: 4, h: 3 };
        // 新拖入的组件没有数据源：D3 的配置面板里选数据服务与字段映射
        const def: WidgetDef = {
            id, type, title: `${this.label('newWidget')} ${id}`,
            layout: { x: node.x ?? 0, y: node.y ?? 0, w: size.w, h: size.h },
            refreshSeconds: 0
        };
        this.addRuntime(def);
        this.selectWidget(id);
        this.dispatchEvent(new CustomEvent('widget-added', { detail: { widget: JSON.stringify(def) } }));
        this.emitLayout();
    }

    private select(id: string): void {
        this.selectWidget(id);
        this.dispatchEvent(new CustomEvent('widget-selected', { detail: { id } }));
    }

    private currentLayout(): Array<{ id: string; x: number; y: number; w: number; h: number }> {
        const layout: Array<{ id: string; x: number; y: number; w: number; h: number }> = [];
        // 窄屏 1 列时 GridStack 的坐标是临时重排的结果，定义里的 12 列布局保持不变（打印、保存都用它）
        const wide = !this.grid || this.grid.getColumn() === 12;
        for (const runtime of this.widgets.values()) {
            const node = runtime.item.gridstackNode;
            if (node && wide) {
                runtime.def.layout = { x: node.x ?? 0, y: node.y ?? 0, w: node.w ?? 1, h: node.h ?? 1 };
            }
            layout.push({ id: runtime.def.id, ...runtime.def.layout });
        }
        return layout;
    }

    private emitLayout(): void {
        if (this.suppressChange || this.modeValue === 'view') {
            return;
        }
        // 1 列（窄屏）时 GridStack 会重排坐标，那不是用户改的布局，不回写
        if (this.grid && this.grid.getColumn() !== 12) {
            return;
        }
        this.dispatchEvent(new CustomEvent('layout-changed', { detail: { layout: JSON.stringify(this.currentLayout()) } }));
    }

    private applyMode(): void {
        if (!this.grid || !this.toolbar) {
            return;
        }
        const view = this.modeValue === 'view';
        this.grid.setStatic(view);
        this.toolbar.hidden = view;
        this.classList.toggle('dd-edit', !view);
    }

    private disposeRuntime(runtime: WidgetRuntime): void {
        if (runtime.timer !== null) {
            window.clearInterval(runtime.timer);
        }
        runtime.loadSeq++;
        runtime.observer?.disconnect();
        runtime.chart?.dispose();
        runtime.chart = null;
    }
}

customElements.define('desk-dashboard', DeskDashboardElement);

export { DeskDashboardElement };
