import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/**
 * dbcli 的**构建期**版本信息生成器（不参与运行期，也不打进 jar）。
 *
 * <p>为什么需要它：版本串必须"细粒度"（发行版本 + 构建时刻 + 可选的 git 短提交与工作区脏标记），
 * 而 Maven 的资源过滤只能做无条件替换（没有"有 git 才追加 -hash、工作区脏才追加 -dirty"这种分支）。
 * 把这点逻辑放进一个只用 JDK API 的小程序，比往 POM 里塞一堆 shell/ant 脚本更可解释：
 * 它对 Windows / Linux 表现一致，依赖只有 JDK（`java <file>.java` 单文件源码模式，JDK 11+）。</p>
 *
 * <p><b>为什么不用 maven-antrun-plugin 跑 git</b>：本机本地仓库（{@code C:\work\repository}）里只有
 * antrun 插件本体，缺它的 {@code org.apache.ant:ant} 依赖，离线构建会直接失败 —— 而"能离线构建"是硬约束。
 * 本类改用 {@code org.codehaus.mojo:exec-maven-plugin}（本地仓库已有 3.6.3）调用 {@code java}，
 * 并且**自己用 ProcessBuilder 调 git**：git 缺失/失败时静默退回纯时间戳版本，不阻塞任何环境。</p>
 *
 * <p>用法（由 {@code dbcli/pom.xml} 的 {@code generate-build-info} 执行给出）：</p>
 * <pre>
 * java BuildInfoGenerator.java \
 *      version=0.2.1 \
 *      buildTimestamp=20261016.133245 \
 *      template=src/build-resources/version.properties.template \
 *      targetDirectory=target/generated-resources/org/slackerdb/dbcli \
 *      gitDirectory=. \
 *      outputName=version.properties
 * </pre>
 *
 * <p>生成的属性文件（键名与 {@code CliVersionProvider} 一一对应）：</p>
 * <ul>
 *   <li>{@code dbcli.name} —— 客户端名字（来自模板）；</li>
 *   <li>{@code dbcli.version} —— 细粒度版本串 {@code <project.version>+<yyyyMMdd.HHmmss>[-<shortCommit>][-dirty]}；</li>
 *   <li>{@code dbcli.build.timestamp} —— 构建时刻，格式 {@code yyyyMMdd.HHmmss}（运行期转成本地可读时间）。</li>
 * </ul>
 */
public final class BuildInfoGenerator {

    /**
     * 时间戳格式：版本串里紧凑（无分隔符），运行期再格式化成本地可读时间。
     *
     * <p><b>为什么不用 Maven 的 {@code maven.build.timestamp}</b>：在 Maven 3.9 + Windows(Asia/Shanghai)
     * 上实测它渲染出来的是 <b>UTC</b>（本地 23:38 构建时得到 {@code 15:38}），
     * 于是"版本串里的时刻"与"Build Time 行"都会比真实构建时间差一个时区 ——
     * 而这两个值是要印给使用者看"这个 jar 是什么时候构建的"，差 8 小时就是错的。
     * 因此构建时刻由本类在构建期取一次<b>本地时钟</b>（{@link ZonedDateTime#now()}），
     * 三种用途（版本串、属性文件、展示行）全部由这**一个时刻**派生，互相不会漂移。</p>
     */
    private static final DateTimeFormatter COMPACT = DateTimeFormatter.ofPattern("yyyyMMdd.HHmmss");

    /** 运行期展示用的本地时间格式（与 {@code BuildInfo} 的 "Build Time" 行一致）。 */
    private static final DateTimeFormatter READABLE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 读不到信息时的占位值：**绝不能**是 {@code ${...}} 这类未替换的占位符（那会漏进用户看到的输出）。 */
    private static final String UNKNOWN = "unknown";

    private BuildInfoGenerator() {
    }

