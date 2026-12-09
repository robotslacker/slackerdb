import type { Aggregate, ColumnKind, Frame, Row } from './types';

/** 每个组件默认最多保留的行数（超出截断并标记）。 */
export const DEFAULT_MAX_ROWS = 50_000;

/** dbserver 的 columnTypes（DuckDB 类型名）→ 前端关心的类别。 */
export function kindOf(columnType: string | undefined): ColumnKind {
    const type = (columnType ?? '').toUpperCase().replace(/\(.*$/, '').trim();
    if (/^(TINYINT|SMALLINT|INTEGER|INT|BIGINT|HUGEINT|UTINYINT|USMALLINT|UINTEGER|UBIGINT|UHUGEINT|FLOAT|REAL|DOUBLE|DECIMAL|NUMERIC|INT[1248]|FLOAT[48])$/.test(type)) {
        return 'number';
    }
    if (type === 'BOOLEAN' || type === 'BOOL') {
        return 'boolean';
    }
    if (/^(DATE|TIME|TIMESTAMP|TIMESTAMPTZ|TIMESTAMP WITH TIME ZONE|TIMESTAMP_S|TIMESTAMP_MS|TIMESTAMP_NS|TIMETZ|TIME WITH TIME ZONE)$/.test(type)) {
        return 'time';
    }
    if (/^(VARCHAR|TEXT|STRING|CHAR|BPCHAR|UUID|ENUM)$/.test(type)) {
        return 'string';
    }
    return 'other';
}

/** 数值转换：数字原样；数字字符串转数字；其余（含空串、null、非数）→ null。 */
export function toNumber(value: unknown): number | null {
    if (typeof value === 'number') {
        return Number.isFinite(value) ? value : null;
    }
    if (typeof value === 'bigint') {
        return Number(value);
    }
    if (typeof value === 'boolean') {
        return value ? 1 : 0;
    }
    if (typeof value === 'string' && value.trim() !== '') {
        const n = Number(value);
        return Number.isFinite(n) ? n : null;
    }
    return null;
}

/** 维度值（类目、扇区名、筛选候选）的显示文本。null → "(null)"。 */
export function toLabel(value: unknown): string {
    if (value === null || value === undefined) {
        return '(null)';
    }
    if (typeof value === 'object') {
        return JSON.stringify(value);
    }
    return String(value);
}

export class ApiError extends Error {
    // 不用构造参数属性：node 的类型擦除（单测）不支持
    readonly status: number;
    readonly retCode: number | null;

    constructor(message: string, status: number, retCode: number | null) {
        super(message);
        this.status = status;
        this.retCode = retCode;
    }
}

/**
 * dbserver 数据服务的返回 → Frame。
 * `{retCode, retMsg, data:{columnNames, columnTypes, dataset:[[...]]}}`；retCode ≠ 0 抛 ApiError。
 */
export function normalize(payload: unknown, maxRows: number = DEFAULT_MAX_ROWS, status = 200): Frame {
    const body = (payload ?? {}) as Record<string, unknown>;
    const retCode = typeof body.retCode === 'number' ? body.retCode : null;
    if (retCode !== 0) {
        const message = typeof body.retMsg === 'string' && body.retMsg ? body.retMsg : `HTTP ${status}`;
        throw new ApiError(message, status, retCode);
    }
    const data = (body.data ?? {}) as Record<string, unknown>;
    const columns = Array.isArray(data.columnNames) ? (data.columnNames as unknown[]).map(String) : [];
    const types = Array.isArray(data.columnTypes) ? (data.columnTypes as unknown[]).map(String) : [];
    const kinds = columns.map((_, i) => kindOf(types[i]));
    const dataset = Array.isArray(data.dataset) ? (data.dataset as unknown[][]) : [];
    const limit = maxRows > 0 ? Math.min(maxRows, dataset.length) : dataset.length;
    const rows: Row[] = new Array(limit);
    for (let r = 0; r < limit; r++) {
        const source = dataset[r] ?? [];
        const row: Row = {};
        for (let c = 0; c < columns.length; c++) {
            let value = source[c] ?? null;
            // 数值列里出现字符串（个别驱动把 DECIMAL/HUGEINT 序列化成字符串）统一转数字
            if (kinds[c] === 'number' && typeof value === 'string') {
                value = toNumber(value);
            }
            row[columns[c]] = value;
        }
        rows[r] = row;
    }
    return { columns, types, kinds, rows, totalRows: dataset.length, truncated: limit < dataset.length };
}

/** 对一组值做聚合。null 不参与（count 只数非 null）；全为 null 时返回 null。 */
export function aggregateValues(values: unknown[], fn: Aggregate): number | null {
    if (fn === 'count') {
        return values.filter(v => v !== null && v !== undefined).length;
    }
    if (fn === 'first' || fn === 'none') {
        return values.length ? toNumber(values[0]) : null;
    }
    const numbers = values.map(toNumber).filter((n): n is number => n !== null);
    if (!numbers.length) {
        return null;
    }
    switch (fn) {
        case 'avg':
            return numbers.reduce((a, b) => a + b, 0) / numbers.length;
        case 'min':
            return Math.min(...numbers);
        case 'max':
            return Math.max(...numbers);
        default:
            return numbers.reduce((a, b) => a + b, 0);
    }
}

/**
 * 按 keys 分组（保持首次出现的顺序），对 valueFields 聚合。
 * 返回每组：键值 + 每个值字段的聚合结果。`none` 不分组，每行一组。
 */
export function groupBy(rows: Row[], keys: string[], valueFields: string[], fn: Aggregate):
    Array<{ keys: unknown[]; values: Array<number | null> }> {
    if (fn === 'none') {
        return rows.map(row => ({
            keys: keys.map(k => row[k] ?? null),
            values: valueFields.map(f => toNumber(row[f]))
        }));
    }
    const groups = new Map<string, { keys: unknown[]; buckets: unknown[][] }>();
    for (const row of rows) {
        const keyValues = keys.map(k => row[k] ?? null);
        const id = JSON.stringify(keyValues);
        let group = groups.get(id);
        if (!group) {
            group = { keys: keyValues, buckets: valueFields.map(() => []) };
            groups.set(id, group);
        }
        valueFields.forEach((f, i) => group!.buckets[i].push(row[f] ?? null));
    }
    return Array.from(groups.values()).map(g => ({
        keys: g.keys,
        values: g.buckets.map(bucket => aggregateValues(bucket, fn))
    }));
}

/** 某字段的去重取值（保持出现顺序），筛选器候选用。 */
export function distinct(rows: Row[], field: string, limit = 1000): unknown[] {
    const seen = new Set<string>();
    const values: unknown[] = [];
    for (const row of rows) {
        const value = row[field] ?? null;
        const key = JSON.stringify(value);
        if (!seen.has(key)) {
            seen.add(key);
            values.push(value);
            if (values.length >= limit) {
                break;
            }
        }
    }
    return values;
}

export function asList(value: string | string[] | undefined | null): string[] {
    if (value === undefined || value === null || value === '') {
        return [];
    }
    return Array.isArray(value) ? value.filter(v => v) : [value];
}
