import { GridStack } from 'gridstack';
import type { GridItemHTMLElement, GridStackNode } from 'gridstack';
import gridstackCss from 'gridstack/dist/gridstack.min.css?inline';
import * as echarts from 'echarts/core';
import { BarChart, LineChart } from 'echarts/charts';
import { GridComponent, LegendComponent, TitleComponent, TooltipComponent } from 'echarts/components';
import { CanvasRenderer, SVGRenderer } from 'echarts/renderers';

echarts.use([BarChart, LineChart, GridComponent, LegendComponent, TitleComponent, TooltipComponent,
    CanvasRenderer, SVGRenderer]);

/**
 * S0 原型：仪表板运行时（GridStack 布局 + ECharts 渲染 + 经同源代理取数）。
 *
 * 与 Java 侧 `org.slackerdb.dbdesk.jsbridge.DeskDashboard` 的约定：
 *  - 属性 `definitionJson`：整份仪表板定义（整体重建所有组件）；
 *  - 属性 `mode`：`edit`（可拖拽、显示组件面板）/ `view`（静态）；
 *  - 属性 `dataBase`：取数前缀，默认 `desk/data`（相对于 document.baseURI）；
 *  - 特性 `dom`：`light`（默认）/ `shadow`，S0 用来比较两种挂载方式；
 *  - 属性 `labelsJson`：界面文案（Java 侧按当前语言下发），缺省用英文；
 *  - 方法 `updateWidget(json)`：增量更新一个组件（不重建 ECharts 实例）；
 *  - 方法 `getStats()`：测试用，返回每个组件的实例号、取数次数、最近错误、画布尺寸；
 *  - 事件 `layout-changed`（detail.layout = JSON 字符串）、`widget-selected`（detail.id）、
 *    `widget-added`（detail.widget = JSON 字符串）。
 *
 * S4 增加：
 *  - 方法 `exportSvg(id)`：用当前 option 在 SSR 模式的 SVG 实例上重绘，返回 SVG 字符串（KPI 用模板）；
 *  - 方法 `exportExcel(id)`：把组件当前数据写成 xlsx 并下载（write-excel-file，按需懒加载；
 *    S4 对比后不用 exceljs）；返回 JSON 字符串 {bytes, ms, rows}；
 *  - 方法 `buildPrintHtml(title)` / `printDashboard(title)`：生成只含图片的独立打印页，在隐藏 iframe 里打印，
 *    不受 Vaadin 页面布局（满高、overflow）影响；"导出 PDF"即在打印对话框里另存为 PDF。
 */

interface WidgetDef {
    id: string;
    type: 'bar' | 'line' | 'kpi';
    title?: string;
    layout: { x: number; y: number; w: number; h: number };
    source?: { service: string; version: string; params?: Record<string, string> };
    mapping?: { x?: string; y?: string[]; value?: string };
    refreshSeconds?: number;
}

interface DashboardDef {
    widgets: WidgetDef[];
    cellHeight?: number;
}

interface WidgetRuntime {
    def: WidgetDef;
    item: GridItemHTMLElement;
    titleEl: HTMLElement;
    body: HTMLElement;
    chart: echarts.ECharts | null;
    instanceSeq: number;
    fetches: number;
    lastError: string | null;
    rowCount: number;
    columns: string[];
    rows: Record<string, unknown>[];
    option: Record<string, unknown> | null;
    kpiValue: string;
    timer: number | null;
    observer: ResizeObserver | null;
}

