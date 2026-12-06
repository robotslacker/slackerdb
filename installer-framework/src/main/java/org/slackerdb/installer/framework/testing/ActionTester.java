package org.slackerdb.installer.framework.testing;

import org.slackerdb.installer.framework.InstallerApplication;
import org.slackerdb.installer.framework.InstallerRuntime;
import org.slackerdb.installer.framework.engine.RunOptions;
import org.slackerdb.installer.framework.engine.RunReport;
import org.slackerdb.installer.framework.response.LoadResult;
import org.slackerdb.installer.framework.target.Platform;
import org.slackerdb.installer.framework.target.Privilege;
import org.slackerdb.installer.framework.target.TargetConnector;
import org.slackerdb.installer.framework.target.TargetException;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 动作测试工具（F-TST-02）：用真实的引擎在临时目录里执行响应文件，不需要虚拟机或 root。
 *
 * <pre>
 * ActionTester t = ActionTester.of(new DemoInstaller(), tmp).packageHome(home);
 * TestRun run = t.run("""
 *     apiVersion: demo/v1
 *     action: install
 *     deployment:
 *       mode: local
 *       installDir: ${root}/demo
 *     ...""");
 * assertEquals(0, run.exitCode());
 * assertTrue(run.exists("demo/conf/demo.conf"));
 * </pre>
 *
 * <p>响应文件中的 {@code ${root}} 会替换成临时目录。所有节点都是 {@link TempDirTarget}，
 * 默认假装成 linux-x64 且有 root 权限（特权命令只记录）。集群测试中各节点共用同一个临时目录、按顺序执行。</p>
 */
public final class ActionTester {

    private final InstallerApplication app;
    private final Path root;
    private Path packageHome;
    private final Map<String, String> env = new HashMap<>();
    private Platform platform = Platform.LINUX_X64;
    private Privilege privilege = Privilege.ROOT;
    private final Map<String, TempDirTarget> targets = new LinkedHashMap<>();
    private final Set<String> unreachable = new HashSet<>();
    private InstallerRuntime runtime;

    private ActionTester(InstallerApplication app, Path root) {
        this.app = app;
        this.root = root.toAbsolutePath();
    }

    public static ActionTester of(InstallerApplication app, Path tempDir) {
        return new ActionTester(app, tempDir);
    }

    public ActionTester packageHome(Path home) {
        this.packageHome = home;
        runtime = null;
        return this;
    }

    public ActionTester env(String name, String value) {
        env.put(name, value);
        return this;
    }

    /** 节点的平台（默认 linux-x64）。 */
    public ActionTester platform(Platform p) {
        this.platform = p;
        targets.clear();
        return this;
    }

    /** 节点的权限（默认 ROOT；设为 USER 可以测试“写入 root 脚本”的路径）。 */
    public ActionTester privilege(Privilege p) {
        this.privilege = p;
        targets.clear();
        return this;
    }

    /** 让某个节点连接失败。 */
    public ActionTester unreachable(String node) {
        unreachable.add(node);
        return this;
    }

    /** 某个节点的目标机（可以修改 {@code fakeProbe()} 来模拟环境问题）。 */
    public synchronized TempDirTarget target(String node) {
        return targets.computeIfAbsent(node, n -> new TempDirTarget(n, platform, privilege));
    }

    public Path root() {
        return root;
    }

    public synchronized InstallerRuntime runtime() {
        if (runtime == null) {
            runtime = InstallerRuntime.builder(app)
                    .packageHome(packageHome)
                    .logsDir(root.resolve(".installer-logs"))
                    .env(env::get)
                    .connector(connector())
                    .build();
        }
        return runtime;
    }

    private TargetConnector connector() {
        return (node, deployment) -> {
            if (unreachable.contains(node)) {
                throw new TargetException(node + "：连接被拒绝（测试模拟）");
            }
            return target(node);
        };
    }

    public String expand(String yaml) {
        return yaml.replace("${root}", root.toString());
    }

    public LoadResult load(String yaml) {
        return runtime().loader().load(expand(yaml));
    }

    public TestRun run(String yaml) {
        return execute(yaml, RunOptions.builder().build());
    }

    public TestRun dryRun(String yaml) {
        return execute(yaml, RunOptions.builder().dryRun(true).build());
    }

    /** 在 id 为 {@code stepId} 的步骤（可写 {@code 节点:步骤id}）处注入故障，用来验证回滚。 */
    public TestRun runFailingAt(String yaml, String stepId) {
        return execute(yaml, RunOptions.builder().failAt(stepId).build());
    }

    public TestRun execute(String yaml, RunOptions options) {
        LoadResult loaded = load(yaml);
        if (!loaded.canRunHeadless()) {
            throw new AssertionError("响应文件不能在终端执行：\n" + loaded.problems().render("  "));
        }
        if (loaded.spec().getDeployment().getOptions() != null) {
            loaded.spec().getDeployment().getOptions().setParallelism(1);
        }
        RunReport report = runtime().engine().run(loaded.action(), loaded.spec(), options);
        return new TestRun(this, report);
    }

    /** 临时目录下的文件内容。 */
    public String read(String relative) {
        try {
            return Files.readString(root.resolve(relative));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public boolean exists(String relative) {
        return Files.exists(root.resolve(relative));
    }
}
