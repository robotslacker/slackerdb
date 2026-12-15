package org.slackerdb.installer;

import java.util.Locale;

/**
 * 安装程序支持的界面语言。
 *
 * <p>消息文件的命名：{@code messages.properties} 是中文（缺省），{@code messages_en.properties} 是英文。</p>
 */
public enum Language {
    /** 简体中文（缺省）。 */
    ZH("zh", "中文", Locale.SIMPLIFIED_CHINESE, ""),
    /** 英文。 */
    EN("en", "English", Locale.ENGLISH, "_en");

    private final String code;
    private final String nativeName;
    private final Locale locale;
    private final String suffix;

    Language(String code, String nativeName, Locale locale, String suffix) {
        this.code = code;
        this.nativeName = nativeName;
        this.locale = locale;
        this.suffix = suffix;
    }

    /** 语言代码：{@code zh} / {@code en}（命令行 {@code --lang} 的取值）。 */
    public String code() {
        return code;
    }

    /** 用该语言本身书写的名称（“中文”、“English”），用于切换按钮。 */
    public String nativeName() {
        return nativeName;
    }

    public Locale locale() {
        return locale;
    }

    /** 消息文件名的后缀：中文为空，英文为 {@code _en}。 */
    public String fileSuffix() {
        return suffix;
    }

    /** 按代码或 Locale 字符串识别语言（{@code zh}、{@code zh_CN}、{@code en_US.UTF-8}……），不认识返回 null。 */
    public static Language parse(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String v = s.trim().toLowerCase(Locale.ROOT);
        if (v.startsWith("zh")) {
            return ZH;
        }
        if (v.startsWith("en")) {
            return EN;
        }
        return null;
    }
}
