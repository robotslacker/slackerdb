import { normalize, DEFAULT_MAX_ROWS } from './data';
import type { Frame, Source } from './types';

export type FetchLike = (url: string, init: { method: string; headers?: Record<string, string>; body?: string; credentials?: 'same-origin' }) =>
    Promise<{ ok: boolean; status: number; json(): Promise<unknown> }>;

/**
 * 取数：组件只声明 source，DataStore 负责拼地址、发请求、归一化。
 *
 * 同一时刻多个组件引用**同一服务 + 同一参数**时只发一次请求（按键合并进行中的请求）；
 * 请求结束即释放，不做跨刷新周期的缓存（缓存由 dbserver 的 snapshotLimit 负责）。
 */
export class DataStore {
    private readonly inFlight = new Map<string, Promise<Frame>>();
    private base: string;
    private readonly fetcher: FetchLike;
    private readonly baseUri: string;
    /** 实际发出的请求数（测试与统计用）。 */
    requests = 0;

    constructor(base: string, fetcher: FetchLike, baseUri: string) {
        this.base = base;
        this.fetcher = fetcher;
        this.baseUri = baseUri;
    }

    setBase(base: string): void {
        this.base = base;
    }

    /** 请求键：方法 + 前缀 + 版本/服务 + 排好序的参数。 */
    static key(base: string, source: Source): string {
        const params = Object.entries(source.params ?? {})
            .sort(([a], [b]) => (a < b ? -1 : a > b ? 1 : 0))
            .map(([k, v]) => `${k}=${String(v)}`)
            .join('&');
        return `${(source.method ?? 'GET').toUpperCase()} ${base}/${source.version}/${source.service}?${params}`;
    }

    url(source: Source): string {
        const method = (source.method ?? 'GET').toUpperCase();
        const path = `${this.base.replace(/\/+$/, '')}/${encodeURIComponent(source.version)}/${encodeURIComponent(source.service)}`;
        const query = method === 'GET'
            ? new URLSearchParams(Object.entries(source.params ?? {}).map(([k, v]) => [k, String(v)])).toString()
            : '';
        return new URL(path + (query ? `?${query}` : ''), this.baseUri).toString();
    }

    /** 取数。maxRows 只影响归一化后的截断，不影响合并（同键的请求共享同一份原始结果）。 */
    load(source: Source, maxRows: number = DEFAULT_MAX_ROWS): Promise<Frame> {
        const key = DataStore.key(this.base, source);
        let pending = this.inFlight.get(key);
        if (!pending) {
            pending = this.fetchRaw(source).finally(() => this.inFlight.delete(key));
            this.inFlight.set(key, pending);
        }
        return pending.then(frame => truncate(frame, maxRows));
    }

    private async fetchRaw(source: Source): Promise<Frame> {
        this.requests++;
        const method = (source.method ?? 'GET').toUpperCase();
        const init = method === 'POST'
            ? { method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(source.params ?? {}), credentials: 'same-origin' as const }
            : { method, credentials: 'same-origin' as const };
        const response = await this.fetcher(this.url(source), init);
        let payload: unknown;
        try {
            payload = await response.json();
        } catch {
            payload = { retCode: -1, retMsg: `HTTP ${response.status}` };
        }
        // 先不截断：同键的组件可能各自设置不同的 maxRows
        return normalize(payload, 0, response.status);
    }
}

export function truncate(frame: Frame, maxRows: number): Frame {
    if (maxRows <= 0 || frame.rows.length <= maxRows) {
        return frame;
    }
    return { ...frame, rows: frame.rows.slice(0, maxRows), truncated: true };
}
