import { test } from 'node:test';
import assert from 'node:assert/strict';
import { buildTreeNodes, buildWidget, MappingError, optionFor, PIE_COMPACT_BELOW, sortRows, WIDGETS } from '../../main/frontend/src/desk/widgets';
import type { ChartModel, FilterModel, KpiModel, TableModel } from '../../main/frontend/src/desk/widgets';
import type { WidgetDef } from '../../main/frontend/src/desk/types';
import { WIDGET_TYPES } from '../../main/frontend/src/desk/types';
import { frame, SALES } from './fixtures';

const L = { x: 0, y: 0, w: 4, h: 3 };
const def = (d: Partial<WidgetDef>): WidgetDef => ({ id: 'w', type: 'bar', layout: L, ...d } as WidgetDef);
const opt = (m: unknown) => (m as ChartModel).option as Record<string, any>;

test('every widget type is registered', () => {
    for (const type of WIDGET_TYPES) {
        assert.ok(WIDGETS[type], type);
    }
});

test('bar aggregates by x with sum by default', () => {
    const o = opt(buildWidget(def({ mapping: { x: 'region', y: 'amount' } }), SALES));
    assert.deepEqual(o.xAxis.data, ['East', 'North']);
    assert.deepEqual(o.series[0].data, [31, 12]);
    assert.equal(o.series[0].type, 'bar');
    assert.equal(o.legend.show, false);
});

test('line splits by series field and fills gaps with null', () => {
    const f = frame(['m', 'r', 'v'], ['INTEGER', 'VARCHAR', 'INTEGER'], [[1, 'A', 1], [2, 'A', 2], [2, 'B', 5]]);
    const o = opt(buildWidget(def({ type: 'line', mapping: { x: 'm', y: ['v'], series: 'r' }, options: { smooth: true } }), f));
    assert.deepEqual(o.xAxis.data, ['1', '2']);
    assert.deepEqual(o.series.map((s: any) => [s.name, s.data]), [['A', [1, 2]], ['B', [null, 5]]]);
    assert.equal(o.series[0].smooth, true);
    assert.equal(o.legend.show, true);
});

test('bar options: multiple y, stack, horizontal, sort, aggregate', () => {
    const o = opt(buildWidget(def({ mapping: { x: 'region', y: ['amount', 'month'] },
        options: { stack: true, horizontal: true, sort: 'asc', aggregate: 'max' } }), SALES));
    assert.equal(o.yAxis.type, 'category');
    assert.deepEqual(o.yAxis.data, ['North', 'East']);
    assert.deepEqual(o.series[0].data, [7, 20]);
    assert.equal(o.series[1].stack, 'total');
});

test('optionOverride is merged over the generated option', () => {
    const o = opt(buildWidget(def({ mapping: { x: 'region', y: 'amount' }, optionOverride: { series: [{ color: '#f00' }], yAxis: { name: 'CNY' } } }), SALES));
    assert.equal(o.series[0].color, '#f00');
    assert.equal(o.series[0].type, 'bar');
    assert.equal(o.yAxis.name, 'CNY');
});

test('mapping errors name the role or the unknown field', () => {
    assert.throws(() => buildWidget(def({ mapping: { y: 'amount' } }), SALES),
        (e: unknown) => e instanceof MappingError && e.key === 'missingField' && e.args[0] === 'x');
    assert.throws(() => buildWidget(def({ mapping: { x: 'nope', y: 'amount' } }), SALES),
        (e: unknown) => e instanceof MappingError && e.key === 'unknownField' && e.args[0] === 'nope');
    assert.throws(() => buildWidget(def({ type: 'gauge' as never }), SALES),
        (e: unknown) => e instanceof MappingError && e.key === 'unknownType');
});

test('pie groups by name; top N folds the rest into Other', () => {
    const f = frame(['n', 'v'], ['VARCHAR', 'INTEGER'], [['a', 5], ['b', 3], ['c', 1], ['d', 1], ['a', 1]]);
    const o = opt(buildWidget(def({ type: 'pie', mapping: { name: 'n', value: 'v' }, options: { top: 3, donut: true } }), f));
    assert.deepEqual(o.series[0].data, [{ name: 'a', value: 6 }, { name: 'b', value: 3 }, { name: 'Other', value: 2 }]);
    assert.deepEqual(o.series[0].radius, ['35%', '58%']);
});

