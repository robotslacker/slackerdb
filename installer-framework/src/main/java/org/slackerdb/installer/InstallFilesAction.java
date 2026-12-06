package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.step.Steps;

/**
 * 复制程序文件：把安装包 payload（公共部分 + 当前平台部分）解压到安装目录，并按所选组件裁剪。
 * 重复安装时覆盖程序文件；从不触碰数据目录。
 *
 * <p>一般直接使用：{@code addAction(InstallFilesAction.class)}。</p>
 */
public class InstallFilesAction extends InstallAction {

    @Override
    public void init() {
        setId("InstallFiles");
        setDisplayName(I18n.t("action.installFiles.name"));
    }

    @Override
    public void execute(ActionContext ctx) {
        Steps.deployPayload().execute(ctx.step());
    }
}
