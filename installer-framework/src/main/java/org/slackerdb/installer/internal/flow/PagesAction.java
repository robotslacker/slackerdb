package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.ActionContext;
import org.slackerdb.installer.Field;
import org.slackerdb.installer.InstallAction;
import org.slackerdb.installer.InstallPage;
import org.slackerdb.installer.InstallerPage;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.ServiceAction;
import org.slackerdb.installer.ServiceOptionsPage;
import org.slackerdb.installer.SystemCheck;
import org.slackerdb.installer.SystemCheckPage;
import org.slackerdb.installer.internal.check.Check;
import org.slackerdb.installer.internal.check.CheckContext;
import org.slackerdb.installer.internal.check.CheckResult;
import org.slackerdb.installer.internal.check.Checks;
import org.slackerdb.installer.internal.check.Severity;
import org.slackerdb.installer.internal.engine.Action;
import org.slackerdb.installer.internal.engine.ActionInfo;
import org.slackerdb.installer.internal.engine.Plan;
import org.slackerdb.installer.internal.engine.PlanContext;
import org.slackerdb.installer.internal.step.Step;
import org.slackerdb.installer.internal.step.StepContext;
import org.slackerdb.installer.internal.step.StepException;
import org.slackerdb.installer.internal.step.Steps;
import org.slackerdb.installer.internal.target.PathKind;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 把页面上的声明换算成引擎的计划：
 * <ul>
 *   <li>检查：安装目录规则、数据目录可写、{@link SystemCheckPage} 上的检查；</li>
 *   <li>步骤：准备安装目录 → 创建数据目录（红线保护）→ {@link InstallPage} 上的动作 → 写安装标记。</li>
 * </ul>
 * <p>{@link InstallPage#isProgramInstall()} 为 false 时（管理类操作）：不准备安装目录、不写安装标记，
 * 安装目录检查换成 {@code dir.installed}（必须已有本产品的安装）。</p>
 */
public final class PagesAction implements Action<VarSpec> {

    private final PageFlow flow;

    PagesAction(PageFlow flow) {
        this.flow = flow;
    }

    @Override
    public String name() {
        return "install";
    }

    @Override
    public ActionInfo info() {
        return new ActionInfo(I18n.t("page.install.title"), I18n.t("flow.actionCategory"), I18n.t("flow.actionTitle", flow.product().displayName()));
    }

    @Override
    public Class<VarSpec> specType() {
        return VarSpec.class;
    }

    @Override
    public Plan plan(VarSpec spec, PlanContext ctx) {
        return flow.call(() -> {
            Plan.Builder b = Plan.builder();
            boolean programInstall = flow.isProgramInstall();
            b.check(programInstall ? Checks.installDir() : Checks.existingInstall());
            List<String> dataDirs = flow.dataDirectories();
            for (String d : dataDirs) {
                b.check(new DataDirCheck(flow, d));
            }
            SystemCheckPage checkPage = flow.page(SystemCheckPage.class);
            if (checkPage != null && flow.isVisible(checkPage)) {
                for (SystemCheck c : checkPage.getChecks()) {
                    b.check(new CheckAdapter(flow, c));
                }
            }
            if (programInstall) {
                b.step(Steps.ensureInstallDir());
            }
            for (String d : dataDirs) {
                b.step(new DataDirStep(flow, d));
            }
            InstallPage installPage = flow.page(InstallPage.class);
            List<InstallAction> enabledActions = new ArrayList<>();
            if (installPage != null) {
                for (InstallAction a : installPage.getActions()) {
                    boolean enabled;
                    try {
                        enabled = a.isEnabled();
                    } catch (RuntimeException e) {
                        throw new IllegalStateException(I18n.t("flow.isEnabledError", a.getId(), PageFlow.rootMessage(e)), e);
                    }
                    if (enabled) {
                        enabledActions.add(a);
                    }
                }
            }
            if (enabledActions.stream().anyMatch(a -> a instanceof ServiceAction) && registersServices()) {
                b.check(new ServiceManagerCheck(flow));
            }
            for (InstallAction a : enabledActions) {
                b.step(new ActionStep(flow, a));
            }
            if (programInstall) {
                b.step(Steps.writeMarker());
            }
            return b.build();
        });
    }

    private boolean registersServices() {
        return flow.page(ServiceOptionsPage.class) == null || !flow.isVisible(flow.page(ServiceOptionsPage.class))
                || flow.vars().getBool(ServiceOptionsPage.REGISTER);
    }

    /** 数据目录可写；只在用到这个目录的节点上检查（{@code Field.onlyOnNodes}）。 */
    private static final class DataDirCheck implements Check {
        private final PageFlow flow;
        private final String dir;
        private final Check delegate;

        DataDirCheck(PageFlow flow, String dir) {
            this.flow = flow;
            this.dir = dir;
            this.delegate = Checks.dirWritable(dir);
        }

        @Override
        public String id() {
            return delegate.id();
        }

        @Override
        public String description() {
            return delegate.description();
        }

        @Override
        public Severity severity() {
            return delegate.severity();
        }

        @Override
        public boolean appliesTo(CheckContext ctx) {
            return flow.dataDirectories(ctx.node()).contains(dir) && delegate.appliesTo(ctx);
        }

        @Override
        public CheckResult run(CheckContext ctx) {
            return delegate.run(ctx);
        }
    }

    /** 建数据目录；只在用到这个目录的节点上执行。 */
    private static final class DataDirStep extends Step {
        private final PageFlow flow;
        private final String dir;
        private final Step delegate;

        DataDirStep(PageFlow flow, String dir) {
            this.flow = flow;
            this.dir = dir;
            this.delegate = Steps.ensureDir(dir, PathKind.DATA);
        }

        @Override
        public String id() {
            return delegate.id();
        }

        @Override
        public String describe(PlanContext ctx) {
            return delegate.describe(ctx);
        }

        @Override
        public void execute(StepContext ctx) {
            if (flow.dataDirectories(ctx.node()).contains(dir)) {
                delegate.execute(ctx);
            }
        }
    }

    /** 有服务要注册时，先确认目标平台有服务托管方式（systemd / WinSW），避免装到一半才失败。 */
    static final class ServiceManagerCheck implements Check {
        private final PageFlow flow;

        ServiceManagerCheck(PageFlow flow) {
            this.flow = flow;
        }

        @Override
        public String id() {
            return "service.manager";
        }

        @Override
        public String description() {
            return I18n.t("check.serviceManager.title");
        }

        @Override
        public Severity severity() {
            return Severity.ERROR;
        }

        @Override
        public CheckResult run(CheckContext ctx) {
            return flow.runtime().serviceManagerFor(ctx.platform())
                    .map(m -> CheckResult.pass(I18n.t("check.serviceManager.ok")))
                    .orElseGet(() -> CheckResult.fail(I18n.t("step.noServiceManager", ctx.platform()),
                            I18n.t("check.serviceManager.hint")));
        }
    }

    /** 产品动作 → 引擎步骤。 */
    static final class ActionStep extends Step {
        private final PageFlow flow;
        private final InstallAction action;

        ActionStep(PageFlow flow, InstallAction action) {
            this.flow = flow;
            this.action = action;
        }

        @Override
        public String id() {
            return action.getId();
        }

        @Override
        public String describe(PlanContext ctx) {
            return flow.call(action::describe);
        }

        @Override
        public boolean waitsForAllNodes() {
            return action.isWaitForAllNodes();
        }

        @Override
        public void execute(StepContext ctx) {
            ActionContext ac = new ActionContext(flow, ctx);
            if (overridesRollback(action)) {
                ctx.journal().customUndo(flow.call(action::describe), () -> flow.run(() -> {
                    try {
                        action.rollback(ac);
                    } catch (Exception e) {
                        throw new StepException(PageFlow.rootMessage(e), e);
                    }
                }));
            }
            flow.run(() -> {
                try {
                    action.execute(ac);
                } catch (StepException e) {
                    throw e;
                } catch (Exception e) {
                    throw new StepException(PageFlow.rootMessage(e), e);
                }
            });
        }
    }

    static boolean overridesRollback(InstallAction a) {
        try {
            return a.getClass().getMethod("rollback", ActionContext.class).getDeclaringClass() != InstallAction.class;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    /** 产品检查 → 引擎检查。 */
    static final class CheckAdapter implements Check {
        private final PageFlow flow;
        private final SystemCheck check;

        CheckAdapter(PageFlow flow, SystemCheck check) {
            this.flow = flow;
            this.check = check;
        }

        @Override
        public String id() {
            return check.getId();
        }

        @Override
        public String description() {
            return check.getDescription();
        }

        @Override
        public Severity severity() {
            return check.isWarnOnly() ? Severity.WARN : Severity.ERROR;
        }

        @Override
        public CheckResult run(CheckContext ctx) {
            Result r = flow.call(() -> check.check(new HostImpl(ctx.target(), ctx::installDir)));
            if (r == null || r.isOk()) {
                return CheckResult.pass(r == null || r.message() == null ? I18n.t("check.passed") : r.message());
            }
            return CheckResult.fail(r.message(), check.getHint());
        }
    }
}
