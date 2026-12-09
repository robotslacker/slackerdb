import { asList, distinct, groupBy, toLabel, toNumber, aggregateValues } from './data';
import { deepMerge, injectPlaceholders } from './custom';
import { formatValue } from './format';
import { matches } from './linkage';
import type { Highlight } from './linkage';
import type { Aggregate, Frame, NumberFormat, Row, TableColumn, WidgetDef, WidgetType } from './types';

/**
 * 组件注册表：每种组件把 (定义, 数据) 变成渲染所需的东西。
 *  - 图表类（bar/line/pie/scatter/tree/custom）→ ECharts option；
 *  - kpi / table / filter → 视图模型，由 desk-dashboard.ts 渲染成 HTML。
 * 纯函数，不碰 DOM、不 import echarts。
 */

export type Option = Record<string, unknown>;

export interface ChartModel {
    kind: 'chart';
    option: Option;
    /** 窄组件用的替代 option：组件宽度小于 below（px）时改用它（饼图外侧标签在窄组件里会被截成"…"）。 */
    compact?: { below: number; option: Option };
}

/** 按组件当前宽度选 option。 */
export function optionFor(model: ChartModel, width: number): Option {
    return model.compact && width > 0 && width < model.compact.below ? model.compact.option : model.option;
}

export interface KpiModel {
    kind: 'kpi';
    value: number | null;
    text: string;
    label: string;
    compare: number | null;
    compareText: string;
    /** 相对变化（0.1 = +10%）；compare 缺失或为 0 时为 null */
    delta: number | null;
    deltaText: string;
}

export interface TableModel {
    kind: 'table';
    columns: Array<{ field: string; label: string; width?: number; format?: NumberFormat; numeric: boolean }>;
    rows: Row[];
    pageSize: number;
}

export interface FilterModel {
    kind: 'filter';
    field: string;
    control: 'select' | 'multi' | 'text' | 'date-range';
    choices: Array<{ value: unknown; label: string }>;
}

export type WidgetModel = ChartModel | KpiModel | TableModel | FilterModel;

/** 映射错误：key 对应界面文案 `err.<key>`，args 填进 {0}{1}。 */
export class MappingError extends Error {
    readonly key: string;
    readonly args: unknown[];

    constructor(key: string, ...args: unknown[]) {
        super(`${key}: ${args.join(', ')}`);
        this.key = key;
        this.args = args;
    }
}

export interface WidgetKind {
    /** 渲染方式：ECharts 画布还是 HTML */
    render: 'chart' | 'html';
    /** 是否需要数据源（filter 可以没有：候选值取自其他组件） */
    needsSource: boolean;
    svg: boolean;
    excel: boolean;
    defaults: { w: number; h: number };
    /** highlight：本组件自己发出的联动选择（选中项正常显示，其余变淡） */
    build(def: WidgetDef, frame: Frame, highlight: Highlight[]): WidgetModel;
}

// ------------------------------------------------------------------ 公共

function opt<T>(def: WidgetDef, key: string, fallback: T): T {
    const value = def.options?.[key];
    return value === undefined || value === null ? fallback : (value as T);
}

function requireField(frame: Frame, role: string, field: string | undefined | null): string {
    if (!field) {
        throw new MappingError('missingField', role);
    }
    if (frame.columns.length && !frame.columns.includes(field)) {
        throw new MappingError('unknownField', field, frame.columns.join(', '));
    }
    return field;
}

function optionalField(frame: Frame, field: string | undefined | null): string | null {
    if (!field) {
        return null;
    }
    if (frame.columns.length && !frame.columns.includes(field)) {
        throw new MappingError('unknownField', field, frame.columns.join(', '));
    }
    return field;
}

function kindOfField(frame: Frame, field: string): string {
    const i = frame.columns.indexOf(field);
    return i >= 0 ? frame.kinds[i] : 'other';
}

