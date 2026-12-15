package org.slackerdb.installer.internal.i18n;

import org.slackerdb.installer.Language;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 消息资源：框架和产品的全部界面文字、日志、报告都从这里取。
 *
 * <p>查找顺序：产品的消息文件（后注册的优先）→ 框架的消息文件
 * {@code org/slackerdb/installer/i18n/messages}。所以产品可以覆盖框架的任何一句话。
 * 当前语言缺这条消息时退回中文；中文也没有时返回 {@code ??key??}，测试会发现它。</p>
 *
 * <p>语言是进程级的：Web 向导同一时间只有一个安装会话，终端安装只执行一次。</p>
 *
 * <p>占位符：{@code {0}}、{@code {1}}……按位置替换；不处理引号（与 {@code MessageFormat} 不同，
 * 消息里的单引号、普通花括号都原样输出）。</p>
 */
public final class I18n {

    public static final String FRAMEWORK_BUNDLE = "org/slackerdb/installer/i18n/messages";

    /** 产品显示名的 key：产品消息文件里定义了它，就用它代替 setProductName 的值。 */
    public static final String PRODUCT_NAME = "product.name";

    /** 一个消息文件：基础名 + 类加载器。 */
    public record Bundle(String baseName, ClassLoader loader) {
    }

    private static volatile Language language = Language.ZH;
    private static final List<Bundle> bundles = new CopyOnWriteArrayList<>();
    private static final Map<String, Properties> cache = new ConcurrentHashMap<>();
    private static final Set<String> missing = ConcurrentHashMap.newKeySet();

    static {
        bundles.add(new Bundle(FRAMEWORK_BUNDLE, I18n.class.getClassLoader()));
    }

    private I18n() {
    }

    public static Language language() {
        return language;
    }

    public static void setLanguage(Language l) {
        language = l == null ? Language.ZH : l;
    }

    /** 注册产品的消息文件（如 {@code i18n/messages}），排在框架之前。重复注册忽略。 */
    public static void addBundle(String baseName, ClassLoader loader) {
        Bundle b = new Bundle(baseName, loader);
        if (!bundles.contains(b)) {
            bundles.addFirst(b);
        }
    }

    /** 只保留框架的消息文件（测试之间复位用）。 */
    public static void resetBundles() {
        bundles.removeIf(b -> !b.baseName().equals(FRAMEWORK_BUNDLE));
    }

    public static List<Bundle> bundles() {
        return List.copyOf(bundles);
    }

    /** 取当前语言的消息并替换占位符。 */
    public static String t(String key, Object... args) {
        return t(language, key, args);
    }

    public static String t(Language lang, String key, Object... args) {
        String v = find(lang, key);
        if (v == null && lang != Language.ZH) {
            v = find(Language.ZH, key);
        }
        if (v == null) {
            missing.add(key);
            return "??" + key + "??";
        }
        return format(v, args);
    }

    /** 是否有这条消息（任何语言）。 */
    public static boolean has(String key) {
        return find(language, key) != null || find(Language.ZH, key) != null;
    }

    private static String find(Language lang, String key) {
        for (Bundle b : bundles) {
            String v = load(b, lang).getProperty(key);
            if (v != null) {
                return v;
            }
        }
        return null;
    }

    /** 一个消息文件某种语言的全部 key（文件不存在时为空）。 */
    public static Set<String> keys(Bundle b, Language lang) {
        Set<String> s = new TreeSet<>();
        for (Object k : Collections.list(load(b, lang).keys())) {
            s.add((String) k);
        }
        return s;
    }

    /** 文件是否存在。 */
    public static boolean exists(Bundle b, Language lang) {
        return b.loader().getResource(b.baseName() + lang.fileSuffix() + ".properties") != null;
    }

    private static Properties load(Bundle b, Language lang) {
        String res = b.baseName() + lang.fileSuffix() + ".properties";
        return cache.computeIfAbsent(System.identityHashCode(b.loader()) + ":" + res, k -> {
            Properties p = new Properties();
            try (InputStream in = b.loader().getResourceAsStream(res)) {
                if (in != null) {
                    p.load(new InputStreamReader(in, StandardCharsets.UTF_8));
                }
            } catch (IOException e) {
                throw new UncheckedIOException("cannot read " + res, e);
            }
            return p;
        });
    }

    /** 替换 {@code {0}}、{@code {1}}……；没有对应参数的占位符原样保留。 */
    public static String format(String pattern, Object... args) {
        if (args == null || args.length == 0 || pattern.indexOf('{') < 0) {
            return pattern;
        }
        StringBuilder sb = new StringBuilder(pattern.length() + 32);
        int i = 0;
        int n = pattern.length();
        while (i < n) {
            char c = pattern.charAt(i);
            if (c == '{') {
                int j = i + 1;
                while (j < n && Character.isDigit(pattern.charAt(j))) {
                    j++;
                }
                if (j > i + 1 && j < n && pattern.charAt(j) == '}') {
                    int idx = Integer.parseInt(pattern.substring(i + 1, j));
                    if (idx < args.length) {
                        sb.append(args[idx]);
                        i = j + 1;
                        continue;
                    }
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }

    /** 运行中被请求过、但哪种语言都没有定义的 key（测试用）。 */
    public static Set<String> missingKeys() {
        return Set.copyOf(missing);
    }

    public static void clearMissingKeys() {
        missing.clear();
    }

    /**
     * 决定界面语言：命令行 {@code --lang} → 产品的缺省语言 → 系统语言（LC_ALL、LANG、JVM 缺省 Locale）→ 中文。
     */
    public static Language resolve(Language cli, Language productDefault) {
        if (cli != null) {
            return cli;
        }
        if (productDefault != null) {
            return productDefault;
        }
        for (String env : new String[]{System.getenv("LC_ALL"), System.getenv("LANG")}) {
            Language l = Language.parse(env);
            if (l != null) {
                return l;
            }
        }
        Language l = Language.parse(java.util.Locale.getDefault().toString());
        return l != null ? l : Language.ZH;
    }

    /**
     * 按当前语言选择 classpath 资源：英文时先找 {@code 名字_en.扩展名}（如 {@code LICENSE_en.txt}），
     * 没有就用原名。用于许可协议、安装说明等整段文本。
     */
    public static String localizedResource(ClassLoader loader, String resource) {
        String suffix = language.fileSuffix();
        if (suffix.isEmpty()) {
            return resource;
        }
        int slash = resource.lastIndexOf('/');
        int dot = resource.lastIndexOf('.');
        String candidate = dot > slash ? resource.substring(0, dot) + suffix + resource.substring(dot) : resource + suffix;
        return loader.getResource(candidate) != null ? candidate : resource;
    }

    /** 当前注册的全部 key（测试用）。 */
    public static List<String> allKeys(Language lang) {
        List<String> all = new ArrayList<>();
        for (Bundle b : bundles) {
            all.addAll(keys(b, lang));
        }
        return all;
    }
}
