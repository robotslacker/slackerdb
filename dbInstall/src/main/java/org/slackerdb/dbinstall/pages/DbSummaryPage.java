package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.installer.SummaryPage;
import org.slackerdb.installer.Variables;

/** 摘要页：会注册数据库或控制台服务的操作可以选择安装后是否立即启动。silo 总是启动，后面的步骤要用。 */
public class DbSummaryPage extends SummaryPage {

    @Override
    public void init() {
        addStartOption(DbSummaryPage::startsServices);
    }

    static boolean startsServices(Variables v) {
        Operation op = DatabasePage.op(v);
        return op == Operation.ADD_NODES || DatabasePage.creates(v)
                || (op == Operation.INSTALL && v.getList(Keys.COMPONENTS).contains("dbdesk"));
    }
}
