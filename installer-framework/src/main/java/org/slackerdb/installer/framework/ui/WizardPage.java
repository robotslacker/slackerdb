package org.slackerdb.installer.framework.ui;

import com.vaadin.flow.component.Component;
import org.slackerdb.installer.framework.response.ValidationErrors;

import java.util.List;

/**
 * 向导中的一页（F-WEB-04）。页面直接编辑 {@code ctx.spec()}：用 {@link PageForm} 时字段按路径自动绑定。
 *
 * <p>点“下一步”时框架先对本页负责的路径（{@link #paths()}）做格式与必填校验，再调用 {@link #validate}；
 * 有错误就停在本页并标出字段。</p>
 */
public abstract class WizardPage {

    public abstract String title();

    /** 本页负责的响应文件路径（前缀），如 {@code deployment.installDir}、{@code demo}。 */
    public List<String> paths() {
        return List.of();
    }

    /** 构造本页内容；每次进入本页都会重新调用。 */
    public abstract Component build(PageContext ctx);

    /** 本页额外的校验（如“测试连接是否已通过”）。 */
    public void validate(PageContext ctx, ValidationErrors errors) {
    }

    /** 能否离开本页往下走（检查页用：检查未通过时不能下一步）。返回 null 表示可以，否则返回原因。 */
    public String blockNext(PageContext ctx) {
        return null;
    }

    /** “下一步”按钮的文字。 */
    public String nextLabel() {
        return "下一步";
    }

    public boolean owns(String path) {
        for (String p : paths()) {
            if (path.equals(p) || path.startsWith(p + ".") || path.startsWith(p + "[")) {
                return true;
            }
        }
        return false;
    }
}
