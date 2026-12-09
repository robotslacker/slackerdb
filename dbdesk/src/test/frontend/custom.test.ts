import { test } from 'node:test';
import assert from 'node:assert/strict';
import { deepMerge, injectPlaceholders } from '../../main/frontend/src/desk/custom';
import { SALES } from './fixtures';

test('placeholders are replaced only as whole string values', () => {
    const option = injectPlaceholders({
        dataset: { source: '$rows' },
        xAxis: { data: '$col:region', name: 'see $rows' },
        legend: { data: '$columns' },
        gauge: '$value:amount',
        missing: '$col:nope'
    }, SALES) as Record<string, any>;
    assert.equal(option.dataset.source.length, 5);
    assert.deepEqual(option.xAxis.data, ['East', 'East', 'North', 'North', 'East']);
    assert.equal(option.xAxis.name, 'see $rows');
    assert.deepEqual(option.legend.data, ['region', 'month', 'amount']);
    assert.equal(option.gauge, 10);
    assert.deepEqual(option.missing, []);
});

test('deepMerge merges objects, replaces scalars, merges object arrays by index and keeps the tail', () => {
    const merged = deepMerge(
        { a: { b: 1, c: 2 }, series: [{ type: 'bar', label: { show: false } }, { type: 'bar' }], list: [1, 2, 3] },
        { a: { c: 3 }, series: [{ label: { show: true } }], list: [9] }
    );
    assert.deepEqual(merged, { a: { b: 1, c: 3 }, series: [{ type: 'bar', label: { show: true } }, { type: 'bar' }], list: [9] });
});