function withOverride(def: WidgetDef, option: Option): ChartModel {
    const merged = def.optionOverride ? deepMerge(option, def.optionOverride) as Option : option;
    assertSupported(merged);
    return { kind: 'chart', option: merged };
}

/**
 * 已注册到 ECharts 的图表类型（与 desk-dashboard.ts 的 echarts.use 保持一致）。
 * 未注册的类型 ECharts 不报错、只在控制台告警并画空白，所以这里提前检查并给出明确错误。
 */
export const SUPPORTED_SERIES = ['bar', 'line', 'pie', 'scatter', 'tree', 'treemap', 'radar', 'gauge', 'funnel', 'heatmap'];

/** ECharts 有、但 dbDesk 没有注册的顶层组件。 */
export const UNSUPPORTED_COMPONENTS = ['geo', 'parallel', 'parallelAxis', 'singleAxis', 'calendar', 'toolbox', 'brush',
    'timeline', 'graphic', 'matrix', 'thumbnail', 'aria'];

export function assertSupported(option: Option): void {
    const series = option.series === undefined ? [] : Array.isArray(option.series) ? option.series : [option.series];
    for (const item of series) {
        const type = (item as Option | null)?.type;
        if (typeof type === 'string' && !SUPPORTED_SERIES.includes(type)) {
            throw new MappingError('unsupported', `series.type=${type}`);
        }
    }
    for (const key of UNSUPPORTED_COMPONENTS) {
        if (option[key] !== undefined) {
            throw new MappingError('unsupported', key);
        }
    }
}

/** 联动高亮：选中项不变、未选中项变淡。 */
const DIMMED = 0.3;

/** field 上有高亮时返回该值是否选中；没有高亮返回 null。 */
function highlighted(highlight: Highlight[], field: string | null | undefined, value: unknown): boolean | null {
    const h = field ? highlight.find(item => item.field === field) : undefined;
    return h ? matches(value, h.predicate) : null;
}

/** 按高亮包装一个数据点：未选中的加 itemStyle.opacity。 */
function dimItem<T>(item: T, selected: boolean | null): T | { value: T; itemStyle: Option } | T & { itemStyle: Option } {
    if (selected !== false) {
        return item;
    }
    if (item !== null && typeof item === 'object' && !Array.isArray(item)) {
        return { ...(item as object), itemStyle: { opacity: DIMMED } } as T & { itemStyle: Option };
    }
    return { value: item, itemStyle: { opacity: DIMMED } };
}

const BASE: Option = {
    animationDuration: 300,
    tooltip: {},
    grid: { left: 12, right: 16, top: 32, bottom: 12, containLabel: true }
};

// ------------------------------------------------------------------ bar / line

