import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
    applyLinkage, clickTarget, describe, highlightFor, LinkageState, localField, matches
} from '../../main/frontend/src/desk/linkage';
import { buildWidget } from '../../main/frontend/src/desk/widgets';
import type { ChartModel, KpiModel } from '../../main/frontend/src/desk/widgets';
import type { WidgetDef } from '../../main/frontend/src/desk/types';
import { frame, SALES } from './fixtures';

const L = { x: 0, y: 0, w: 4, h: 3 };
const def = (d: Partial<WidgetDef>): WidgetDef => ({ id: 'w', type: 'bar', layout: L, ...d } as WidgetDef);
const opt = (m: unknown) => (m as ChartModel).option as Record<string, any>;

test('predicates compare by label and handle nulls', () => {
    assert.ok(matches(1, { op: 'in', values: ['1'] }), 'chart click gives "1", row has 1');
    assert.ok(!matches(null, { op: 'in', values: ['East'] }));
    assert.ok(matches(null, { op: 'in', values: [null] }));
    assert.ok(matches('North-East', { op: 'contains', text: 'east' }));
    assert.ok(!matches(null, { op: 'contains', text: 'x' }));
    assert.ok(matches('2026-01-15T10:00:00', { op: 'between', from: '2026-01-15', to: '2026-01-31' }));
    assert.ok(!matches('2026-02-01', { op: 'between', from: null, to: '2026-01-31' }));
    assert.ok(matches('a/b/c', { op: 'prefix', prefix: 'a/b', separator: '/' }));
    assert.ok(matches('a/b', { op: 'prefix', prefix: 'a/b', separator: '/' }));
    assert.ok(!matches('a/bc', { op: 'prefix', prefix: 'a/b', separator: '/' }));
});

test('same field overrides, different fields AND, source itself is not filtered', () => {
    const state = new LinkageState();
    state.set({ source: 'f1', field: 'region', predicate: { op: 'in', values: ['East'] } });
    state.set({ source: 'w9', field: 'month', predicate: { op: 'in', values: [1] } });
    const table = def({ id: 't', type: 'table' });
    assert.equal(applyLinkage(table, SALES, state).rows.length, 2, 'East AND month 1');
    state.set({ source: 'bar', field: 'region', predicate: { op: 'in', values: ['North'] } });
    assert.equal(state.size, 2);
    assert.equal(state.get('region')!.source, 'bar');
    assert.equal(applyLinkage(table, SALES, state).rows.length, 1);
    // 发出 region 的组件不被 region 过滤，但仍受 month 过滤
    assert.equal(applyLinkage(def({ id: 'bar' }), SALES, state).rows.length, 3);
    // 不接收联动
    assert.equal(applyLinkage(def({ id: 'x', linkage: { listen: false } }), SALES, state), SALES);
});

test('widgets without the field are untouched; linkage.fields maps names', () => {
    const state = new LinkageState();
    state.set({ source: 'a', field: 'area', predicate: { op: 'in', values: ['East'] } });
    const plain = def({ id: 'p' });
    assert.equal(applyLinkage(plain, SALES, state), SALES, 'no column "area" → same object');
    const mapped = def({ id: 'm', linkage: { fields: { area: 'region' } } });
    assert.equal(localField(mapped, SALES, 'area'), 'region');
    assert.equal(applyLinkage(mapped, SALES, state).rows.length, 3);
});

test('toggle: click again clears, additive click builds a set', () => {
    const state = new LinkageState();
    assert.ok(state.toggle('bar', 'region', 'East'));
    assert.deepEqual(state.get('region')!.predicate, { op: 'in', values: ['East'] });
    assert.ok(state.toggle('bar', 'region', 'North'));
    assert.deepEqual(state.get('region')!.predicate, { op: 'in', values: ['North'] });
    state.toggle('bar', 'region', 'East', true);
    assert.deepEqual(state.get('region')!.predicate, { op: 'in', values: ['North', 'East'] });
    state.toggle('bar', 'region', 'North', true);
    assert.deepEqual(state.get('region')!.predicate, { op: 'in', values: ['East'] });
    state.toggle('bar', 'region', 'East');
    assert.equal(state.size, 0, 'second click on the only value clears');
    // 别的组件选了同一个值：点击是"接管"，不是取消
    state.set({ source: 'f', field: 'region', predicate: { op: 'in', values: ['East'] } });
    state.toggle('bar', 'region', 'East');
    assert.equal(state.get('region')!.source, 'bar');
    assert.ok(!state.set({ source: 'bar', field: 'region', predicate: { op: 'in', values: ['East'] } }), 'no change');
    assert.ok(state.set({ source: 'bar', field: 'region', predicate: { op: 'in', values: [] } }), 'empty removes');
    assert.equal(state.size, 0);
});

test('removeSource and clear', () => {
    const state = new LinkageState();
    state.toggle('a', 'region', 'East');
    state.toggle('b', 'month', 1);
    assert.ok(state.removeSource('a'));
    assert.deepEqual(state.list().map(s => s.field), ['month']);
    assert.ok(state.clear());
    assert.ok(!state.clear());
});

