import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Properties;

/**
 * dbcli 的**构建期**版本信息生成器（不参与运行期，也不打进 jar）。
 *
 * <p>为什么需要它：构建时刻只有"这一次构建"才知道，而 Maven 的资源过滤只能做无条件替换。
 * 把这点逻辑放进一个只用 JDK API 的小程序，比往 POM 里塞一堆 shell/ant 脚本更可解释：
 * 它对 Windows / Linux 表现一致，依赖只有 JDK（`java <file>.java` 单文件源码模式，JDK 11+）。</p>
 *
 * <p><b>两个事实分开放</b>：{@code dbcli.version} 只有**项目版本号**（{@code <project.version>}，
 * 例如 {@code 0.2.1}），构建时刻单独放在 {@code dbcli.build.timestamp}。{@code --version} 因此
 * 第一行只回答"这是哪个发行版本"，第二行的 {@code Build Time} 才回答"哪一次构建"。版本串里
 * **不掺**构建时刻、**不掺** git 信息（早期版本追加过 {@code +<时刻>}、{@code -<短提交>}、
 * {@code -dirty}，结果同一个发行版本在不同工作区/不同时刻得到不同字符串，且"版本"与"构建"混为一谈）。</p>
 *
 * <p>用法（由 {@code dbcli/pom.xml} 的 {@code generate-build-info} 执行给出）：</p>
 * <pre>
 * java BuildInfoGenerator.java \
 *      version=0.2.1 \
 *      template=src/build-resources/version.properties.template \
 *      targetDirectory=target/generated-resources/org/slackerdb/dbcli \
 *      outputName=version.properties
 * </pre>
 *
 * <p>生成的属性文件（键名与 {@code CliVersionProvider} 一一对应）：</p>
 * <ul>
 *   <li>{@code dbcli.name} —— 客户端名字（来自模板）；</li>
 *   <li>{@code dbcli.version} —— 项目版本号 {@code <project.version>}（纯版本，不含时刻/git）；</li>
 *   <li>{@code dbcli.build.timestamp} —— 构建时刻，格式 {@code yyyyMMdd.HHmmss}（运行期转成本地可读时间）。</li>
 * </ul>
 */
public final class BuildInfoGenerator {

    /**
     * 时间戳格式：紧凑（无分隔符），运行期再格式化成本地可读时间。
     *
     * <p><b>为什么不用 Maven 的 {@code maven.build.timestamp}</b>：在 Maven 3.9 + Windows(Asia/Shanghai)
     * 上实测它渲染出来的是 <b>UTC</b>（本地 23:38 构建时得到 {@code 15:38}），
     * 于是 {@code Build Time} 行会比真实构建时间差一个时区 ——
     * 而它是要印给使用者看"这个 jar 是什么时候构建的"，差 8 小时就是错的。
     * 因此构建时刻由本类在构建期取一次<b>本地时钟</b>（{@link ZonedDateTime#now()}），
     * 属性文件、构建日志与运行期展示行全部由这**一个时刻**派生，互相不会漂移。</p>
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

        // 构建时刻：本类自己取一次本地时钟（理由见 COMPACT 的注释），只写进 dbcli.build.timestamp
        ZonedDateTime buildTime = ZonedDateTime.now();
        String timestamp = COMPACT.format(buildTime);

        // 版本串 = 纯项目版本号（不含构建时刻、不含 git 信息）；"哪一次构建"由 Build Time 行回答
        Properties template = readTemplate(config.template);
        Properties buildInfo = new Properties();
        buildInfo.setProperty("dbcli.name", template.getProperty("dbcli.name"));
        buildInfo.setProperty("dbcli.version", version);
        buildInfo.setProperty("dbcli.build.timestamp", timestamp);

        Path outputDirectory = config.targetDirectory.toAbsolutePath().normalize();
        Files.createDirectories(outputDirectory);
        Path outputFile = outputDirectory.resolve(config.outputName);
        try (var writer = Files.newBufferedWriter(outputFile, StandardCharsets.UTF_8)) {
            writer.write("# dbcli 构建信息 —— 由 dbcli/build-tools/BuildInfoGenerator.java 在构建期生成，请勿手工编辑。");
            writer.newLine();
            writer.write("# dbcli.version 是纯项目版本号；构建时刻只放在 dbcli.build.timestamp（运行期按本地时区展示）。");
            writer.newLine();
            buildInfo.store(writer, null);
        }

        // 构建日志里回显一行，便于"这次构建到底是哪个版本、哪一刻"一眼可查
        System.out.println("[dbcli build] " + outputFile + " -> dbcli.version=" + version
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
        String outputName = "version.properties";
    }
}