function buildCartesian(def: WidgetDef, frame: Frame, highlight: Highlight[] = []): ChartModel {
    const type = def.type === 'line' ? 'line' : 'bar';
    const x = requireField(frame, 'x', def.mapping?.x);
    const ys = asList(def.mapping?.y);
    if (!ys.length) {
        throw new MappingError('missingField', 'y');
    }
    ys.forEach(y => requireField(frame, 'y', y));
    const seriesField = optionalField(frame, def.mapping?.series);
    const fn = opt<Aggregate>(def, 'aggregate', 'sum');
    const stack = opt(def, 'stack', false);
    const labels = opt(def, 'labels', false);
    const horizontal = type === 'bar' && opt(def, 'horizontal', false);

    let categories: unknown[] = [];
    let series: Array<{ name: string; data: Array<number | null> }> = [];
    if (seriesField) {
        // 按 series 字段拆分：只取第一个 y
        const groups = groupBy(frame.rows, [x, seriesField], [ys[0]], fn);
        const catIndex = new Map<string, number>();
        const seriesIndex = new Map<string, number>();
        for (const g of groups) {
            const catKey = JSON.stringify(g.keys[0]);
            if (!catIndex.has(catKey)) {
                catIndex.set(catKey, categories.length);
                categories.push(g.keys[0]);
            }
            const seriesKey = toLabel(g.keys[1]);
            if (!seriesIndex.has(seriesKey)) {
                seriesIndex.set(seriesKey, series.length);
                series.push({ name: seriesKey, data: [] });
            }
        }
        for (const s of series) {
            s.data = new Array(categories.length).fill(null);
        }
        for (const g of groups) {
            const c = catIndex.get(JSON.stringify(g.keys[0]))!;
            const s = seriesIndex.get(toLabel(g.keys[1]))!;
            series[s].data[c] = g.values[0];
        }
    } else {
        const groups = groupBy(frame.rows, [x], ys, fn);
        categories = groups.map(g => g.keys[0]);
        series = ys.map((y, i) => ({ name: y, data: groups.map(g => g.values[i]) }));
    }

    const sort = opt<string | null>(def, 'sort', null);
    if (sort && categories.length) {
        const order = categories.map((_, i) => i);
        const total = (i: number) => series.reduce((sum, s) => sum + (s.data[i] ?? 0), 0);
        if (sort === 'asc' || sort === 'desc') {
            order.sort((a, b) => (sort === 'asc' ? total(a) - total(b) : total(b) - total(a)));
        } else if (sort === 'x') {
            order.sort((a, b) => compareValues(categories[a], categories[b]));
        }
        categories = order.map(i => categories[i]);
        series = series.map(s => ({ ...s, data: order.map(i => s.data[i]) }));
    }

    const categoryAxis = { type: 'category', data: categories.map(toLabel) };
    const valueAxis = { type: 'value' };
    const option: Option = {
        ...BASE,
        tooltip: { trigger: 'axis' },
        legend: { show: series.length > 1, top: 0, type: 'scroll' },
        xAxis: horizontal ? valueAxis : categoryAxis,
        yAxis: horizontal ? categoryAxis : valueAxis,
        series: series.map(s => ({
            name: s.name,
            type,
            data: highlight.length ? s.data.map((v, i) => dimItem(v, highlighted(highlight, x, toLabel(categories[i])))) : s.data,
            ...(stack ? { stack: 'total' } : {}),
            ...(labels ? { label: { show: true, position: stack ? 'inside' : (horizontal ? 'right' : 'top') } } : {}),
            ...(type === 'line' ? {
                smooth: opt(def, 'smooth', false),
                connectNulls: opt(def, 'connectNulls', false),
                ...(opt(def, 'area', false) ? { areaStyle: {} } : {})
            } : {})
        }))
    };
    if (series.length <= 1) {
        (option.grid as Option).top = 16;
    }
    return withOverride(def, option);
}

export function compareValues(a: unknown, b: unknown): number {
    const na = toNumber(a);
    const nb = toNumber(b);
    if (na !== null && nb !== null && typeof a !== 'string' && typeof b !== 'string') {
        return na - nb;
    }
    if (a === null || a === undefined) {
        return b === null || b === undefined ? 0 : 1;
    }
    if (b === null || b === undefined) {
        return -1;
    }
    if (na !== null && nb !== null) {
        return na - nb;
    }
    return String(a).localeCompare(String(b));
}

// ------------------------------------------------------------------ pie

