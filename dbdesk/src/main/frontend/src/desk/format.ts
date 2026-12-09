import { toNumber } from './data';
import type { NumberFormat } from './types';

/** 数值格式化（KPI、表格、标签）。非数值原样转字符串，null → 空串。 */
export function formatValue(value: unknown, format: NumberFormat | undefined = undefined): string {
    if (value === null || value === undefined) {
        return '';
    }
    const n = toNumber(value);
    if (n === null || typeof value === 'boolean') {
        return String(value);
    }
    const f = format ?? {};
    const scaled = f.percent ? n * 100 : n;
    const digits = f.digits ?? (Number.isInteger(scaled) ? 0 : 2);
    const text = scaled.toLocaleString('en-US', {
        minimumFractionDigits: f.digits ?? 0,
        maximumFractionDigits: digits,
        useGrouping: f.thousands ?? true
    });
    return `${f.prefix ?? ''}${text}${f.percent ? '%' : ''}${f.unit ?? ''}`;
}

/** "{0} rows · fetch #{1}" 式模板。 */
export function fill(template: string, ...args: unknown[]): string {
    return template.replace(/\{(\d+)\}/g, (all, i) => (Number(i) < args.length ? String(args[Number(i)]) : all));
}

export function escapeHtml(text: string): string {
    return text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}
