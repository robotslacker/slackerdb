/**
 * SQL 控制台补全/格式化的客户端规则（D7，纯函数，node:test 覆盖）。
 * 服务端接口见 `DeskSqlController`：候选的合并、排序、别名/schema 解析都在服务端做，这里只负责
 *  - 什么时候值得发请求（`shouldComplete`）；
 *  - 把服务端结果换成 CodeMirror 的 CompletionResult 形状（`toResult`）；
 *  - 格式化的范围：有选区格式化选区（整行扩展），没有就全文（`formatRange`）。
 */

export interface AssistOption {
    label: string;
    type: string;
    detail: string;
}

export interface AssistResponse {
    from: number;
    to: number;
    source: string;
    options: AssistOption[];
    error?: string;
}

export interface CompletionLike {
    from: number;
    to: number;
    options: { label: string; type: string; detail?: string; boost?: number }[];
    validFor?: RegExp;
}

/**
 * 手动（Ctrl+Space）总是请求；自动触发时只在"正在输入标识符"或刚敲了 `.` 时请求，
 * 空白处不打扰。
 */
export function shouldComplete(before: string, explicit: boolean): boolean {
    if (explicit) {
        return true;
    }
    return /[A-Za-z_\u0080-￿][\w$\u0080-￿]*$/.test(before) || /[\w"]\.$/.test(before);
}

/** 服务端结果 → CodeMirror 结果；保持服务端顺序（boost 递减），之后继续输入时由 CodeMirror 本地过滤。 */
export function toResult(response: AssistResponse | null | undefined): CompletionLike | null {
    if (!response || !Array.isArray(response.options) || response.options.length === 0) {
        return null;
    }
    const n = response.options.length;
    return {
        from: response.from,
        to: response.to,
        options: response.options.map((o, i) => ({
            label: o.label,
            type: o.type,
            detail: o.detail || undefined,
            boost: Math.min(99, n - i) - 50
        })),
        validFor: /^[\w$\u0080-￿]*$/
    };
}

export interface Range {
    from: number;
    to: number;
}

/**
 * 要格式化的范围：选区为空 → 全文；否则把选区扩到整行（选半行格式化会把前半截挤乱）。
 */
export function formatRange(doc: string, selection: Range): Range {
    if (selection.from === selection.to) {
        return { from: 0, to: doc.length };
    }
    const from = doc.lastIndexOf('\n', Math.max(0, selection.from - 1)) + 1;
    const nl = doc.indexOf('\n', selection.to === 0 ? 0 : selection.to - (doc[selection.to - 1] === '\n' ? 1 : 0));
    const to = nl < 0 ? doc.length : nl;
    return { from: selection.from === 0 ? 0 : from, to };
}

/**
 * 格式化结果放回原处：保留原范围末尾的换行习惯（全文格式化时以单个换行结尾，原文没有就不加）。
 */
export function fitFormatted(original: string, formatted: string): string {
    const body = formatted.replace(/\s+$/, '');
    const trailing = /\n\s*$/.test(original) ? '\n' : '';
    return body + trailing;
}
