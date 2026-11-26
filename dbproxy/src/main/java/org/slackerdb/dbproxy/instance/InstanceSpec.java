package org.slackerdb.dbproxy.instance;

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
 */
public record InstanceSpec(String alias, String name, boolean start, Map<String, String> overrides,
                           String javavmOptions) {

    public InstanceSpec {
        alias = InstancePaths.normalizeAlias(alias);
        name = (name == null || name.isBlank()) ? alias : name.trim();
        overrides = overrides == null ? Map.of() : Map.copyOf(overrides);
    }

    /** 兼容旧调用：不指定 JVM 参数（继承代理默认值）。 */
    public InstanceSpec(String alias, String name, boolean start, Map<String, String> overrides) {
        this(alias, name, start, overrides, null);
    }

    public static InstanceSpec of(String alias) {
        return new InstanceSpec(alias, null, true, Map.of());
    }
}
