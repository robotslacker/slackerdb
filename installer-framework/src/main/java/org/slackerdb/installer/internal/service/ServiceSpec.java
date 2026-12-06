package org.slackerdb.installer.internal.service;

import org.slackerdb.installer.internal.i18n.I18n;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 与托管方式无关的服务描述（F-SVC-05）：同一份描述既能生成 systemd unit，也能生成 WinSW xml。
 *
 * <p>{@code command} 中某个元素如果整体写成 {@code $NAME}，表示展开环境变量 NAME 并按空白拆分成多个参数
 * （用于 JVM 参数）：systemd 输出 {@code $NAME}，WinSW 输出 {@code %NAME%}。其他 {@code $} 原样保留。</p>
 *
 * @param name             服务名（systemd unit 名 / WinSW id），如 {@code slackerdb-desk}
 * @param description      说明
 * @param user             运行用户；为 null 时用登录用户（Windows 固定为 LocalSystem）
 * @param command          前台运行的命令（第一个元素为可执行文件绝对路径）
 * @param workDir          工作目录
 * @param env              环境变量
 * @param after            依赖的其他服务（先启动它们）
 * @param stopTimeout      停止超时
 * @param limitNofile      打开文件数上限（仅 systemd；0 表示不设置）
 * @param restartOnFailure 异常退出时是否自动重启
 */
public record ServiceSpec(String name, String description, String user, List<String> command, String workDir,
                          Map<String, String> env, List<String> after, Duration stopTimeout, long limitNofile,
                          boolean restartOnFailure) {

    public ServiceSpec {
        Objects.requireNonNull(name, "name");
        if (!name.matches("[A-Za-z0-9_.@-]+")) {
            throw new IllegalArgumentException(I18n.t("service.badName", name));
        }
        if (command == null || command.isEmpty()) {
            throw new IllegalArgumentException(I18n.t("service.noCommand", name));
        }
        command = List.copyOf(command);
        env = Map.copyOf(env == null ? Map.of() : env);
        after = List.copyOf(after == null ? List.of() : after);
    }

    public static Builder builder(String name) {
        return new Builder(name);
    }

    /** 整体写成 {@code $NAME} 的参数：按环境变量展开并拆分。 */
    public static boolean isEnvExpansion(String arg) {
        return arg.matches("\\$[A-Za-z_][A-Za-z0-9_]*");
    }

    public static final class Builder {
        private final String name;
        private String description;
        private String user;
        private final List<String> command = new ArrayList<>();
        private String workDir;
        private final Map<String, String> env = new LinkedHashMap<>();
        private final List<String> after = new ArrayList<>();
        private Duration stopTimeout = Duration.ofSeconds(60);
        private long limitNofile = 65536;
        private boolean restartOnFailure = true;

        private Builder(String name) {
            this.name = name;
        }

        public Builder description(String d) {
            this.description = d;
            return this;
        }

        public Builder user(String u) {
            this.user = u;
            return this;
        }

        public Builder command(String... parts) {
            command.addAll(List.of(parts));
            return this;
        }

        public Builder command(List<String> parts) {
            command.addAll(parts);
            return this;
        }

        public Builder workDir(String dir) {
            this.workDir = dir;
            return this;
        }

        public Builder env(String key, String value) {
            env.put(key, value);
            return this;
        }

        public Builder env(Map<String, String> values) {
            env.putAll(values);
            return this;
        }

        public Builder after(String... services) {
            after.addAll(List.of(services));
            return this;
        }

        public Builder stopTimeout(Duration d) {
            this.stopTimeout = d;
            return this;
        }

        public Builder limitNofile(long n) {
            this.limitNofile = n;
            return this;
        }

        public Builder restartOnFailure(boolean b) {
            this.restartOnFailure = b;
            return this;
        }

        public ServiceSpec build() {
            return new ServiceSpec(name, description == null ? name : description, user, command, workDir, env,
                    after, stopTimeout, limitNofile, restartOnFailure);
        }
    }
}
