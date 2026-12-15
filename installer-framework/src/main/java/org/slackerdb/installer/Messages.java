package org.slackerdb.installer;

import org.slackerdb.installer.internal.i18n.I18n;

/**
 * 读取消息资源（多语言文字）。
 *
 * <p>产品把文字放进 classpath 上的消息文件（默认 {@code i18n/messages.properties} 为中文、
 * {@code i18n/messages_en.properties} 为英文，UTF-8 编码），代码里只写 key：</p>
 *
 * <pre>
 * # i18n/messages.properties
 * hello.settings.title=Hello 设置
 * hello.greeting.label=问候语
 * hello.greeting.tooLong=问候语不能超过 {0} 个字
 *
 * // 页面中
 * setTitle(msg("hello.settings.title"));
 * addTextField("hello.greeting");                       // 标签自动取 hello.greeting.label
 * return Result.error("hello.greeting", msg("hello.greeting.tooLong", 80));
 * </pre>
 *
 * <p>页面、动作、检查里直接用它们的 {@code msg(...)}；其他地方用 {@link #get}。
 * 用户在 Web 向导右上角切换语言时，页面会重新创建（{@code init()} 重新执行），所以在 {@code init()} 里
 * 取的文字也会换成新语言。</p>
 *
 * <p>查找顺序：产品的消息文件 → 框架的消息文件，所以产品可以覆盖框架的任何一句话（key 见框架的
 * {@code org/slackerdb/installer/i18n/messages.properties}）。当前语言缺少某条消息时退回中文；
 * 都没有时返回 {@code ??key??}。用 {@code InstallerTester.missingMessages()} 在测试中检查。</p>
 */
public final class Messages {

    private Messages() {
    }

    /** 当前语言的消息；{@code {0}}、{@code {1}}…… 依次替换为参数。 */
    public static String get(String key, Object... args) {
        return I18n.t(key, args);
    }

    /** 指定语言的消息。 */
    public static String get(Language language, String key, Object... args) {
        return I18n.t(language, key, args);
    }

    /** 是否定义了这条消息。 */
    public static boolean has(String key) {
        return I18n.has(key);
    }

    /** 有这条消息就取它，否则返回 {@code fallback}。 */
    public static String getOrDefault(String key, String fallback, Object... args) {
        return I18n.has(key) ? I18n.t(key, args) : fallback;
    }

    /** 当前界面语言。 */
    public static Language language() {
        return I18n.language();
    }

    public static boolean isEnglish() {
        return I18n.language() == Language.EN;
    }
}
