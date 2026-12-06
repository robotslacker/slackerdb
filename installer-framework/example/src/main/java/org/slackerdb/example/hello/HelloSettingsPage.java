package org.slackerdb.example.hello;

import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.Result;

/**
 * 自定义页：声明几个字段，写一条业务规则。
 *
 * <p>每个字段的 key（如 {@code hello.greeting}）同时也是响应文件里的路径、模板/命令里的 {@code ${hello.greeting}}，
 * 以及消息文件里标签的前缀（{@code hello.greeting.label}）。</p>
 */
public class HelloSettingsPage extends FormPage {

    @Override
    public void init() {
        setTitle(msg("hello.settings.title"));
        setMessage(msg("hello.settings.message"));
        // 只写字段 key：标签自动取 <key>.label，说明取 <key>.help（如果定义了）
        addTextField("hello.greeting").defaultValue("Hello, world");
        addIntegerField("hello.interval").defaultValue(60).range(1, 3600);
        addDirectoryField("hello.dataDir").defaultValue(isWindows() ? "C:\\hello-data" : "/var/lib/hello")
                .dataDirectory();  // 红线：安装时创建，任何情况下都不会被删除
    }

    @Override
    public Result validate() {
        if (getString("hello.greeting").length() > 80) {
            return Result.error("hello.greeting", msg("hello.greeting.tooLong", 80));
        }
        return Result.ok();
    }
}
