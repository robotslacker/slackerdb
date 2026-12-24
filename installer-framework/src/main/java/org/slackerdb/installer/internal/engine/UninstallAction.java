package org.slackerdb.installer.internal.engine;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.response.ValidationErrors;
import org.slackerdb.installer.internal.step.Steps;
import org.slackerdb.installer.internal.target.TargetPaths;

/**
 * 卸载：停止并注销服务 → （可选）删除数据目录 → 删除程序目录。
 *
 * <p>只处理带 {@code .installed} 标记的目录；数据目录默认保留，{@code removeData} 为 true 时才删除。
 * 没有 root/管理员权限时，服务注销命令写入脚本，此时程序目录保留（服务可执行文件还在里面），
 * 执行脚本后再删除。</p>
 */
public final class UninstallAction implements Action<UninstallSpec> {

    @Override
    public String name() {
        return "uninstall";
    }

    @Override
    public ActionInfo info() {
        return new ActionInfo(I18n.t("uninstall.title"), I18n.t("uninstall.group"), I18n.t("uninstall.description"));
    }

    @Override
    public Class<UninstallSpec> specType() {
        return UninstallSpec.class;
    }

    @Override
    public void validate(UninstallSpec spec, ValidationErrors errors) {
        java.util.List<String> dirs = new java.util.ArrayList<>();
        spec.getDeployment().targetNodes().forEach(n -> dirs.add(spec.getDeployment().installDirOf(n)));
        if (dirs.stream().anyMatch(d -> d == null || d.isBlank())) {
            errors.add("deployment.installDir", I18n.t("uninstall.noDir"),
                    org.slackerdb.installer.internal.response.FieldError.Kind.MISSING);
        } else if (dirs.stream().anyMatch(TargetPaths::isRoot)) {
            errors.add("deployment.installDir", I18n.t("check.installDir.root"),
                    org.slackerdb.installer.internal.response.FieldError.Kind.FORMAT);
        }
    }

    @Override
    public Plan plan(UninstallSpec spec, PlanContext ctx) {
        return Plan.builder()
                .step(Steps.uninstallServices())
                .step(Steps.removeData(spec.isRemoveData()))
                .step(Steps.deleteInstallDir(spec.isRemoveData()))
                .build();
    }
}