function buildPie(def: WidgetDef, frame: Frame, highlight: Highlight[] = []): ChartModel {
    const name = requireField(frame, 'name', def.mapping?.name);
    const value = requireField(frame, 'value', def.mapping?.value);
    const fn = opt<Aggregate>(def, 'aggregate', 'sum');
    let data = groupBy(frame.rows, [name], [value], fn)
        .map(g => ({ name: toLabel(g.keys[0]), value: g.values[0] }));
    const top = opt<number>(def, 'top', 0);
    if (top > 0 && data.length > top) {
        const sorted = [...data].sort((a, b) => (b.value ?? 0) - (a.value ?? 0));
        const rest = sorted.slice(top - 1).reduce((sum, d) => sum + (d.value ?? 0), 0);
        data = [...sorted.slice(0, top - 1), { name: opt(def, 'otherLabel', 'Other'), value: rest }];
    }
    const donut = opt(def, 'donut', false);
    const labels = opt(def, 'labels', true);
    const formatter = opt(def, 'percent', false) ? '{b}: {d}%' : '{b}';
    const seriesData = highlight.length ? data.map(d => dimItem(d, highlighted(highlight, name, d.name))) : data;
    const option = (narrow: boolean): Option => ({
        ...BASE,
        tooltip: { trigger: 'item' },
        // 窄组件：外侧标签放不下，改由图例给出名称（图例此时总是显示）
        legend: { show: narrow || opt(def, 'legend', data.length <= 12), type: 'scroll', bottom: 0 },
        series: [{
            type: 'pie',
            // 半径留出外侧标签的空间，否则标签被截断
            radius: narrow ? (donut ? ['38%', '66%'] : '66%') : (donut ? ['35%', '58%'] : '58%'),
            center: ['50%', narrow ? '44%' : '48%'],
            data: seriesData,
            label: { show: labels && !narrow, formatter },
            labelLine: { show: labels && !narrow }
        }]
    });
    const model = withOverride(def, option(false));
    if (labels) {
        model.compact = { below: PIE_COMPACT_BELOW, option: withOverride(def, option(true)).option };
    }
    return model;
}

/** 饼图宽度低于此值（px）时不画外侧标签：带百分比的外侧标签在 4 列宽（1600 px 屏约 440 px）时已被截断。 */
export const PIE_COMPACT_BELOW = 560;

// ------------------------------------------------------------------ scatter

function buildScatter(def: WidgetDef, frame: Frame, highlight: Highlight[] = []): ChartModel {
    const x = requireField(frame, 'x', def.mapping?.x);
    const y = requireField(frame, 'y', asList(def.mapping?.y)[0]);
    const size = optionalField(frame, def.mapping?.size);
    const seriesField = optionalField(frame, def.mapping?.series);
    const xKind = kindOfField(frame, x);

    let min = Infinity;
    let max = -Infinity;
    const minSymbol = opt(def, 'minSymbol', 6);
    const maxSymbol = opt(def, 'maxSymbol', 36);
    const symbolOf = (n: number | null): number => {
        if (n === null || !Number.isFinite(min) || max === min) {
            return (minSymbol + maxSymbol) / 2;
        }
        return minSymbol + (n - min) / (max - min) * (maxSymbol - minSymbol);
    };

    const groups = new Map<string, Array<Array<unknown>>>();
    for (const row of frame.rows) {
        const key = seriesField ? toLabel(row[seriesField]) : y;
        const xv = xKind === 'number' ? toNumber(row[x]) : row[x];
        const yv = toNumber(row[y]);
        if (xv === null || xv === undefined || yv === null) {
            continue;
        }
        const point: unknown[] = [xv, yv];
        if (size) {
            const n = toNumber(row[size]);
            point.push(n);
            // 大小范围只按实际画出的点计算
            if (n !== null) {
                min = Math.min(min, n);
                max = Math.max(max, n);
            }
        }
        let list = groups.get(key);
        if (!list) {
            list = [];
            groups.set(key, list);
        }
        list.push(point);
    }
    const xAxisType = xKind === 'number' ? 'value' : xKind === 'time' ? 'time' : 'category';
    return withOverride(def, {
        ...BASE,
        tooltip: { trigger: 'item' },
        legend: { show: groups.size > 1, top: 0, type: 'scroll' },
        grid: { ...(BASE.grid as Option), top: groups.size > 1 ? 52 : 32, bottom: 28 },
        xAxis: { type: xAxisType, scale: true, name: x, nameLocation: 'middle', nameGap: 24 },
        yAxis: { type: 'value', scale: true, name: y },
        series: Array.from(groups.entries()).map(([name, points]) => {
            // 有 size 时用数据级 symbolSize（按第三维线性映射到 minSymbol..maxSymbol）
            const data = size ? points.map(point => ({ value: point, symbolSize: symbolOf(point[2] as number | null) })) : points;
            const seriesSelected = seriesField ? highlighted(highlight, seriesField, name) : null;
            return {
                name,
                type: 'scatter',
                ...(seriesSelected === false ? { itemStyle: { opacity: DIMMED } } : {}),
                data: highlight.length && seriesSelected === null
                    ? data.map((d, i) => dimItem(d, highlighted(highlight, x, points[i][0])))
                    : data
            };
        })
    });
}

