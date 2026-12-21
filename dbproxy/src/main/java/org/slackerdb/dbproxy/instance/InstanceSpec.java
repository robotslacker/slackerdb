package org.slackerdb.dbproxy.instance;

import java.nio.file.Path;
import java.util.Map;

/**
 * 创建实例的请求。
 *
 * @param alias          目录名/路由键（会被规范化为小写）
 * @param name           dbserver 的 {@code --data} 库名；为空时等于 alias
 * @param start          创建后是否立即启动（默认 true）
 * @param overrides      需要写进 instance.conf 的额外键（受管键不允许覆盖）
 * @param javavmOptions  实例级 JVM 参数（单行串，空格/逗号分隔）；{@code null} = 没指定（继承默认值），
 *                       {@code ""} = 显式不传任何 JVM 参数。写入实例目录的 {@code jvm.options}，
 *                       <b>不会</b>写进 {@code instance.conf}（dbserver 不接受这个键）
 * @param confFile      外部完整配置文件（绝对路径）；不为 {@code null} 时，代理直接把这份文件作为实例的
 *                       {@code instance.conf} 使用（实例目录里的 {@code instance.conf} 是指向它的符号链接）。
 *                       {@code overrides} 仍可在文件内容之上追加/覆盖。
 */
public record InstanceSpec(String alias, String name, boolean start, Map<String, String> overrides,
                           String javavmOptions, Path confFile) {

    public InstanceSpec {
        alias = InstancePaths.normalizeAlias(alias);
        name = (name == null || name.isBlank()) ? alias : name.trim();
        overrides = overrides == null ? Map.of() : Map.copyOf(overrides);
        confFile = confFile == null ? null : confFile.toAbsolutePath().normalize();
    }

    /** 兼容旧调用：不指定 JVM 参数（继承代理默认值），也不使用外部配置文件。 */
    public InstanceSpec(String alias, String name, boolean start, Map<String, String> overrides,
                        String javavmOptions) {
        this(alias, name, start, overrides, javavmOptions, null);
    }

    /** 兼容旧调用：不指定 JVM 参数，也不使用外部配置文件。 */
    public InstanceSpec(String alias, String name, boolean start, Map<String, String> overrides) {
        this(alias, name, start, overrides, null, null);
    }

    public static InstanceSpec of(String alias) {
        return new InstanceSpec(alias, null, true, Map.of(), null, null);
    }
}