test('click targets per widget type; emit=false emits nothing', () => {
    const series = { componentType: 'series' };
    assert.deepEqual(clickTarget(def({ mapping: { x: 'month' } }), { ...series, name: '3' }), { field: 'month', value: '3' });
    assert.equal(clickTarget(def({ mapping: { x: 'month' }, linkage: { emit: false } }), { ...series, name: '3' }), null);
    assert.equal(clickTarget(def({ mapping: { x: 'month' } }), { componentType: 'xAxis', name: '3' }), null);
    assert.deepEqual(clickTarget(def({ type: 'pie', mapping: { name: 'region' } }), { ...series, name: 'East' }),
        { field: 'region', value: 'East' });
    assert.deepEqual(clickTarget(def({ type: 'scatter', mapping: { x: 'a', series: 'region' } }), { ...series, seriesName: 'East' }),
        { field: 'region', value: 'East' });
    assert.deepEqual(clickTarget(def({ type: 'scatter', mapping: { x: 'a' } }), { ...series, data: { value: [5, 6, 7] } }),
        { field: 'a', value: 5 });
    assert.deepEqual(clickTarget(def({ type: 'tree', mapping: { id: 'id', parent: 'p' } }), { ...series, data: { key: '7' } }),
        { field: 'id', value: '7' });
    assert.deepEqual(clickTarget(def({ type: 'tree', mapping: { path: 'path' } }), { ...series, data: { key: 'a/b' } }),
        { field: 'path', value: 'a/b', predicate: { op: 'prefix', prefix: 'a/b', separator: '/' } });
    assert.equal(clickTarget(def({ type: 'tree', mapping: { path: 'path' } }), { ...series, data: { name: 'root' } }), null);
    assert.equal(clickTarget(def({ type: 'kpi', mapping: { value: 'v' } }), { ...series, name: 'x' }), null);
});

test('describe selections', () => {
    assert.equal(describe({ source: 'a', field: 'region', predicate: { op: 'in', values: ['East'] } }), 'region = East');
    assert.equal(describe({ source: 'a', field: 'm', predicate: { op: 'in', values: [1, 2] } }), 'm ∈ 1, 2');
    assert.equal(describe({ source: 'a', field: 'd', predicate: { op: 'between', from: '2026-01-01', to: null } }), 'd 2026-01-01 – …');
});

test('emitting chart dims unselected items; listeners recompute on filtered rows', () => {
    const state = new LinkageState();
    state.toggle('bar', 'region', 'East');
    const bar = def({ id: 'bar', mapping: { x: 'region', y: 'amount' } });
    const o = opt(buildWidget(bar, applyLinkage(bar, SALES, state), highlightFor(bar, state)));
    assert.deepEqual(o.xAxis.data, ['East', 'North'], 'source keeps all categories');
    assert.equal(o.series[0].data[0], 31);
    assert.deepEqual(o.series[0].data[1], { value: 12, itemStyle: { opacity: 0.3 } });

    const pie = def({ id: 'pie', type: 'pie', mapping: { name: 'region', value: 'amount' } });
    state.toggle('pie', 'region', 'North');
    const p = opt(buildWidget(pie, applyLinkage(pie, SALES, state), highlightFor(pie, state)));
    assert.deepEqual(p.series[0].data, [{ name: 'East', value: 31, itemStyle: { opacity: 0.3 } }, { name: 'North', value: 12 }]);

    const kpi = def({ id: 'k', type: 'kpi', mapping: { value: 'amount' }, options: { aggregate: 'sum' } });
    assert.equal((buildWidget(kpi, applyLinkage(kpi, SALES, state)) as KpiModel).value, 12, 'KPI sums only North');
});

test('scatter dims other series; tree marks the selected node', () => {
    const f = frame(['a', 'b', 'g'], ['INTEGER', 'INTEGER', 'VARCHAR'], [[1, 2, 'x'], [3, 4, 'y']]);
    const state = new LinkageState();
    state.toggle('s', 'g', 'x');
    const s = def({ id: 's', type: 'scatter', mapping: { x: 'a', y: 'b', series: 'g' } });
    const o = opt(buildWidget(s, f, highlightFor(s, state)));
    assert.equal(o.series[0].itemStyle, undefined);
    assert.deepEqual(o.series[1].itemStyle, { opacity: 0.3 });

    const tf = frame(['p', 'v'], ['VARCHAR', 'INTEGER'], [['a/b', 1], ['a/c', 2]]);
    const t = def({ id: 't', type: 'tree', mapping: { path: 'p', value: 'v' } });
    state.set({ source: 't', field: 'p', predicate: { op: 'prefix', prefix: 'a/c', separator: '/' } });
    const root = opt(buildWidget(t, tf, highlightFor(t, state))).series[0].data[0];
    assert.equal(root.children[0].label, undefined);
    assert.equal(root.children[1].label.fontWeight, 'bold');
});

test('a filter keeps all choices of its own field but cascades on other fields', () => {
    const state = new LinkageState();
    state.toggle('table', 'region', 'East');
    state.toggle('table2', 'month', 2);
    const filter = def({ id: 'f', type: 'filter', mapping: { field: 'region' } });
    const view = applyLinkage(filter, SALES, state);
    assert.deepEqual(view.rows.map(r => r.region), ['East', 'North'], 'month=2 cascades, region=East does not');
});