test('narrow pies move labels into the legend; labels off means no compact variant', () => {
    const f = frame(['n', 'v'], ['VARCHAR', 'INTEGER'], [['a', 5], ['b', 3]]);
    const model = buildWidget(def({ type: 'pie', mapping: { name: 'n', value: 'v' }, options: { legend: false } }), f) as ChartModel;
    assert.equal(optionFor(model, PIE_COMPACT_BELOW + 1), model.option);
    assert.equal(optionFor(model, 0), model.option, 'unknown width keeps the full option');
    const narrow = optionFor(model, 300) as Record<string, any>;
    assert.equal(narrow.series[0].label.show, false);
    assert.equal(narrow.legend.show, true, 'legend replaces the labels even if turned off');
    assert.equal(opt(model).series[0].label.show, true);
    const plain = buildWidget(def({ type: 'pie', mapping: { name: 'n', value: 'v' }, options: { labels: false } }), f) as ChartModel;
    assert.equal(plain.compact, undefined);
    assert.equal(optionFor(plain, 300), plain.option);
});

test('scatter uses value axes for numbers, splits series and maps size', () => {
    const f = frame(['x', 'y', 's', 'g'], ['DOUBLE', 'DOUBLE', 'INTEGER', 'VARCHAR'],
        [[1, 2, 10, 'A'], [2, 3, 20, 'B'], [3, null, 5, 'A']]);
    const o = opt(buildWidget(def({ type: 'scatter', mapping: { x: 'x', y: 'y', size: 's', series: 'g' } }), f));
    assert.equal(o.xAxis.type, 'value');
    assert.equal(o.series.length, 2);
    assert.equal(o.series[0].data.length, 1, 'rows with null y are skipped');
    assert.deepEqual(o.series[0].data[0].value, [1, 2, 10]);
    assert.equal(o.series[0].data[0].symbolSize, 6);
    assert.equal(o.series[1].data[0].symbolSize, 36);
});

test('kpi takes the first row and compares', () => {
    const f = frame(['v', 'c', 'l'], ['DECIMAL(10,2)', 'DECIMAL(10,2)', 'VARCHAR'], [[1234.5, 1000, 'Revenue']]);
    const m = buildWidget(def({ type: 'kpi', mapping: { value: 'v', compare: 'c', label: 'l' }, options: { format: { prefix: '¥', digits: 1 } } }), f) as KpiModel;
    assert.equal(m.text, '¥1,234.5');
    assert.equal(m.label, 'Revenue');
    assert.equal(m.compareText, '¥1,000.0');
    assert.equal(m.deltaText, '▲ 23.5%');
    const empty = buildWidget(def({ type: 'kpi', mapping: { value: 'v' } }), frame(['v'], ['INTEGER'], [])) as KpiModel;
    assert.equal(empty.text, '—');
});

test('kpi percent format and aggregate', () => {
    const f = frame(['r'], ['DOUBLE'], [[0.1], [0.3]]);
    const m = buildWidget(def({ type: 'kpi', mapping: { value: 'r' }, options: { aggregate: 'avg', format: { percent: true } } }), f) as KpiModel;
    assert.equal(m.text, '20%');
});

test('table defaults to all columns; declared columns keep labels', () => {
    const all = buildWidget(def({ type: 'table' }), SALES) as TableModel;
    assert.deepEqual(all.columns.map(c => [c.field, c.numeric]), [['region', false], ['month', true], ['amount', true]]);
    const some = buildWidget(def({ type: 'table', mapping: { columns: ['region', { field: 'amount', label: 'Amount' }] }, options: { pageSize: 50 } }), SALES) as TableModel;
    assert.deepEqual(some.columns.map(c => c.label), ['region', 'Amount']);
    assert.equal(some.pageSize, 50);
});

