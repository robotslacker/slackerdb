package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.model.SiloSettings;
import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.Result;

/** Web 控制台 dbdesk（每个节点一个）。 */
public class ConsolePage extends FormPage {

    @Override
    public void init() {
        setTitle(msg("page.console.title"));
        setMessage(msg("page.console.message"));
        addPortField(Keys.CONSOLE_PORT, msg("page.console.port")).defaultValue(8080);
        addTextField(Keys.CONSOLE_JVM, msg("page.console.jvm")).defaultValue("-Xms1g -Xmx1g").optional()
                .help(msg("page.jvm.help"));
    }

    @Override
    public boolean isVisible() {
        return OperationPage.op(this::getString).installsProgram() && getList(Keys.COMPONENTS).contains("dbdesk");
    }

    @Override
    public Result validate() {
        SiloSettings silo = isCluster() ? SiloSettings.fromVars(this::getString, this::getNodeDirs) : null;
        Integer port = getInt(Keys.CONSOLE_PORT);
        if (silo != null && port != null && (port == silo.port() || port == silo.consolePort())) {
            return Result.error(Keys.CONSOLE_PORT, msg("page.console.siloPort", port));
        }
        return DbServerPage.checkJvm(this, Keys.CONSOLE_JVM, getString(Keys.CONSOLE_JVM));
    }
}
