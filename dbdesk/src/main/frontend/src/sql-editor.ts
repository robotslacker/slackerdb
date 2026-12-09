import { EditorView, basicSetup } from 'codemirror';
import { keymap, tooltips } from '@codemirror/view';
import { Compartment, EditorState, Prec } from '@codemirror/state';
import { sql, keywordCompletionSource, StandardSQL } from '@codemirror/lang-sql';
import { autocompletion, CompletionContext, CompletionResult } from '@codemirror/autocomplete';
import { AssistResponse, fitFormatted, formatRange, shouldComplete, toResult } from './desk/sql-assist';

/**
 * CodeMirror 6 的最小 Vaadin 包装件（M0-V3）。
 *
 * 约定（与 Java 侧 `org.slackerdb.dbdesk.jsbridge.SqlEditor` 一一对应）：
 *  - 属性 `sql`      ：服务端 → 客户端，设置编辑器内容；
 *  - 属性 `readOnly` ：服务端 → 客户端，切换只读；
 *  - 事件 `run`      ：Ctrl/Cmd+Enter 触发，detail.value 是当前 SQL；
 *  - 事件 `change`   ：内容变化（300 ms 防抖），detail.value 是当前 SQL。
 *  - 属性 `assistKey`：D7，非空时补全走 `POST desk/sql/complete`（服务端合并 sql_auto_complete 与目录），
 *                      为空时退回 lang-sql 的关键字补全；
 *  - 属性 `assistLang`：格式化失败文案的语言；
 *  - 方法 `formatSql()`（Shift+Alt+F）：格式化选中的行或全文，完成后发 `format-done`
 *                      （detail.ok、detail.message）。
 *
 * **为什么用 shadow DOM**：CodeMirror 用"构造式样式表"注入基础样式（document.adoptedStyleSheets），
 * 而 Vaadin 的主题（`@StyleSheet(Aura.STYLESHEET)`）也往同一个数组里塞自己的样式表 —— 实测两者
 * 互相覆盖，结果是编辑器**完全没有布局**（gutters 撑满整行、正文被裁到可视区外）。
 * 把编辑器放进自己的 shadow root，并把 `root: this.shadowRoot` 交给 EditorView，
 * 它的样式就落在 shadow root 的 adoptedStyleSheets 上，与页面的主题互不干扰。
 *
 * 内容仍可被测试读取：Playwright 的选择器会自动穿透 open shadow root（`.cm-editor` 等照常可用）。
 */
class SqlEditorElement extends HTMLElement {

    private view: EditorView | null = null;
    private editableCompartment = new Compartment();
    private changeTimer: number | null = null;
    private resizeObserver: ResizeObserver | null = null;

    private sqlValue = '';
    private readOnlyValue = false;

    /** 补全/格式化接口用的连接 key（服务端登记）。 */
    assistKey = '';
    assistLang = '';

    // Vaadin 会在元素升级前就 setProperty，所以属性必须用访问器声明（不用 Lit）
    get sql(): string {
        return this.view ? this.view.state.doc.toString() : this.sqlValue;
    }

    set sql(value: string) {
        this.sqlValue = value ?? '';
        if (this.view && this.sqlValue !== this.view.state.doc.toString()) {
            this.view.dispatch({
                changes: { from: 0, to: this.view.state.doc.length, insert: this.sqlValue },
                selection: { anchor: 0 }
            });
        }
    }

    get readOnly(): boolean {
        return this.readOnlyValue;
    }

    set readOnly(value: boolean) {
        this.readOnlyValue = !!value;
        if (this.view) {
            this.view.dispatch({
                effects: this.editableCompartment.reconfigure([
                    EditorState.readOnly.of(this.readOnlyValue),
                    EditorView.editable.of(!this.readOnlyValue)
                ])
            });
        }
    }

