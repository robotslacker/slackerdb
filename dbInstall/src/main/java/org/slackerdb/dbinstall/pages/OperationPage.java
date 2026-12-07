package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.installer.Field;
import org.slackerdb.installer.FormPage;

/**
 * 选择本次要做的事（D2：一个响应文件只做一件事）。管理类操作需要用当初安装时的响应文件，
 * 部署设置（模式、节点、目录、组件、共享存储）保持不变，只改 operation 和对应的段。
 */
public class OperationPage extends FormPage {

    @Override
    public void init() {
        setTitle(msg("page.operation.title"));
        setMessage(msg("page.operation.message"));
        Field f = addChoice(Keys.OPERATION, msg("page.operation.field")).defaultValue(Operation.INSTALL.value())
                .help(msg("page.operation.help"));
        for (Operation o : Operation.values()) {
            f.choice(o.value(), msg("operation." + o.value()));
        }
    }

    static Operation op(java.util.function.Function<String, String> v) {
        return Operation.of(v.apply(Keys.OPERATION));
    }
}