// ------------------------------------------------------------------ kpi

function buildKpi(def: WidgetDef, frame: Frame): KpiModel {
    const valueField = requireField(frame, 'value', def.mapping?.value);
    const compareField = optionalField(frame, def.mapping?.compare);
    const labelField = optionalField(frame, def.mapping?.label);
    const fn = opt<Aggregate>(def, 'aggregate', 'first');
    const format = opt<NumberFormat | undefined>(def, 'format', undefined);
    const value = aggregateValues(frame.rows.map(r => r[valueField]), fn);
    const compare = compareField ? aggregateValues(frame.rows.map(r => r[compareField]), fn) : null;
    const delta = value !== null && compare !== null && compare !== 0 ? (value - compare) / Math.abs(compare) : null;
    const label = labelField && frame.rows.length ? toLabel(frame.rows[0][labelField]) : '';
    return {
        kind: 'kpi',
        value,
        text: value === null ? '—' : formatValue(value, format),
        label,
        compare,
        compareText: compare === null ? '' : formatValue(compare, format),
        delta,
        deltaText: delta === null ? '' : `${delta >= 0 ? '▲' : '▼'} ${formatValue(Math.abs(delta), { percent: true, digits: 1 })}`
    };
}

// ------------------------------------------------------------------ table

function buildTable(def: WidgetDef, frame: Frame): TableModel {
    const declared = def.mapping?.columns;
    const columns = (declared && declared.length ? declared : frame.columns).map(column => {
        const c: TableColumn = typeof column === 'string' ? { field: column } : column;
        requireField(frame, 'columns', c.field);
        return {
            field: c.field,
            label: c.label ?? c.field,
            width: c.width,
            format: c.format,
            numeric: kindOfField(frame, c.field) === 'number'
        };
    });
    return { kind: 'table', columns, rows: frame.rows, pageSize: opt(def, 'pageSize', 20) };
}

/** 表格排序（稳定；null 不论升降序都排最后）。 */
export function sortRows(rows: Row[], field: string | null, direction: 'asc' | 'desc'): Row[] {
    if (!field) {
        return rows;
    }
    const sign = direction === 'asc' ? 1 : -1;
    const isNull = (v: unknown) => v === null || v === undefined;
    return rows.map((row, i) => ({ row, i }))
        .sort((a, b) => {
            const va = a.row[field];
            const vb = b.row[field];
            if (isNull(va) || isNull(vb)) {
                return (isNull(va) ? 1 : 0) - (isNull(vb) ? 1 : 0) || a.i - b.i;
            }
            return compareValues(va, vb) * sign || a.i - b.i;
        })
        .map(entry => entry.row);
}

// ------------------------------------------------------------------ filter

function buildFilter(def: WidgetDef, frame: Frame): FilterModel {
    const field = def.mapping?.field;
    if (!field) {
        throw new MappingError('missingField', 'field');
    }
    const control = opt<FilterModel['control']>(def, 'control', 'select');
    const values = frame.columns.includes(field) ? distinct(frame.rows, field, opt(def, 'maxChoices', 1000)) : [];
    if (opt(def, 'sortChoices', true)) {
        values.sort(compareValues);
    }
    return { kind: 'filter', field, control, choices: values.map(value => ({ value, label: toLabel(value) })) };
}

// ------------------------------------------------------------------ tree