const LOCAL_CSS = `
:host, desk-dashboard { display: block; position: relative; }
.dd-toolbar { display: flex; gap: 8px; padding: 6px 0 10px; align-items: center; font-size: 13px; }
.dd-toolbar[hidden] { display: none; }
.dd-palette-item { padding: 4px 10px; border: 1px dashed #8a94a6; border-radius: 4px; cursor: grab;
  background: #f6f8fb; user-select: none; }
.dd-grid { min-height: 200px; background: #fafbfc; }
.grid-stack-item-content { background: #fff; border: 1px solid #d5d9e0; border-radius: 6px;
  display: flex; flex-direction: column; overflow: hidden; }
.dd-head { padding: 4px 8px; font-size: 13px; font-weight: 600; border-bottom: 1px solid #eef0f3;
  cursor: move; display: flex; justify-content: space-between; }
.dd-head .dd-meta { font-weight: 400; color: #8a94a6; }
.dd-body { flex: 1; min-height: 0; position: relative; }
.dd-kpi { display: flex; align-items: center; justify-content: center; height: 100%;
  font-size: 32px; font-weight: 700; }
.dd-error { color: #c0392b; padding: 8px; font-size: 12px; }
.dd-selected > .grid-stack-item-content { outline: 2px solid #2f6fed; }
.dd-actions { display: flex; gap: 4px; }
.dd-actions button { font-size: 11px; padding: 0 6px; cursor: pointer; border: 1px solid #c8cdd6;
  background: #fff; border-radius: 3px; }
`;

