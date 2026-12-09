/**
 * 仪表板运行时的数据结构（与 Java 侧 Dashboard 的 widgets JSON 一一对应）。
 *
 * 这些文件（desk/*.ts，除 desk-dashboard.ts 外）是纯逻辑：不碰 DOM、不 import echarts，
 * 由 src/test/frontend 下的 node:test 用例直接测试。
 */

export type WidgetType = 'bar' | 'line' | 'pie' | 'scatter' | 'kpi' | 'table' | 'filter' | 'tree' | 'custom';

export const WIDGET_TYPES: WidgetType[] = ['bar', 'line', 'pie', 'scatter', 'kpi', 'table', 'filter', 'tree', 'custom'];

export type Aggregate = 'sum' | 'avg' | 'count' | 'min' | 'max' | 'first' | 'none';

export interface Layout {
    x: number;
    y: number;
    w: number;
    h: number;
}

export interface Source {
    service: string;
    version: string;
    method?: 'GET' | 'POST';
    params?: Record<string, string | number | boolean>;
}

/** 字段映射。每种组件只用其中一部分，见 docs/DBDESK-WIDGET-DATA-GUIDE.md。 */
export interface Mapping {
    // bar / line / scatter
    x?: string;
    y?: string | string[];
    series?: string | null;
    // pie
    name?: string;
    // pie / kpi / tree
    value?: string;
    // scatter
    size?: string;
    // kpi
    compare?: string;
    label?: string;
    // table
    columns?: Array<string | TableColumn>;
    // filter
    field?: string;
    // tree（父子表）
    id?: string;
    parent?: string;
    // tree（路径式）
    path?: string;
}

export interface TableColumn {
    field: string;
    label?: string;
    width?: number;
    format?: NumberFormat;
}

export interface NumberFormat {
    /** 小数位；缺省：整数 0 位，其他最多 2 位 */
    digits?: number;
    /** 千分位，缺省 true */
    thousands?: boolean;
    /** 值 × 100 并加 % */
    percent?: boolean;
    prefix?: string;
    unit?: string;
}

export interface WidgetDef {
    id: string;
    type: WidgetType;
    title?: string;
    layout: Layout;
    source?: Source;
    mapping?: Mapping;
    options?: Record<string, unknown>;
    /** 深合并到生成的 ECharts option 之上（图表类组件） */
    optionOverride?: Record<string, unknown> | null;
    /** custom 组件：原生 ECharts option，可含 "$rows" / "$columns" / "$col:字段" */
    option?: Record<string, unknown> | null;
    refreshSeconds?: number;
    linkage?: { emit?: boolean; listen?: boolean; fields?: Record<string, string> | null };
}

export interface DashboardDef {
    id?: string;
    name?: string;
    widgets: WidgetDef[];
}

export type Row = Record<string, unknown>;

export type ColumnKind = 'number' | 'string' | 'boolean' | 'time' | 'other';

/** 归一后的数据：行对象数组 + 列信息。 */
export interface Frame {
    columns: string[];
    types: string[];
    kinds: ColumnKind[];
    rows: Row[];
    /** 服务返回的总行数（截断前） */
    totalRows: number;
    truncated: boolean;
}
