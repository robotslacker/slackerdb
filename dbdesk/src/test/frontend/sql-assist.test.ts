import { test } from 'node:test';
import assert from 'node:assert/strict';
import { fitFormatted, formatRange, shouldComplete, toResult } from '../../main/frontend/src/desk/sql-assist.ts';

test('auto completion only fires while typing a name or after a dot', () => {
    assert.equal(shouldComplete('select * from sa', false), true);
    assert.equal(shouldComplete('select o.', false), true);
    assert.equal(shouldComplete('select "My Table".', false), true);
    assert.equal(shouldComplete('select 中', false), true);
    assert.equal(shouldComplete('select ', false), false);
    assert.equal(shouldComplete('select 1', false), false);
    assert.equal(shouldComplete('select ', true), true);
});

test('server options keep their order through boosts', () => {
    const r = toResult({ from: 3, to: 5, source: 'extension', options: [
        { label: 'amount', type: 'property', detail: 'orders · DOUBLE' },
        { label: 'ABORT', type: 'keyword', detail: '' }] })!;
    assert.equal(r.from, 3);
    assert.equal(r.to, 5);
    assert.deepEqual(r.options.map(o => o.label), ['amount', 'ABORT']);
    assert.ok(r.options[0].boost! > r.options[1].boost!);
    assert.equal(r.options[1].detail, undefined);
    assert.ok(r.validFor!.test('amo'));
    assert.ok(!r.validFor!.test('a b'));
    assert.equal(toResult({ from: 0, to: 0, source: 'none', options: [] }), null);
    assert.equal(toResult(null), null);
});

test('format range is the whole text or the selected lines', () => {
    const doc = 'select 1;\nselect a,b from t;\nselect 3;';
    assert.deepEqual(formatRange(doc, { from: 4, to: 4 }), { from: 0, to: doc.length });
    // 选中第二行中间一段 → 整个第二行
    assert.deepEqual(formatRange(doc, { from: 14, to: 18 }), { from: 10, to: 28 });
    assert.equal(doc.slice(10, 28), 'select a,b from t;');
    // 选到第三行行首（含换行）→ 不吞第三行
    assert.deepEqual(formatRange(doc, { from: 10, to: 29 }), { from: 10, to: 28 });
    assert.deepEqual(formatRange(doc, { from: 0, to: 3 }), { from: 0, to: 9 });
});

test('formatted text keeps the original trailing newline habit', () => {
    assert.equal(fitFormatted('select 1\n', 'SELECT 1;\n\n'), 'SELECT 1;\n');
    assert.equal(fitFormatted('select 1', 'SELECT 1;\n'), 'SELECT 1;');
});