    connectedCallback(): void {
        if (this.view) {
            return;
        }
        this.classList.add('sql-editor-host');
        // 宿主自己撑住高度；高度由 syncHeight() 显式同步给编辑器。
        // 不裁溢出：补全候选框要能伸到编辑器下沿之外（见下面 tooltips 的说明）
        this.style.display = 'block';
        this.style.overflow = 'visible';
        this.style.border = '1px solid #d5d9e0';
        this.style.borderRadius = '4px';

        const root = this.shadowRoot ?? this.attachShadow({ mode: 'open' });
        root.innerHTML = '<div class="editor-host" style="height:100%;min-height:80px;"></div>';
        const host = root.querySelector('.editor-host') as HTMLElement;

        const runKeymap = Prec.highest(keymap.of([{
            key: 'Ctrl-Enter',
            mac: 'Cmd-Enter',
            run: () => {
                const selection = this.view?.state.selection.main;
                const selected = selection && !selection.empty
                    ? this.view!.state.sliceDoc(selection.from, selection.to)
                    : '';
                this.fire('run', selected);
                return true;
            }
        }, {
            key: 'Shift-Alt-f',
            run: () => {
                void this.formatSql();
                return true;
            }
        }]));

        this.view = new EditorView({
            doc: this.sqlValue,
            root,
            extensions: [
                basicSetup,
                sql(),
                // 候选框用 absolute 定位（相对 .cm-editor）：默认的 fixed 会被祖先 vaadin-tabsheet-scroller 的
                // `contain: paint` 当成包含块，候选框整体偏移到编辑器右下方（实测偏 447/218 px）
                tooltips({ position: 'absolute' }),
                autocompletion({
                    override: [
                        context => this.complete(context),
                    ],
                    activateOnTypingDelay: 150
                }),
                runKeymap,
                this.editableCompartment.of([
                    EditorState.readOnly.of(this.readOnlyValue),
                    EditorView.editable.of(!this.readOnlyValue)
                ]),
                EditorView.updateListener.of(update => {
                    if (update.docChanged) {
                        this.sqlValue = update.state.doc.toString();
                        this.fireDebouncedChange();
                    }
                }),
                EditorView.theme({
                    '&': { height: '100%', fontSize: '13px' },
                    // 宿主不再裁溢出后，CodeMirror 默认的虚线焦点框会露出来；边框已由宿主画
                    '&.cm-focused': { outline: 'none' },
                    '.cm-scroller': { overflow: 'auto', fontFamily: 'Consolas, "Courier New", monospace' }
                })
            ],
            parent: host
        });

        this.syncHeight();
        if (typeof ResizeObserver !== 'undefined') {
            this.resizeObserver = new ResizeObserver(() => this.syncHeight());
            this.resizeObserver.observe(this);
        }
    }

    disconnectedCallback(): void {
        this.resizeObserver?.disconnect();
        this.resizeObserver = null;
        if (this.view) {
            this.view.destroy();
            this.view = null;
        }
    }

    /** 供排查/测试用：当前内容。 */
    getValue(): string {
        return this.sql;
    }

    /** 补全：有 assistKey 走服务端，否则关键字。 */
    private async complete(context: CompletionContext): Promise<CompletionResult | null> {
        if (!this.assistKey) {
            return this.keywordSource(context);
        }
        const before = context.state.sliceDoc(Math.max(0, context.pos - 200), context.pos);
        if (!shouldComplete(before, context.explicit)) {
            return null;
        }
        const controller = new AbortController();
        context.addEventListener('abort', () => controller.abort());
        try {
            const response = await fetch(new URL('desk/sql/complete', document.baseURI), {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ key: this.assistKey, text: context.state.doc.toString(), cursor: context.pos }),
                signal: controller.signal
            });
            if (!response.ok) {
                return null;
            }
            const body = await response.json() as AssistResponse;
            this.lastCompletionSource = body.source;
            return toResult(body) as CompletionResult | null;
        } catch {
            return null;
        }
    }

    private readonly keywordSource = keywordCompletionSource(StandardSQL, true);

    /** 最近一次补全的来源（extension / catalog / error），供测试与排查。 */
    lastCompletionSource = '';

    /** 格式化选中的行（没有选区时全文）。 */
    async formatSql(): Promise<boolean> {
        const view = this.view;
        if (!view || this.readOnlyValue) {
            return false;
        }
        const doc = view.state.doc.toString();
        const selection = view.state.selection.main;
        const range = formatRange(doc, { from: selection.from, to: selection.to });
        const original = doc.slice(range.from, range.to);
        if (!original.trim()) {
            return false;
        }
        try {
            const response = await fetch(new URL('desk/sql/format', document.baseURI), {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ key: this.assistKey, text: original, lang: this.assistLang })
            });
            const body = await response.json() as { text?: string; error?: string };
            if (!response.ok || typeof body.text !== 'string') {
                this.fireFormatDone(false, body.error ?? String(response.status));
                return false;
            }
            // 用户在等待期间改了内容：放弃，避免覆盖新输入
            if (!this.view || this.view.state.doc.toString() !== doc) {
                this.fireFormatDone(false, '');
                return false;
            }
            const text = fitFormatted(original, body.text);
            this.view.dispatch({
                changes: { from: range.from, to: range.to, insert: text },
                selection: { anchor: range.from, head: range.from + text.length }
            });
            this.fireFormatDone(true, '');
            return true;
        } catch (e) {
            this.fireFormatDone(false, String(e));
            return false;
        }
    }

    private fireFormatDone(ok: boolean, message: string): void {
        this.dispatchEvent(new CustomEvent('format-done', {
            detail: { ok, message },
            bubbles: true,
            composed: true
        }));
    }

    private syncHeight(): void {
        if (!this.view) {
            return;
        }
        const target = Math.max(80, this.clientHeight);
        this.view.dom.style.height = target + 'px';
    }

    private fire(name: string, value: string = this.sql): void {
        // shadow DOM 里 dispatch 的事件要 composed 才能穿透到 Vaadin 的监听器
        this.dispatchEvent(new CustomEvent(name, {
            detail: { value },
            bubbles: true,
            composed: true
        }));
    }

    private fireDebouncedChange(): void {
        if (this.changeTimer !== null) {
            window.clearTimeout(this.changeTimer);
        }
        this.changeTimer = window.setTimeout(() => {
            this.changeTimer = null;
            this.fire('change');
        }, 300);
    }
}

customElements.define('sql-editor', SqlEditorElement);

export { SqlEditorElement };