test('sortRows is stable and puts nulls last in both directions', () => {
    const rows = [{ a: 2, i: 0 }, { a: null, i: 1 }, { a: 1, i: 2 }, { a: 2, i: 3 }];
    assert.deepEqual(sortRows(rows, 'a', 'asc').map(r => r.i), [2, 0, 3, 1]);
    assert.deepEqual(sortRows(rows, 'a', 'desc').map(r => r.i), [0, 3, 2, 1]);
});

test('filter lists sorted distinct choices', () => {
    const m = buildWidget(def({ type: 'filter', mapping: { field: 'region' }, options: { control: 'multi' } }), SALES) as FilterModel;
    assert.equal(m.control, 'multi');
    assert.deepEqual(m.choices.map(c => c.label), ['East', 'North']);
});

test('tree from parent/child rows, with a cycle broken', () => {
    const f = frame(['id', 'parent', 'name', 'v'], ['INTEGER', 'INTEGER', 'VARCHAR', 'INTEGER'], [
        [1, null, 'Company', 0], [2, 1, 'Sales', 3], [3, 1, 'R&D', 4], [4, 2, 'East', 1], [5, 6, 'X', 0], [6, 5, 'Y', 0]
    ]);
    const roots = buildTreeNodes(def({ type: 'tree', mapping: { id: 'id', parent: 'parent', name: 'name', value: 'v' } }), f);
    assert.equal(roots[0].name, 'Company');
    assert.deepEqual(roots[0].children!.map(c => c.name), ['Sales', 'R&D']);
    assert.equal(roots[0].children![0].children![0].name, 'East');
    assert.equal(roots.length, 2, 'the X/Y cycle yields one extra root');
    const o = opt(buildWidget(def({ type: 'tree', title: 'Org', mapping: { id: 'id', parent: 'parent', name: 'name' } }), f));
    assert.equal(o.series[0].type, 'tree');
    assert.equal(o.series[0].data[0].name, 'Org', 'several roots are wrapped');
});

test('tree from paths sums leaf values; treemap style', () => {
    const f = frame(['p', 'v'], ['VARCHAR', 'INTEGER'], [['a/b', 1], ['a/c', 2], ['a/b', 3], ['d', 4]]);
    const roots = buildTreeNodes(def({ type: 'tree', mapping: { path: 'p', value: 'v' } }), f);
    assert.deepEqual(roots, [{ name: 'a', key: 'a', children: [{ name: 'b', key: 'a/b', value: 4 }, { name: 'c', key: 'a/c', value: 2 }] },
        { name: 'd', key: 'd', value: 4 }]);
    const o = opt(buildWidget(def({ type: 'tree', mapping: { path: 'p', value: 'v' }, options: { style: 'treemap' } }), f));
    assert.equal(o.series[0].type, 'treemap');
    assert.equal(o.series[0].data.length, 2);
});

test('custom injects data into a raw option', () => {
    const m = buildWidget(def({ type: 'custom', option: { dataset: { source: '$rows' }, series: [{ type: 'bar', encode: { x: 'region', y: 'amount' } }] } }), SALES);
    assert.equal(opt(m).dataset.source.length, 5);
    assert.throws(() => buildWidget(def({ type: 'custom' }), SALES), (e: unknown) => e instanceof MappingError && e.key === 'missingOption');
});

test('unregistered ECharts types and components are reported, not silently blank', () => {
    assert.throws(() => buildWidget(def({ type: 'custom', option: { series: [{ type: 'sankey', data: [] }] } }), SALES),
        (e: unknown) => e instanceof MappingError && e.key === 'unsupported' && e.args[0] === 'series.type=sankey');
    assert.throws(() => buildWidget(def({ type: 'custom', option: { geo: {}, series: [] } }), SALES),
        (e: unknown) => e instanceof MappingError && e.args[0] === 'geo');
    assert.throws(() => buildWidget(def({ mapping: { x: 'region', y: 'amount' }, optionOverride: { toolbox: {} } }), SALES),
        (e: unknown) => e instanceof MappingError && e.args[0] === 'toolbox');
    assert.doesNotThrow(() => buildWidget(def({ type: 'custom', option: { series: { type: 'gauge' } } }), SALES));
});
