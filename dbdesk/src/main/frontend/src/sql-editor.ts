import { LitElement, html } from 'lit';
import { EditorView, basicSetup } from 'codemirror';
import { keymap } from '@codemirror/view';
import { Compartment, EditorState, Prec } from '@codemirror/state';
import { sql } from '@codemirror/lang-sql';

/**
 * CodeMirror 6 的最小 Vaadin 包装件（M0-V3）。
 *
 * 约定（与 Java 侧 `org.slackerdb.dbdesk.jsbridge.SqlEditor` 一一对应）：
 *  - 属性 `sql`      ：服务端 → 客户端，设置编辑器内容；
 *  - 属性 `readOnly` ：服务端 → 客户端，切换只读；
 *  - 事件 `run`      ：Ctrl/Cmd+Enter 触发，detail.value 是当前 SQL；
 *  - 事件 `change`   ：内容变化（300 ms 防抖），detail.value 是当前 SQL。
 *
 * 用 light DOM（createRenderRoot 返回 this）而不是 shadow DOM：Vaadin 的主题/Aura 样式能直接作用到
 * 编辑器上，Playwright 也能用普通选择器（`.cm-editor`）断言，不必穿 shadow 边界。
 */
class SqlEditorElement extends HTMLElement {

    private view: EditorView | null = null;
    private editableCompartment = new Compartment();
    private changeTimer: number | null = null;

    private sqlValue = '';
    private readOnlyValue = false;

    // Vaadin 会在元素升级前就 setProperty，所以属性必须用访问器声明（Lit 的 properties 不适用，这里不用 Lit）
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
        // 宿主必须自己撑住高度并裁掉溢出，否则 CodeMirror 会长到内容高度、
        // 把下面的兄弟节点压住（实测：编辑器 8 行时会盖住"编辑器状态"那一行）
        this.style.display = 'block';
        this.style.overflow = 'hidden';
        this.style.border = '1px solid #d5d9e0';
        this.style.borderRadius = '4px';

        const runKeymap = Prec.highest(keymap.of([{
            key: 'Ctrl-Enter',
            mac: 'Cmd-Enter',
            run: () => {
                this.fire('run');
                return true;
            }
        }]));

        this.view = new EditorView({
            doc: this.sqlValue,
            extensions: [
                basicSetup,
                sql(),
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
                    '.cm-scroller': { overflow: 'auto', fontFamily: 'Consolas, "Courier New", monospace' }
                })
            ],
            parent: this
        });
    }

    disconnectedCallback(): void {
        if (this.view) {
            this.view.destroy();
            this.view = null;
        }
    }

    /** 供 Java 侧排查/测试用：当前内容。 */
    getValue(): string {
        return this.sql;
    }

    private fire(name: string): void {
        this.dispatchEvent(new CustomEvent(name, {
            detail: { value: this.sql },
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
