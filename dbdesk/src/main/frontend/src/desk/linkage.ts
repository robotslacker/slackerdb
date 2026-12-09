import { toLabel } from './data';
import type { Frame, Row, WidgetDef } from './types';

/**
 * 前端内存级联动（D4，见 docs/DBDESK-PRACTICAL-PLAN.md 4.4）。纯逻辑，不碰 DOM。
 *
 *  - 选择：`{source, field, predicate}`；同一字段只保留最新的选择（覆盖），不同字段之间 AND；
 *  - 过滤：组件数据含该字段（或 `linkage.fields` 把它映射到本组件的列）时，对已缓存的行过滤，不重新取数；
 *  - 发出选择的组件自身不被过滤，只高亮；`linkage.emit=false` 不发出、`linkage.listen=false` 不接收。
 *
 * 值的比较一律按 `toLabel`（图表点击拿到的是类目文字，行里可能是数字）。
 */

export type Predicate =
    | { op: 'in'; values: unknown[] }
    | { op: 'contains'; text: string }
    | { op: 'between'; from: string | null; to: string | null }
    /** 路径树：值等于 prefix 或以 "prefix + separator" 开头 */
    | { op: 'prefix'; prefix: string; separator: string };

export interface Selection {
    /** 发出选择的组件 id */
    source: string;
    field: string;
    predicate: Predicate;
}

export function emits(def: WidgetDef): boolean {
    return def.linkage?.emit !== false;
}

export function listens(def: WidgetDef): boolean {
    return def.linkage?.listen !== false;
}

/** 选择在本组件上对应的列：linkage.fields 显式映射优先，其次同名列；都没有返回 null（不受影响）。 */
export function localField(def: WidgetDef, frame: Frame, field: string): string | null {
    const mapped = def.linkage?.fields?.[field];
    if (mapped && frame.columns.includes(mapped)) {
        return mapped;
    }
    return frame.columns.includes(field) ? field : null;
}

export function matches(value: unknown, predicate: Predicate): boolean {
    switch (predicate.op) {
        case 'in': {
            const label = toLabel(value);
            return predicate.values.some(v => toLabel(v) === label);
        }
        case 'contains':
            return predicate.text === '' || (value !== null && value !== undefined
                && toLabel(value).toLowerCase().includes(predicate.text.toLowerCase()));
        case 'between': {
            if (value === null || value === undefined) {
                return false;
            }
            // 日期区间按 yyyy-mm-dd 比较：时间戳取日期部分
            const day = toLabel(value).slice(0, 10);
            return (!predicate.from || day >= predicate.from) && (!predicate.to || day <= predicate.to);
        }
        case 'prefix': {
            const text = toLabel(value);
            return text === predicate.prefix || text.startsWith(predicate.prefix + predicate.separator);
        }
    }
}

/** 选择是否"空"（空的选择等于没有选择，直接移除）。 */
export function isEmpty(predicate: Predicate): boolean {
    switch (predicate.op) {
        case 'in':
            return predicate.values.length === 0;
        case 'contains':
            return predicate.text.trim() === '';
        case 'between':
            return !predicate.from && !predicate.to;
        case 'prefix':
            return predicate.prefix === '';
    }
}

/** 选择条的文字：`region = East`、`month ∈ 1, 2`、`name ~ abc`、`day 2026-01-01 … 2026-01-31`。 */
export function describe(selection: Selection): string {
    const p = selection.predicate;
    switch (p.op) {
        case 'in':
            return p.values.length === 1 ? `${selection.field} = ${toLabel(p.values[0])}`
                : `${selection.field} ∈ ${p.values.map(toLabel).join(', ')}`;
        case 'contains':
            return `${selection.field} ~ ${p.text}`;
        case 'between':
            return `${selection.field} ${p.from ?? '…'} – ${p.to ?? '…'}`;
        case 'prefix':
            return `${selection.field} = ${p.prefix}`;
    }
}

export class LinkageState {
    private readonly byField = new Map<string, Selection>();

    list(): Selection[] {
        return Array.from(this.byField.values());
    }

    get(field: string): Selection | undefined {
        return this.byField.get(field);
    }

    get size(): number {
        return this.byField.size;
    }

    /** 设置（覆盖同字段的旧选择）；空选择等于移除。返回是否有变化。 */
    set(selection: Selection): boolean {
        if (isEmpty(selection.predicate)) {
            return this.remove(selection.field);
        }
        const before = this.byField.get(selection.field);
        if (before && JSON.stringify(before) === JSON.stringify(selection)) {
            return false;
        }
        this.byField.set(selection.field, selection);
        return true;
    }

    remove(field: string): boolean {
        return this.byField.delete(field);
    }