export interface TreeNode {
    name: string;
    /** 联动用：父子表为节点 id，路径式为从根到该节点的路径 */
    key?: string;
    /** 联动高亮 */
    label?: Option;
    itemStyle?: Option;
    value?: number | null;
    children?: TreeNode[];
}

export function buildTreeNodes(def: WidgetDef, frame: Frame): TreeNode[] {
    const valueField = optionalField(frame, def.mapping?.value);
    if (def.mapping?.path) {
        const pathField = requireField(frame, 'path', def.mapping.path);
        const separator = opt(def, 'separator', '/');
        const roots: TreeNode[] = [];
        for (const row of frame.rows) {
            const parts = toLabel(row[pathField]).split(separator).map(p => p.trim()).filter(p => p);
            let level = roots;
            let node: TreeNode | undefined;
            for (let i = 0; i < parts.length; i++) {
                const part = parts[i];
                node = level.find(n => n.name === part);
                if (!node) {
                    node = { name: part, key: parts.slice(0, i + 1).join(separator) };
                    level.push(node);
                }
                node.children ??= [];
                level = node.children;
            }
            if (node && valueField) {
                node.value = (node.value ?? 0) + (toNumber(row[valueField]) ?? 0);
            }
        }
        return prune(roots);
    }
    const idField = requireField(frame, 'id', def.mapping?.id);
    const parentField = requireField(frame, 'parent', def.mapping?.parent);
    const nameField = optionalField(frame, def.mapping?.name) ?? idField;
    const nodes = new Map<string, TreeNode & { parentKey: string | null }>();
    for (const row of frame.rows) {
        const key = toLabel(row[idField]);
        const parent = row[parentField];
        nodes.set(key, {
            name: toLabel(row[nameField]),
            key,
            ...(valueField ? { value: toNumber(row[valueField]) } : {}),
            parentKey: parent === null || parent === undefined || parent === '' ? null : toLabel(parent)
        });
    }
    // 按行序挂接；挂接前沿"已挂上的父链"检查是否成环，成环的那条边断开（该节点当根）
    const attached = new Map<string, string>();
    const roots: TreeNode[] = [];
    for (const [key, node] of nodes) {
        const parentKey = node.parentKey;
        const parent = parentKey !== null && parentKey !== key ? nodes.get(parentKey) : undefined;
        if (parent && !reaches(attached, parentKey!, key)) {
            (parent.children ??= []).push(node);
            attached.set(key, parentKey!);
        } else {
            roots.push(node);
        }
    }
    const strip = (list: TreeNode[]): TreeNode[] => list.map(n => {
        const { parentKey: _p, ...rest } = n as TreeNode & { parentKey?: unknown };
        return rest.children ? { ...rest, children: strip(rest.children) } : rest;
    });
    return strip(roots);
}

/** 从 start 沿已挂接的父链向上能否走到 target。 */
function reaches(attached: Map<string, string>, start: string, target: string): boolean {
    const seen = new Set<string>();
    let current: string | undefined = start;
    while (current !== undefined && !seen.has(current)) {
        if (current === target) {
            return true;
        }
        seen.add(current);
        current = attached.get(current);
    }
    return false;
}

function prune(nodes: TreeNode[]): TreeNode[] {
    return nodes.map(n => (n.children && n.children.length ? { ...n, children: prune(n.children) }
        : { name: n.name, key: n.key, ...(n.value !== undefined ? { value: n.value } : {}) }));
}

/** 树的高亮：选中的节点标题加粗变蓝（树没有"变淡"的自然表达）。 */
function markTree(nodes: TreeNode[], field: string, highlight: Highlight[]): TreeNode[] {
    return nodes.map(n => {
        const selected = n.key !== undefined && highlighted(highlight, field, n.key) === true;
        const children = n.children ? markTree(n.children, field, highlight) : undefined;
        return {
            ...n,
            ...(children ? { children } : {}),
            ...(selected ? { label: { fontWeight: 'bold', color: '#2f6fed' }, itemStyle: { color: '#2f6fed', borderColor: '#2f6fed' } } : {})
        };
    });
}

