import { test } from 'node:test';
import assert from 'node:assert/strict';
import { DataStore } from '../../main/frontend/src/desk/data-store';
import type { FetchLike } from '../../main/frontend/src/desk/data-store';

function fakeFetch(calls: Array<{ url: string; init: unknown }>, delayMs = 10): FetchLike {
    return (url, init) => {
        calls.push({ url, init });
        return new Promise(resolve => setTimeout(() => resolve({
            ok: true, status: 200,
            json: async () => ({ retCode: 0, data: { columnNames: ['a'], columnTypes: ['INTEGER'], dataset: [[1], [2], [3]] } })
        }), delayMs));
    };
}

test('concurrent requests for the same service and params are merged', async () => {
    const calls: Array<{ url: string; init: unknown }> = [];
    const store = new DataStore('desk/data/d1', fakeFetch(calls), 'http://h/app/');
    const [a, b, c] = await Promise.all([
        store.load({ service: 's', version: '1.0', params: { y: 1, x: 2 } }),
        store.load({ service: 's', version: '1.0', params: { x: 2, y: 1 } }, 2),
        store.load({ service: 's', version: '1.0', params: { x: 3 } })
    ]);
    assert.equal(calls.length, 2);
    assert.equal(a.rows.length, 3);
    assert.equal(b.rows.length, 2, 'per-widget maxRows applies after merging');
    assert.equal(b.truncated, true);
    assert.equal(c.rows.length, 3);
    assert.equal(calls[0].url, 'http://h/app/desk/data/d1/1.0/s?y=1&x=2');
});

test('a finished request is not reused', async () => {
    const calls: Array<{ url: string; init: unknown }> = [];
    const store = new DataStore('desk/data/d1', fakeFetch(calls, 1), 'http://h/');
    await store.load({ service: 's', version: '1.0' });
    await store.load({ service: 's', version: '1.0' });
    assert.equal(calls.length, 2);
});

test('POST sends params as JSON body', async () => {
    const calls: Array<{ url: string; init: unknown }> = [];
    const store = new DataStore('desk/data/d1', fakeFetch(calls, 1), 'http://h/');
    await store.load({ service: 'p', version: '2', method: 'POST', params: { n: 5 } });
    assert.equal(calls[0].url, 'http://h/desk/data/d1/2/p');
    assert.deepEqual(calls[0].init, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: '{"n":5}', credentials: 'same-origin' });
});

test('errors propagate with the server message', async () => {
    const store = new DataStore('desk/data/d1', async () => ({ ok: false, status: 404, json: async () => ({ retCode: 404, retMsg: 'API not found' }) }), 'http://h/');
    await assert.rejects(store.load({ service: 'x', version: '1' }), /API not found/);
});