    /** 移除某组件发出的全部选择（组件被删除、关闭 emit 时）。 */
    removeSource(source: string): boolean {
        let changed = false;
        for (const [field, selection] of this.byField) {
            if (selection.source === source) {
                this.byField.delete(field);
                changed = true;
            }
        }
        return changed;
    }

    clear(): boolean {
        const changed = this.byField.size > 0;
        this.byField.clear();
        return changed;
    }

    /**
     * 点击图表/表格的某个值：再次点击同一项（同一来源、同一字段、只选了它）取消；
     * `additive`（Ctrl/⌘ 点击）在同一来源的多值选择里加入/去掉这一项。
     */
    toggle(source: string, field: string, value: unknown, additive = false): boolean {
        const current = this.byField.get(field);
        const label = toLabel(value);
        const own = current && current.source === source && current.predicate.op === 'in' ? current.predicate.values : null;
        let values: unknown[];
        if (additive && own) {
            values = own.some(v => toLabel(v) === label) ? own.filter(v => toLabel(v) !== label) : [...own, value];
        } else if (own && own.length === 1 && toLabel(own[0]) === label) {
            values = [];
        } else {
            values = [value];
        }
        return this.set({ source, field, predicate: { op: 'in', values } });
    }

    /** 作用于某组件的选择：排除它自己发出的、筛选器自己字段上的；不接收联动的组件没有。 */
    applicable(def: WidgetDef, frame: Frame): Array<{ selection: Selection; column: string }> {
        if (!listens(def)) {
            return [];
        }
        const result: Array<{ selection: Selection; column: string }> = [];
        for (const selection of this.byField.values()) {
            // 自己发出的不过滤自己；筛选器不按自己的字段过滤候选值（否则选了一项就再也换不了）
            if (selection.source === def.id || (def.type === 'filter' && def.mapping?.field === selection.field)) {
                continue;
            }
            const column = localField(def, frame, selection.field);
            if (column) {
                result.push({ selection, column });
            }
        }
        return result;
    }

    /** 本组件发出的、当前生效的选择（用于高亮）。 */
    ownedBy(source: string): Selection[] {
        return this.list().filter(s => s.source === source);
    }
}

/** 按选择过滤后的数据；没有适用的选择时原样返回（同一个对象）。 */
export function applyLinkage(def: WidgetDef, frame: Frame, state: LinkageState): Frame {
    const applicable = state.applicable(def, frame);
    if (!applicable.length) {
        return frame;
    }
    const rows: Row[] = frame.rows.filter(row => applicable.every(a => matches(row[a.column], a.selection.predicate)));
    return { ...frame, rows };
}

/** 高亮信息：组件自己发出的选择里，哪些值（toLabel 后）被选中。 */
export interface Highlight {
    field: string;
    predicate: Predicate;
}

export function highlightFor(def: WidgetDef, state: LinkageState): Highlight[] {
    return state.ownedBy(def.id).map(s => ({ field: s.field, predicate: s.predicate }));
}

/** 点击图表时 ECharts 给的参数里我们用到的部分。 */
export interface ClickParams {
    componentType?: string;
    seriesType?: string;
    seriesName?: string;
    name?: string;
    value?: unknown;
    data?: unknown;
}

/**
 * 图表点击 → (字段, 值)。柱/线：x 的类目；饼：name；散点：有 series 时取系列名，否则 x；
 * 树：父子表取节点 id（in），路径式取路径前缀（prefix）。不发出返回 null。
 */
export function clickTarget(def: WidgetDef, params: ClickParams): { field: string; value: unknown; predicate?: Predicate } | null {
    if (!emits(def) || params.componentType !== 'series') {
        return null;
    }
    const m = def.mapping ?? {};
    switch (def.type) {
        case 'bar':
        case 'line':
            return m.x && params.name !== undefined ? { field: m.x, value: params.name } : null;
        case 'pie':
            return m.name && params.name !== undefined ? { field: m.name, value: params.name } : null;
        case 'scatter': {
            if (m.series && params.seriesName !== undefined) {
                return { field: m.series, value: params.seriesName };
            }
            const point = (params.data as { value?: unknown[] } | null)?.value ?? params.value;
            return m.x && Array.isArray(point) ? { field: m.x, value: point[0] } : null;
        }
        case 'tree': {
            const key = (params.data as { key?: string } | null)?.key;
            if (key === undefined) {
                return null; // 合成的根节点
            }
            if (m.path) {
                const separator = typeof def.options?.separator === 'string' && def.options.separator ? def.options.separator : '/';
                return { field: m.path, value: key, predicate: { op: 'prefix', prefix: key, separator } };
            }
            return m.id ? { field: m.id, value: key } : null;
        }
        default:
            return null;
    }
}
