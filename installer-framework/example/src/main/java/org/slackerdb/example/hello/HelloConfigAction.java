package org.slackerdb.example.hello;

import org.slackerdb.installer.RenderTemplateAction;

/** 用模板生成配置文件：模板里的 ${hello.greeting} 等会替换成用户填写的值。 */
public class HelloConfigAction extends RenderTemplateAction {

    @Override
    public void init() {
        setDisplayName(msg("hello.config.name"));
        setTemplate("templates/hello.conf.tmpl", "conf/hello.conf");
    }
}
