package org.slackerdb.installer.demoapp;

import org.slackerdb.installer.framework.check.Checks;
import org.slackerdb.installer.framework.engine.Action;
import org.slackerdb.installer.framework.engine.ActionInfo;
import org.slackerdb.installer.framework.engine.Plan;
import org.slackerdb.installer.framework.engine.PlanContext;
import org.slackerdb.installer.framework.journal.WritePolicy;
import org.slackerdb.installer.framework.response.ValidationErrors;
import org.slackerdb.installer.framework.service.ServiceSpec;
import org.slackerdb.installer.framework.step.Steps;
import org.slackerdb.installer.framework.target.PathKind;
import org.slackerdb.installer.framework.target.TargetPaths;

import java.time.Duration;
import java.util.Map;

/** demo 的安装动作。 */
public class DemoInstallAction implements Action<DemoSpec> {

    public static final String SERVICE = "demo-server";

    @Override
    public String name() {
        return "install";
    }

    @Override
    public ActionInfo info() {
        return new ActionInfo("安装 Demo", "部署", "安装 demo 服务并注册为系统服务", true);
    }

    @Override
    public Class<DemoSpec> specType() {
        return DemoSpec.class;
    }

    @Override
    public void validate(DemoSpec spec, ValidationErrors errors) {
        String data = spec.getDemo().getDataDir();
        if (!TargetPaths.isAbsolute(data)) {
            errors.add("demo.dataDir", "应为绝对路径");
        }
        if (spec.getDemo().getAdminPassword().length() < 6) {
            errors.add("demo.adminPassword", "至少 6 个字符");
        }
    }

    @Override
    public Plan plan(DemoSpec spec, PlanContext ctx) {
        DemoSpec.Demo demo = spec.getDemo();
        return Plan.builder()
                .check(Checks.installDir())
                .check(Checks.diskSpaceForPayload(1.5))
                .check(Checks.memory(8L << 30))
                .check(Checks.portFree(demo.getPort()))
                .step(Steps.ensureInstallDir())
                .step(Steps.deployPayload())
                .step(Steps.ensureDir(demo.getDataDir(), PathKind.DATA))
                .step(Steps.renderTemplate("demo/demo.conf.tmpl", "conf/demo.conf",
                        c -> Map.of("port", demo.getPort(), "dataDir", demo.getDataDir(),
                                "password", c.resolve(demo.getAdminPassword())), WritePolicy.OVERWRITE))
                .step(Steps.writeMarker())
                .step(Steps.registerService(SERVICE, c -> ServiceSpec.builder(SERVICE)
                        .description("Demo server")
                        .command(c.installPath("bin/demo"), "--conf", c.installPath("conf/demo.conf"))
                        .workDir(c.installDir())
                        .env("DEMO_HOME", c.installDir())
                        .build()))
                .step(Steps.startService(SERVICE))
                .step(Steps.waitTcp(demo.getPort(), Duration.ofSeconds(5), SERVICE))
                .build();
    }
}
