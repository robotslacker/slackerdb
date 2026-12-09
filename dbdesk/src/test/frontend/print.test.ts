import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
    A4_LANDSCAPE, cellHeight, pageGridHeight, paginate, printDocument, rowsThatFit, tableRowsFit
} from '../../main/frontend/src/desk/print';
import type { Box, PrintMetrics } from '../../main/frontend/src/desk/print';

const M: PrintMetrics = A4_LANDSCAPE;
const box = (x: number, y: number, w: number, h: number): Box => ({ x, y, w, h });

/** 每页：组件完整落在页内，页高放得下 */
function assertNoCut(boxes: Box[], m: PrintMetrics = M): void {
    const pages = paginate(boxes, m);
    const seen = new Set<number>();
    pages.forEach((page, index) => {
        for (const i of page.items) {
            assert.ok(boxes[i].y >= page.start && boxes[i].y + boxes[i].h <= page.end, `box ${i} inside page ${index}`);
            assert.ok(!seen.has(i), `box ${i} printed once`);
            seen.add(i);
        }
        const used = cellHeight(page.end - page.start, page.rowPx, m.gap);
        assert.ok(used <= pageGridHeight(index, m), `page ${index}: ${used}px fits ${pageGridHeight(index, m)}px`);
    });
    assert.equal(seen.size, boxes.filter(b => b.w > 0 && b.h > 0).length, 'every widget printed');
}

test('rows that fit an A4 landscape page', () => {
    assert.equal(rowsThatFit(pageGridHeight(0), M.rowPx, M.gap), 9);
    assert.equal(rowsThatFit(pageGridHeight(1), M.rowPx, M.gap), 10);
    assert.equal(cellHeight(4, 60, 6), 258);
});

test('a small dashboard is one page at full row height', () => {
    const pages = paginate([box(0, 0, 6, 4), box(6, 0, 6, 4)]);
    assert.equal(pages.length, 1);
    assert.deepEqual(pages[0], { start: 0, end: 4, rowPx: 60, items: [0, 1] });
});

test('breaks only between widgets, never through one', () => {
    // 两排 4 行高的图 + 一张 5 行高的表：第一页最多 9 行 → 0–8，表格整体换到第二页
    const boxes = [box(0, 0, 6, 4), box(6, 0, 6, 4), box(0, 4, 6, 4), box(6, 4, 6, 4), box(0, 8, 12, 5)];
    const pages = paginate(boxes);
    assert.deepEqual(pages.map(p => [p.start, p.end]), [[0, 8], [8, 13]]);
    assertNoCut(boxes);
});

test('staggered widgets: the cut skips rows a widget spans', () => {
    // 左列 0–5、5–10；右列 0–3、3–8、8–12：3、5、8、10 都被另一列的组件跨过，唯一的可切点是 12
    const boxes = [box(0, 0, 6, 5), box(0, 5, 6, 5), box(6, 0, 6, 3), box(6, 3, 6, 5), box(6, 8, 6, 4)];
    const pages = paginate(boxes);
    assert.equal(pages.length, 1, 'no cut fits: one page, rows shrunk');
    assert.ok(pages[0].rowPx < M.rowPx);
    assertNoCut(boxes);
});

test('a widget taller than a page is shrunk, not split', () => {
    const boxes = [box(0, 0, 12, 3), box(0, 3, 12, 14), box(0, 17, 6, 4)];
    const pages = paginate(boxes);
    assert.deepEqual(pages.map(p => [p.start, p.end]), [[0, 3], [3, 17], [17, 21]]);
    assert.equal(pages[0].rowPx, 60);
    assert.ok(pages[1].rowPx < 60);
    assertNoCut(boxes);
});

test('blank rows between bands are skipped; empty widgets ignored', () => {
    const boxes = [box(0, 0, 12, 2), box(0, 0, 0, 0), box(0, 30, 12, 2)];
    const pages = paginate(boxes);
    // 第一页只到第 2 行（页尾空行不占位），第二页从第 30 行起
    assert.deepEqual(pages.map(p => [p.start, p.end, p.items]), [[0, 2, [0]], [30, 32, [2]]]);
    assert.deepEqual(paginate([]), []);
});

test('random layouts never cut a widget', () => {
    let seed = 7;
    const rnd = (n: number) => {
        seed = (seed * 1103515245 + 12345) % 2147483648;
        return seed % n;
    };
    for (let round = 0; round < 200; round++) {
        const boxes: Box[] = [];
        for (let i = 0; i < 1 + rnd(15); i++) {
            const w = 1 + rnd(12);
            boxes.push(box(rnd(13 - w), rnd(30), w, 1 + rnd(12)));
        }
        assertNoCut(boxes);
    }
});

test('table rows that fit a cell', () => {
    assert.equal(tableRowsFit(cellHeight(5, 60, 6)), 17);
    assert.equal(tableRowsFit(40), 0);
});

test('document places cells relative to the page and escapes the title', () => {
    const pages = paginate([box(0, 0, 6, 4), box(0, 12, 6, 4)]);
    const html = printDocument({
        title: 'Sales <Q4>',
        meta: ['Printed now', ''],
        pages: pages.map(page => ({ page, cells: page.items.map(() => ({ box: page.start ? box(0, 12, 6, 4) : box(0, 0, 6, 4), html: 'x', cls: 'image' })) }))
    });
    assert.equal(html.split('<section class="page">').length - 1, 2);
    assert.ok(html.includes('Sales &lt;Q4&gt;'));
    assert.ok(html.includes('grid-row:1 / span 4'), 'second page starts at its own row 1');
    assert.ok(!html.includes('grid-row:13'));
    assert.equal(html.split('<p>').length - 1, 1, 'empty meta lines dropped');
});
