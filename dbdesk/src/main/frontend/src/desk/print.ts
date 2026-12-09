/**
 * 打印页（D5）：把 12 列栅格布局分到 A4 横向的若干页上，**任何组件都不跨页**。
 *
 * 纯函数，不碰 DOM、不 import echarts：分页规则由 node:test 覆盖，desk-dashboard.ts 只负责
 * 为每个组件生成内容（SVG 图片、表格、筛选器的当前取值）再调用 {@link printDocument}。
 *
 * 分页：一个行号 r 是"可切点"当且仅当没有组件跨过它（y < r < y + h）。每页尽量多放行，
 * 在页高允许的最后一个可切点分页；某一段连续不可切的行本身就超过一页时，这一页把行高缩小
 * 到放得下为止（图片按比例缩小，表格少打几行），而不是把组件切开。
 */
import { escapeHtml } from './format';

export interface Box {
    x: number;
    y: number;
    w: number;
    h: number;
}

/** 页面尺寸（CSS px，96 dpi）。A4 横向去掉 10 mm 页边距约为 1047 × 718，留一点余量。 */
export interface PrintMetrics {
    width: number;
    height: number;
    /** 第一页顶部标题区的高度 */
    header: number;
    rowPx: number;
    gap: number;
}

export const A4_LANDSCAPE: PrintMetrics = { width: 1040, height: 700, header: 58, rowPx: 60, gap: 6 };

export interface PrintPage {
    /** 本页的首行（含）与末行（不含），按栅格行号 */
    start: number;
    end: number;
    /** 本页的行高；放不下时小于 metrics.rowPx */
    rowPx: number;
    /** 本页的组件（boxes 的下标） */
    items: number[];
}

/** 给定高度放得下几行栅格。 */
export function rowsThatFit(height: number, rowPx: number, gap: number): number {
    return Math.max(1, Math.floor((height + gap) / (rowPx + gap)));
}

/** h 行高的组件在打印页上的像素高度。 */
export function cellHeight(h: number, rowPx: number, gap: number): number {
    return h * rowPx + (h - 1) * gap;
}

/** 第 i 页可用于栅格的高度（第一页要减去标题区）。 */
export function pageGridHeight(index: number, m: PrintMetrics = A4_LANDSCAPE): number {
    return m.height - (index === 0 ? m.header : 0);
}

export function paginate(boxes: Box[], m: PrintMetrics = A4_LANDSCAPE): PrintPage[] {
    const pages: PrintPage[] = [];
    const valid = boxes.filter(b => b.h > 0 && b.w > 0);
    if (valid.length === 0) {
        return pages;
    }
    const last = Math.max(...valid.map(b => b.y + b.h));
    const cuts: number[] = [];
    for (let r = 1; r <= last; r++) {
        if (r === last || !valid.some(b => b.y < r && r < b.y + b.h)) {
            cuts.push(r);
        }
    }
    let start = Math.min(...valid.map(b => b.y));
    for (;;) {
        const avail = pageGridHeight(pages.length, m);
        const fit = rowsThatFit(avail, m.rowPx, m.gap);
        const reachable = cuts.filter(c => c > start);
        const fitting = reachable.filter(c => c - start <= fit);
        const cut = fitting.length ? fitting[fitting.length - 1] : reachable[0];
        const items: number[] = [];
        boxes.forEach((b, i) => {
            if (b.h > 0 && b.w > 0 && b.y >= start && b.y < cut) {
                items.push(i);
            }
        });
        // 页尾的空行不占位
        const end = Math.max(...items.map(i => boxes[i].y + boxes[i].h));
        const rows = end - start;
        const rowPx = rows <= fit ? m.rowPx : Math.max(8, Math.floor((avail + m.gap) / rows - m.gap));
        pages.push({ start, end, rowPx, items });
        const rest = valid.filter(b => b.y >= cut).map(b => b.y);
        if (rest.length === 0) {
            return pages;
        }
        start = Math.min(...rest);
    }
}

// ------------------------------------------------------------------ 表格

