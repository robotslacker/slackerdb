package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.engine.RunReport;
import org.slackerdb.installer.internal.flow.PageFlow;

/**
 * 完成页：显示安装结果、需要手工执行的 root 脚本（没有权限时）、日志位置。只有“完成”按钮。
 *
 * <pre>
 * public class MyFinishPage extends FinishPage {
 *     public void init() {
 *         setSuccessMessage("安装完成。服务端口：${db.port}");   // ${变量} 在显示时替换
 *     }
 *     public void onFinish() { ... }   // 点“完成”时调用（终端模式下安装结束时调用）
 * }
 * </pre>
 */
public class FinishPage extends InstallerPage {

    private String successMessage = I18n.t("page.finish.success");
    private String failureMessage = I18n.t("page.finish.failure");

    public FinishPage() {
        enablePrev(false, false);
        enableNext(false, false);
        enableCancel(false, false);
        enableFinish(true, true);
    }

    @Override
    protected String defaultTitle() {
        return I18n.t("page.finish.title");
    }

    protected final void setSuccessMessage(String message) {
        this.successMessage = message;
    }

    protected final void setFailureMessage(String message) {
        this.failureMessage = message;
    }

    /** 安装是否全部成功。 */
    public final boolean isSucceeded() {
        PageFlow.InstallRun r = flow().install();
        return r != null && r.succeeded();
    }

    /** 安装结果（框架内部也用它显示详情）。 */
    public final RunReport getReport() {
        PageFlow.InstallRun r = flow().install();
        return r == null ? null : r.report();
    }

    @Override
    public void onEnter() {
        RunReport r = getReport();
        // 校验或检查没有通过：什么都没有执行，不能说“已撤销”
        boolean notStarted = r != null && r.exitCode() == RunReport.NOT_STARTED;
        setMessage(notStarted ? I18n.t("page.finish.notStarted") : expand(isSucceeded() ? successMessage : failureMessage));
    }

    private String expand(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\$\\{([A-Za-z0-9_.\\-]+)}").matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String v = getString(m.group(1));
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(v == null ? m.group() : v));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * 声明本次执行改变了部署（例如增删了节点），用户需要保存更新后的响应文件。在 {@link #onEnter()} 中先用
     * {@code set(...)} 更新变量，再调用本方法：终端模式会在原响应文件旁写出 {@code <原名>.new.yaml}
     * （敏感值不写明文）；Web 完成页的“下载响应文件”下载的就是更新后的内容。
     */
    protected final void setResponseFileChanged() {
        flow().markResponseChanged();
    }

    /** 本次执行是否声明了响应文件需要更新。 */
    public final boolean isResponseFileChanged() {
        return flow().isResponseChanged();
    }

    /** 点“完成”时调用。 */
    public void onFinish() {
    }
}
