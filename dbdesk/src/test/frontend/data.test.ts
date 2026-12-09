import { test } from 'node:test';
import assert from 'node:assert/strict';
import { aggregateValues, ApiError, distinct, groupBy, kindOf, normalize, toNumber } from '../../main/frontend/src/desk/data';
import { SALES } from './fixtures';

test('normalize turns columnar API data into row objects', () => {
    assert.deepEqual(SALES.columns, ['region', 'month', 'amount']);
    assert.deepEqual(SALES.kinds, ['string', 'number', 'number']);
    assert.deepEqual(SALES.rows[0], { region: 'East', month: 1, amount: 10 });
    assert.equal(SALES.truncated, false);
});

test('normalize truncates and keeps the total', () => {
    const f = normalize({ retCode: 0, data: { columnNames: ['i'], columnTypes: ['INTEGER'], dataset: [[1], [2], [3]] } }, 2);
    assert.equal(f.rows.length, 2);
    assert.equal(f.totalRows, 3);
    assert.equal(f.truncated, true);
});

test('normalize converts numeric strings in numeric columns only', () => {
    const f = normalize({ retCode: 0, data: { columnNames: ['d', 's'], columnTypes: ['DECIMAL(18,2)', 'VARCHAR'], dataset: [['1.50', '007'], [null, null]] } });
    assert.equal(f.rows[0].d, 1.5);
    assert.equal(f.rows[0].s, '007');
    assert.equal(f.rows[1].d, null);
});

test('normalize throws ApiError with retMsg', () => {
    assert.throws(() => normalize({ retCode: 404, retMsg: 'API not found' }, 0, 404),
        (e: unknown) => e instanceof ApiError && e.message === 'API not found' && e.status === 404);
    assert.throws(() => normalize(null, 0, 502), /HTTP 502/);
});

test('kindOf maps DuckDB type names', () => {
    assert.equal(kindOf('DECIMAL(18,3)'), 'number');
    assert.equal(kindOf('HUGEINT'), 'number');
    assert.equal(kindOf('TIMESTAMP WITH TIME ZONE'), 'time');
    assert.equal(kindOf('DATE'), 'time');
    assert.equal(kindOf('BOOLEAN'), 'boolean');
    assert.equal(kindOf('VARCHAR'), 'string');
    assert.equal(kindOf('INTEGER[]'), 'other');
});

test('toNumber', () => {
    assert.equal(toNumber('12.5'), 12.5);
    assert.equal(toNumber(''), null);
    assert.equal(toNumber('abc'), null);
    assert.equal(toNumber(null), null);
    assert.equal(toNumber(Number.NaN), null);
});

test('aggregates ignore nulls', () => {
    assert.equal(aggregateValues([1, null, 3], 'sum'), 4);
    assert.equal(aggregateValues([1, null, 3], 'avg'), 2);
    assert.equal(aggregateValues([1, null, 3], 'count'), 2);
    assert.equal(aggregateValues([null, null], 'sum'), null);
    assert.equal(aggregateValues([4, 9], 'max'), 9);
    assert.equal(aggregateValues([4, 9], 'first'), 4);
});

test('groupBy keeps first-seen order', () => {
    const g = groupBy(SALES.rows, ['region'], ['amount'], 'sum');
    assert.deepEqual(g.map(x => [x.keys[0], x.values[0]]), [['East', 31], ['North', 12]]);
    assert.equal(groupBy(SALES.rows, ['region'], ['amount'], 'none').length, 5);
});

test('distinct', () => {
    assert.deepEqual(distinct(SALES.rows, 'region'), ['East', 'North']);
});