/** 打印表格的固定尺寸（px）：标题、表头、页脚与每行高度，与 printDocument 的样式一致。 */
const TABLE_TITLE = 22;
const TABLE_HEAD = 18;
const TABLE_FOOT = 16;
const TABLE_ROW = 15;

/** 高 cellPx 的组件里放得下几行表格数据。 */
export function tableRowsFit(cellPx: number): number {
    return Math.max(0, Math.floor((cellPx - TABLE_TITLE - TABLE_HEAD - TABLE_FOOT - 4) / TABLE_ROW));
}

// ------------------------------------------------------------------ 文档

export interface PrintCell {
    box: Box;
    /** 已转义好的 HTML（图片、表格或文本） */
    html: string;
    /** 附加的样式类：table / filter / image */
    cls: string;
}

export interface PrintDoc {
    title: string;
    /** 标题下的一行说明（打印时间、联动选择等），纯文本 */
    meta: string[];
    pages: Array<{ page: PrintPage; cells: PrintCell[] }>;
}

export function printDocument(doc: PrintDoc, m: PrintMetrics = A4_LANDSCAPE): string {
    const pages = doc.pages.map(({ page, cells }, index) => {
        const height = pageGridHeight(index, m);
        const header = index === 0
            ? `<header><h1>${escapeHtml(doc.title)}</h1>`
                + doc.meta.filter(Boolean).map(line => `<p>${escapeHtml(line)}</p>`).join('') + `</header>`
            : '';
        const grid = cells.map(cell => {
            const b = cell.box;
            const place = `grid-column:${b.x + 1} / span ${b.w};grid-row:${b.y - page.start + 1} / span ${b.h}`;
            return `<div class="cell ${cell.cls}" style="${place}">${cell.html}</div>`;
        }).join('');
        return `<section class="page">${header}<div class="grid" style="height:${height}px;`
            + `grid-template-rows:repeat(${page.end - page.start}, ${page.rowPx}px)">${grid}</div></section>`;
    }).join('');
    return `<!DOCTYPE html><html><head><meta charset="utf-8"><title>${escapeHtml(doc.title)}</title><style>`
        + `@page { size: A4 landscape; margin: 10mm; }`
        + `html, body { margin: 0; font-family: sans-serif; color: #1f2329; -webkit-print-color-adjust: exact; print-color-adjust: exact; }`
        + `.page { width: ${m.width}px; height: ${m.height}px; overflow: hidden; break-after: page; }`
        + `.page:last-child { break-after: auto; }`
        + `header { height: ${m.header}px; overflow: hidden; }`
        + `h1 { font-size: 16px; margin: 0 0 4px; } header p { font-size: 11px; color: #5c6573; margin: 0 0 2px; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }`
        + `h2 { font-size: 12px; height: ${TABLE_TITLE - 6}px; line-height: ${TABLE_TITLE - 6}px; margin: 3px 6px; text-align: center; overflow: hidden; white-space: nowrap; }`
        + `.grid { display: grid; grid-template-columns: repeat(12, 1fr); gap: ${m.gap}px; overflow: hidden; }`
        + `.cell { border: 1px solid #d5d9e0; break-inside: avoid; overflow: hidden; display: flex; flex-direction: column; min-width: 0; min-height: 0; }`
        + `.cell.image img { flex: 1; min-height: 0; width: 100%; object-fit: contain; }`
        + `.cell.filter .value { padding: 2px 8px; font-size: 13px; text-align: center; }`
        + `table { border-collapse: collapse; width: 100%; font-size: 10px; table-layout: fixed; }`
        + `th { height: ${TABLE_HEAD - 4}px; } td { height: ${TABLE_ROW - 4}px; }`
        + `th, td { padding: 1px 4px; border-bottom: 1px solid #eee; text-align: left; line-height: ${TABLE_ROW - 4}px;`
        + ` white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }`
        + `.dd-num { text-align: right; }`
        + `.foot { margin-top: auto; height: ${TABLE_FOOT}px; line-height: ${TABLE_FOOT}px; font-size: 10px; color: #5c6573; text-align: right; padding: 0 6px; }`
        + `</style></head><body>${pages}</body></html>`;
}