const DEFAULT_LABELS: Record<string, string> = {
    palette: 'Drag in:',
    bar: 'Bar',
    line: 'Line',
    kpi: 'KPI',
    newWidget: 'New widget',
    noSource: 'No data source configured',
    rows: '{0} rows · fetch #{1}'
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
    }

    private label(key: string, ...args: unknown[]): string {
        let text = this.labels[key] ?? key;
        args.forEach((arg, i) => { text = text.replace(`{${i}}`, String(arg)); });
        return text;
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
        this.toolbar.innerHTML = '<span class="dd-palette-title"></span>'
            + '<div class="dd-palette-item" data-type="bar" gs-w="4" gs-h="3"></div>'
            + '<div class="dd-palette-item" data-type="line" gs-w="4" gs-h="3"></div>'
            + '<div class="dd-palette-item" data-type="kpi" gs-w="4" gs-h="3"></div>';
        this.renderPalette();
        this.gridHost = document.createElement('div');
        this.gridHost.className = 'grid-stack dd-grid';
        // GridStack 在初始化时用 el.parentElement.clientWidth 兜底取宽度；shadow root 不是元素，
        // grid 直接挂在 shadow root 下会因 parentElement 为 null 而抛错 —— 必须包一层容器。
        const frame = document.createElement('div');
        frame.className = 'dd-frame';
        frame.appendChild(this.gridHost);
        this.root.appendChild(this.toolbar);
        this.root.appendChild(frame);

        const grid = GridStack.init({
            column: 12,
            cellHeight: 80,
            margin: 6,
            acceptWidgets: (el: Element) => el.classList.contains('dd-palette-item'),
            columnOpts: { breakpoints: [{ w: 768, c: 1 }] },
            draggable: { handle: '.dd-head' },
            resizable: { handles: 'se,e,s' }
        }, this.gridHost);
        if (!grid) {
            return;
        }
        this.grid = grid;

        const paletteItems = Array.from(this.toolbar.querySelectorAll<HTMLElement>('.dd-palette-item'));
        // 拖入源必须带尺寸，否则 GridStack 拖到网格上时没有 w/h 可用
        GridStack.setupDragIn(paletteItems, { appendTo: 'body', helper: 'clone' },
            paletteItems.map(() => ({ w: 4, h: 3 })));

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

        this.applyMode();
        this.rebuild();
    }

    disconnectedCallback(): void {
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

    /** 增量更新：只改这一个组件的标题/映射/刷新/取数，不重建 ECharts 实例。 */
    updateWidget(json: string): void {
        const def = JSON.parse(json) as WidgetDef;
        const runtime = this.widgets.get(def.id);
        if (!runtime) {
            return;
        }
        const typeChanged = runtime.def.type !== def.type && (runtime.def.type === 'kpi' || def.type === 'kpi');
        runtime.def = { ...runtime.def, ...def, layout: runtime.def.layout };
        runtime.titleEl.textContent = runtime.def.title ?? runtime.def.id;
        if (typeChanged) {
            this.mountBody(runtime);
        }
        this.schedule(runtime);
        void this.load(runtime);
    }

    getStats(): Record<string, unknown> {
        const result: Record<string, unknown> = {};
        for (const [id, runtime] of this.widgets) {
            result[id] = {
                instance: runtime.instanceSeq,
                fetches: runtime.fetches,
                lastError: runtime.lastError,
                rows: runtime.rowCount,
                title: runtime.titleEl.textContent,
                width: runtime.body.clientWidth,
                height: runtime.body.clientHeight,
                canvasWidth: runtime.body.querySelector('canvas')?.clientWidth ?? 0
            };
        }
        return result;
    }

    getLayout(): string {
        return JSON.stringify(this.currentLayout());
    }

    // ------------------------------------------------------------ S4：导出与打印

    /** 组件的 SVG（带标题），尺寸取组件当前显示尺寸。 */
    exportSvg(id: string): string {
        const runtime = this.widgets.get(id);
        if (!runtime) {
            return '';
        }
        const width = Math.max(runtime.body.clientWidth, 200);
        const height = Math.max(runtime.body.clientHeight, 120) + 32;
        const title = runtime.def.title ?? runtime.def.id;
        if (runtime.def.type === 'kpi') {
            const esc = (text: string) => text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
            return `<svg xmlns="http://www.w3.org/2000/svg" width="${width}" height="${height}" viewBox="0 0 ${width} ${height}">`
                + `<rect width="100%" height="100%" fill="#fff"/>`
                + `<text x="${width / 2}" y="22" text-anchor="middle" font-size="14" font-weight="600" font-family="sans-serif">${esc(title)}</text>`
                + `<text x="${width / 2}" y="${height / 2 + 24}" text-anchor="middle" font-size="36" font-weight="700" font-family="sans-serif">${esc(runtime.kpiValue)}</text>`
                + `</svg>`;
        }
        if (!runtime.option) {
            return '';
        }
        const chart = echarts.init(null, undefined, { renderer: 'svg', ssr: true, width, height });
        try {
            const grid = (runtime.option.grid ?? {}) as Record<string, unknown>;
            chart.setOption({
                ...runtime.option,
                backgroundColor: '#fff',
                title: { text: title, left: 'center', top: 4, textStyle: { fontSize: 14 } },
                legend: { top: 28 },
                grid: { ...grid, top: 60 }
            });
            return chart.renderToSVGString();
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

    /** 当前数据写成 xlsx 并下载。返回 JSON 字符串 {bytes, ms, rows}，测试用。 */
    async exportExcel(id: string): Promise<string> {
        const runtime = this.widgets.get(id);
        if (!runtime) {
            return '{}';
        }
        const started = performance.now();
        const header = runtime.columns;
        const body = runtime.rows.map(row => header.map(column => row[column] as string | number | boolean | null));
        const writeExcelFile = (await import('write-excel-file/browser')).default;
        const blob = await writeExcelFile([header, ...body]).toBlob();
        const ms = Math.round(performance.now() - started);
        this.download(blob, `${this.fileBase(id)}.xlsx`);
        return JSON.stringify({ bytes: blob.size, ms, rows: body.length });
    }

    /** 只含组件图片的独立打印页（A4 横向，12 列栅格按原布局摆放）。 */
    buildPrintHtml(title: string): string {
        const esc = (text: string) => text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
        const cells: string[] = [];
        for (const runtime of this.widgets.values()) {
            const svg = this.exportSvg(runtime.def.id);
            if (!svg) {
                continue;
            }
            const { x, y, w, h } = runtime.def.layout;
            cells.push(`<div class="cell" style="grid-column:${x + 1} / span ${w};grid-row:${y + 1} / span ${h}">`
                + `<img alt="${esc(runtime.def.title ?? runtime.def.id)}" src="data:image/svg+xml;charset=utf-8,${encodeURIComponent(svg)}"></div>`);
        }
        return `<!DOCTYPE html><html><head><meta charset="utf-8"><title>${esc(title)}</title><style>`
            + `@page { size: A4 landscape; margin: 10mm; }`
            + `body { margin: 0; font-family: sans-serif; }`
            + `h1 { font-size: 16px; margin: 0 0 8px; }`
            + `.grid { display: grid; grid-template-columns: repeat(12, 1fr); grid-auto-rows: 60px; gap: 6px; }`
            + `.cell { border: 1px solid #d5d9e0; break-inside: avoid; overflow: hidden; display: flex; }`
            + `.cell img { width: 100%; height: 100%; object-fit: contain; }`
            + `</style></head><body><h1>${esc(title)}</h1><div class="grid">${cells.join('')}</div></body></html>`;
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

    // ------------------------------------------------------------ 内部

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
        const meta = document.createElement('span');
        meta.className = 'dd-meta';
        const actions = document.createElement('span');
        actions.className = 'dd-actions';
        for (const [action, label] of [['svg', 'SVG'], ['xlsx', 'XLSX']]) {
            const button = document.createElement('button');
            button.type = 'button';
            button.dataset.action = action;
            button.textContent = label;
            // 按钮不参与拖拽与选中
            button.addEventListener('mousedown', event => event.stopPropagation());
            button.addEventListener('click', event => {
                event.stopPropagation();
                if (action === 'svg') {
                    this.downloadSvg(def.id);
                } else {
                    void this.exportExcel(def.id);
                }
            });
            actions.appendChild(button);
        }
        head.append(titleEl, meta, actions);
        const body = document.createElement('div');
        body.className = 'dd-body';
        content.append(head, body);
        item.appendChild(content);
        item.dataset.widgetId = def.id;
        head.addEventListener('click', () => this.select(def.id));

        this.grid!.makeWidget(item, { id: def.id, ...def.layout });
        const runtime: WidgetRuntime = {
            def, item, titleEl, body, chart: null, instanceSeq: 0, fetches: 0,
            lastError: null, rowCount: 0, columns: [], rows: [], option: null, kpiValue: '',
            timer: null, observer: null
        };
        this.widgets.set(def.id, runtime);
        this.mountBody(runtime);
        this.schedule(runtime);
        void this.load(runtime);
        return runtime;
    }

    private mountBody(runtime: WidgetRuntime): void {
        runtime.observer?.disconnect();
        runtime.chart?.dispose();
        runtime.chart = null;
        runtime.body.replaceChildren();
        if (runtime.def.type === 'kpi') {
            const kpi = document.createElement('div');
            kpi.className = 'dd-kpi';
            runtime.body.appendChild(kpi);
            return;
        }
        runtime.chart = echarts.init(runtime.body, undefined, { renderer: 'canvas' });
        runtime.instanceSeq = ++instanceCounter;
        runtime.observer = new ResizeObserver(() => runtime.chart?.resize());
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
                if (document.visibilityState === 'visible') {
                    void this.load(runtime);
                }
            }, seconds * 1000);
        }
    }

    private async load(runtime: WidgetRuntime): Promise<void> {
        const source = runtime.def.source;
        if (!source || !source.service) {
            const meta = runtime.titleEl.nextElementSibling as HTMLElement;
            meta.textContent = this.label('noSource');
            return;
        }
        const query = new URLSearchParams(source.params ?? {}).toString();
        const url = new URL(`${this.dataBaseValue}/${encodeURIComponent(source.version)}/${encodeURIComponent(source.service)}`
            + (query ? `?${query}` : ''), document.baseURI);
        runtime.fetches++;
        try {
            const response = await fetch(url, { credentials: 'same-origin' });
            const payload = await response.json();
            if (!response.ok || payload.retCode !== 0) {
                throw new Error(payload.retMsg ?? `HTTP ${response.status}`);
            }
            const data = payload.data ?? {};
            const columns: string[] = data.columnNames ?? [];
            const rows: Record<string, unknown>[] = (data.dataset ?? []).map((row: unknown[]) => {
                const record: Record<string, unknown> = {};
                columns.forEach((column, index) => { record[column] = row[index]; });
                return record;
            });
            runtime.rowCount = rows.length;
            runtime.columns = columns;
            runtime.rows = rows;
            runtime.lastError = null;
            this.render(runtime, rows);
        } catch (e) {
            runtime.lastError = e instanceof Error ? e.message : String(e);
            const meta = runtime.titleEl.nextElementSibling as HTMLElement;
            meta.textContent = '⚠ ' + runtime.lastError;
        }
    }

    private render(runtime: WidgetRuntime, rows: Record<string, unknown>[]): void {
        const meta = runtime.titleEl.nextElementSibling as HTMLElement;
        meta.textContent = this.label('rows', rows.length, runtime.fetches);
        if (runtime.def.type === 'kpi') {
            const field = runtime.def.mapping?.value;
            const value = field ? rows.reduce((sum, row) => sum + (Number(row[field]) || 0), 0) : rows.length;
            runtime.kpiValue = value.toLocaleString();
            const kpi = runtime.body.querySelector('.dd-kpi');
            if (kpi) {
                kpi.textContent = runtime.kpiValue;
            }
            return;
        }
        const x = runtime.def.mapping?.x ?? '';
        const ys = runtime.def.mapping?.y ?? [];
        const categories: unknown[] = [];
        const index = new Map<unknown, number>();
        const sums: number[][] = ys.map(() => []);
        for (const row of rows) {
            const key = row[x];
            let i = index.get(key);
            if (i === undefined) {
                i = categories.length;
                index.set(key, i);
                categories.push(key);
                sums.forEach(series => series.push(0));
            }
            ys.forEach((y, j) => { sums[j][i!] += Number(row[y]) || 0; });
        }
        runtime.option = {
            animation: false,
            tooltip: { trigger: 'axis' },
            legend: { top: 0 },
            grid: { left: 48, right: 16, top: 28, bottom: 28 },
            xAxis: { type: 'category', data: categories },
            yAxis: { type: 'value' },
            series: ys.map((y, j) => ({ name: y, type: runtime.def.type, data: sums[j] }))
        };
        runtime.chart?.setOption(runtime.option, true);
    }

    private onDropped(node: GridStackNode): void {
        const placeholder = node.el;
        const id = 'w' + Date.now().toString(36);
        const type = (placeholder?.dataset.type ?? 'bar') as WidgetDef['type'];
        if (placeholder) {
            this.grid?.removeWidget(placeholder, true, false);
        }
        // 新拖入的组件没有数据源：D3 的配置面板里选数据服务与字段映射
        const def: WidgetDef = {
            id, type, title: `${this.label('newWidget')} ${id}`,
            layout: { x: node.x ?? 0, y: node.y ?? 0, w: 4, h: 3 },
            refreshSeconds: 0
        };
        this.addRuntime(def);
        this.dispatchEvent(new CustomEvent('widget-added', { detail: { widget: JSON.stringify(def) } }));
        this.emitLayout();
    }

    private select(id: string): void {
        for (const runtime of this.widgets.values()) {
            runtime.item.classList.toggle('dd-selected', runtime.def.id === id);
        }
        this.dispatchEvent(new CustomEvent('widget-selected', { detail: { id } }));
    }

    private currentLayout(): Array<{ id: string; x: number; y: number; w: number; h: number }> {
        const layout: Array<{ id: string; x: number; y: number; w: number; h: number }> = [];
        for (const runtime of this.widgets.values()) {
            const node = runtime.item.gridstackNode;
            if (node) {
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
    }

    private disposeRuntime(runtime: WidgetRuntime): void {
        if (runtime.timer !== null) {
            window.clearInterval(runtime.timer);
        }
        runtime.observer?.disconnect();
        runtime.chart?.dispose();
        runtime.chart = null;
    }
}

customElements.define('desk-dashboard', DeskDashboardElement);

export { DeskDashboardElement };