    public static void main(String[] args) {
        try {
            generate(parseArguments(args));
        } catch (Exception failed) {
            // 构建期工具：出错必须让构建失败（否则生成物会悄悄退化成"没有版本信息"）
            System.err.println("[dbcli build] cannot generate version.properties: " + failed);
            failed.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void generate(Config config) throws IOException {
        String version = config.version == null || config.version.contains("${")
                ? UNKNOWN : config.version;

        // 构建时刻：本类自己取一次本地时钟（理由见 COMPACT 的注释），后面的版本串/属性/日志都用它
        ZonedDateTime buildTime = ZonedDateTime.now();
        String timestamp = COMPACT.format(buildTime);

        // git 信息是"锦上添花"：拿不到就退化成纯时间戳版本，不影响构建
        String commit = null;
        boolean dirty = false;
        try {
            commit = git(config.gitDirectory, "rev-parse", "--short", "HEAD");
            // 只看**已跟踪文件**的改动：构建产物（target/）与本地未跟踪文件不参与进版本串
            // （否则"刚构建过"就会让下一次构建变成 -dirty，版本串自指、不可复现）
            dirty = git(config.gitDirectory, "status", "--porcelain",
                    "--untracked-files=no", "--", ".") != null;
        } catch (Exception noGit) {
            // 没有 git / 不在仓库里 / 不是 git 工作区：静默退化成纯时间戳
            commit = null;
            dirty = false;
        }

        StringBuilder fineVersion = new StringBuilder();
        fineVersion.append(version).append('+').append(timestamp);
        if (commit != null && !commit.isBlank()) {
            fineVersion.append('-').append(commit);
            if (dirty) {
                fineVersion.append("-dirty");
            }
        }

        Properties template = readTemplate(config.template);
        Properties buildInfo = new Properties();
        buildInfo.setProperty("dbcli.name", template.getProperty("dbcli.name"));
        buildInfo.setProperty("dbcli.version", fineVersion.toString());
        buildInfo.setProperty("dbcli.build.timestamp", timestamp);

        Path outputDirectory = config.targetDirectory.toAbsolutePath().normalize();
        Files.createDirectories(outputDirectory);
        Path outputFile = outputDirectory.resolve(config.outputName);
        try (var writer = Files.newBufferedWriter(outputFile, StandardCharsets.UTF_8)) {
            writer.write("# dbcli 构建信息 —— 由 dbcli/build-tools/BuildInfoGenerator.java 在构建期生成，请勿手工编辑。");
            writer.newLine();
            writer.write("# 细粒度版本 = project.version + 构建时刻，可选追加 git 短提交与 -dirty 标记；"
                    + "时间戳在运行期按本地时区展示。");
            writer.newLine();
            buildInfo.store(writer, null);
        }

        // 构建日志里回显一行，便于"这次构建到底是哪个版本"一眼可查
        System.out.println("[dbcli build] " + outputFile + " -> dbcli.version=" + fineVersion
                + ", build time=" + READABLE.format(buildTime));
    }

    /** 模板只提供**名字**这类不随时间变化的键；版本/时间戳一律由本类计算后覆盖。 */
    private static Properties readTemplate(Path template) throws IOException {
        if (template == null || !Files.isRegularFile(template)) {
            throw new IOException("version template not found: " + template);
        }
        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(template, StandardCharsets.UTF_8)) {
            properties.load(reader);
        }
        if (properties.getProperty("dbcli.name") == null) {
            throw new IOException("template must define dbcli.name: " + template);
        }
        return properties;
    }

    /**
     * 跑一条 git 子命令，返回<b>去掉首尾空白</b>的输出；没有输出（例如工作区干净时的 status）返回 null。
     *
     * <p>用 {@code ProcessBuilder} 而不是 shell：Windows 与 Linux 表现一致，也不需要引号转义。</p>
     */
    private static String git(Path directory, String... arguments) throws IOException, InterruptedException {
        String[] command = new String[arguments.length + 1];
        command[0] = "git";
        System.arraycopy(arguments, 0, command, 1, arguments.length);

        ProcessBuilder builder = new ProcessBuilder(command);
        if (directory != null) {
            builder.directory(directory.toFile());
        }
        builder.redirectErrorStream(false);
        Process process = builder.start();
        String output;
        try (var stdout = process.getInputStream()) {
            output = new String(stdout.readAllBytes(), StandardCharsets.UTF_8);
        }
        try (var stderr = process.getErrorStream()) {
            stderr.readAllBytes();
        }
        // git 卡住时不该把构建挂死：这里只等待一个明确的窗口，超时按"没有 git"处理
        if (!process.waitFor(Duration.ofSeconds(20).toMillis(), TimeUnit.MILLISECONDS)) {
            process.destroyForcibly();
            return null;
        }
        if (process.exitValue() != 0) {
            return null;
        }
        String trimmed = output.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static Config parseArguments(String[] args) throws IOException {
        Config config = new Config();
        for (String argument : args) {
            int separator = argument.indexOf('=');
            if (separator <= 0) {
                throw new IOException("expected key=value argument, got: " + argument);
            }
            String key = argument.substring(0, separator);
            String value = argument.substring(separator + 1);
            switch (key) {
                case "version" -> config.version = value;
                case "template" -> config.template = Path.of(value);
                case "targetDirectory" -> config.targetDirectory = Path.of(value);
                case "gitDirectory" -> config.gitDirectory = Path.of(value);
                case "outputName" -> config.outputName = value;
                default -> throw new IOException("unknown argument: " + key);
            }
        }
        if (config.template == null || config.targetDirectory == null) {
            throw new IOException("template= and targetDirectory= are required");
        }
        return config;
    }

    private static final class Config {
        String version;
        Path template;
        Path targetDirectory;
        Path gitDirectory;
        String outputName = "version.properties";
    }
}
