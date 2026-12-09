import type { Frame } from './types';

type Json = unknown;

/**
 * 高级自定义模式的数据注入：option 中**整个字符串值**等于占位符时替换。
 *  - "$rows"        → 行对象数组（配合 dataset.source + encode 最常用）
 *  - "$columns"     → 列名数组
 *  - "$col:字段"    → 该列的值数组
 *  - "$value:字段"  → 第一行该字段的值（仪表盘 gauge 之类）
 * 不认识的 "$col:xxx" 替换为空数组。只做替换，不求值任何表达式。
 */
export function injectPlaceholders(option: Json, frame: Frame): Json {
    if (typeof option === 'string') {
        if (option === '$rows') {
            return frame.rows;
        }
        if (option === '$columns') {
            return frame.columns;
        }
        if (option.startsWith('$col:')) {
            const field = option.slice(5);
            return frame.columns.includes(field) ? frame.rows.map(row => row[field] ?? null) : [];
        }
        if (option.startsWith('$value:')) {
            const field = option.slice(7);
            return frame.rows.length ? frame.rows[0][field] ?? null : null;
        }
        return option;
    }
    if (Array.isArray(option)) {
        return option.map(item => injectPlaceholders(item, frame));
    }
    if (option && typeof option === 'object') {
        const result: Record<string, Json> = {};
        for (const [key, value] of Object.entries(option as Record<string, Json>)) {
            result[key] = injectPlaceholders(value, frame);
        }
        return result;
    }
    return option;
}

function isPlainObject(value: Json): value is Record<string, Json> {
    return !!value && typeof value === 'object' && !Array.isArray(value);
}

/**
 * optionOverride 合并：对象递归合并；标量整体替换；
 * 数组：override 的元素全是对象时按下标合并并保留 base 多出的元素
 * （只写 [{label:{show:true}}] 就能改 series[0] 而不动其余 series）；否则整体替换。
 */
export function deepMerge(base: Json, override: Json): Json {
    if (override === undefined) {
        return base;
    }
    if (Array.isArray(override) && Array.isArray(base) && override.length && override.every(isPlainObject)) {
        const merged = override.map((item, i) => (isPlainObject(base[i]) ? deepMerge(base[i], item) : item));
        return merged.concat(base.slice(override.length));
    }
    if (isPlainObject(override) && isPlainObject(base)) {
        const result: Record<string, Json> = { ...base };
        for (const [key, value] of Object.entries(override)) {
            result[key] = deepMerge(base[key], value);
        }
        return result;
    }
    return override;
}