function buildTree(def: WidgetDef, frame: Frame, highlight: Highlight[] = []): ChartModel {
    const keyField = def.mapping?.path ?? def.mapping?.id;
    const built = buildTreeNodes(def, frame);
    const roots = highlight.length && keyField ? markTree(built, keyField, highlight) : built;
    const style = opt<string>(def, 'style', 'tree');
    if (style === 'treemap') {
        return withOverride(def, {
            ...BASE,
            tooltip: { trigger: 'item' },
            // series.name 是面包屑根节点的文字（不设时根节点是空白方块）
            series: [{ type: 'treemap', name: opt(def, 'rootLabel', def.title ?? 'root'), data: roots, roam: false,
                breadcrumb: { show: true, bottom: 4 }, top: 8, bottom: 36, left: 8, right: 8, leafDepth: opt(def, 'leafDepth', null) }]
        });
    }
    const root: TreeNode = roots.length === 1 ? roots[0] : { name: opt(def, 'rootLabel', def.title ?? 'root'), children: roots };
    const orient = opt<string>(def, 'orient', 'LR');
    return withOverride(def, {
        ...BASE,
        tooltip: { trigger: 'item' },
        series: [{
            type: 'tree',
            data: [root],
            orient,
            top: 16, bottom: 16, left: orient === 'LR' ? 80 : 16, right: orient === 'LR' ? 100 : 16,
            initialTreeDepth: opt(def, 'depth', 2),
            expandAndCollapse: true,
            label: { position: orient === 'LR' ? 'left' : 'top', verticalAlign: 'middle', align: orient === 'LR' ? 'right' : 'center' },
            leaves: { label: { position: orient === 'LR' ? 'right' : 'bottom', align: orient === 'LR' ? 'left' : 'center' } }
        }]
    });
}

// ------------------------------------------------------------------ custom

function buildCustom(def: WidgetDef, frame: Frame): ChartModel {
    if (!def.option || typeof def.option !== 'object') {
        throw new MappingError('missingOption');
    }
    const option = injectPlaceholders(def.option, frame) as Option;
    assertSupported(option);
    return { kind: 'chart', option };
}

// ------------------------------------------------------------------ 注册表

export const WIDGETS: Record<WidgetType, WidgetKind> = {
    bar: { render: 'chart', needsSource: true, svg: true, excel: true, defaults: { w: 6, h: 4 }, build: buildCartesian },
    line: { render: 'chart', needsSource: true, svg: true, excel: true, defaults: { w: 6, h: 4 }, build: buildCartesian },
    pie: { render: 'chart', needsSource: true, svg: true, excel: true, defaults: { w: 4, h: 4 }, build: buildPie },
    scatter: { render: 'chart', needsSource: true, svg: true, excel: true, defaults: { w: 6, h: 4 }, build: buildScatter },
    kpi: { render: 'html', needsSource: true, svg: true, excel: true, defaults: { w: 3, h: 2 }, build: buildKpi },
    table: { render: 'html', needsSource: true, svg: false, excel: true, defaults: { w: 6, h: 5 }, build: buildTable },
    filter: { render: 'html', needsSource: false, svg: false, excel: false, defaults: { w: 3, h: 2 }, build: buildFilter },
    tree: { render: 'chart', needsSource: true, svg: true, excel: true, defaults: { w: 6, h: 5 }, build: buildTree },
    custom: { render: 'chart', needsSource: true, svg: true, excel: true, defaults: { w: 6, h: 4 }, build: buildCustom }
};

export function kindFor(type: string): WidgetKind {
    const kind = WIDGETS[type as WidgetType];
    if (!kind) {
        throw new MappingError('unknownType', type);
    }
    return kind;
}

export function buildWidget(def: WidgetDef, frame: Frame, highlight: Highlight[] = []): WidgetModel {
    return kindFor(def.type).build(def, frame, highlight);
}
