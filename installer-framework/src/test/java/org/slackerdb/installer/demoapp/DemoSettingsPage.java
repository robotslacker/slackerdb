package org.slackerdb.installer.demoapp;

import com.vaadin.flow.component.Component;
import org.slackerdb.installer.framework.ui.PageContext;
import org.slackerdb.installer.framework.ui.PageForm;
import org.slackerdb.installer.framework.ui.WizardPage;

import java.util.List;

/** 产品自己的向导页：字段按响应文件路径绑定，校验由框架完成。 */
public class DemoSettingsPage extends WizardPage {

    @Override
    public String title() {
        return "服务设置";
    }

    @Override
    public List<String> paths() {
        return List.of("demo");
    }

    @Override
    public Component build(PageContext ctx) {
        PageForm form = ctx.form();
        form.port("demo.port", "服务端口");
        form.path("demo.dataDir", "数据目录");
        form.secret("demo.adminPassword", "管理员密码");
        return form.component();
    }
}
