package org.slackerdb.installer.internal.flow;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.Field;
import org.slackerdb.installer.Node;
import org.slackerdb.installer.NodeDirs;
import org.slackerdb.installer.internal.ProductInfo;
import org.slackerdb.installer.internal.engine.Redactor;
import org.slackerdb.installer.internal.response.EnvRefs;
import org.slackerdb.installer.internal.response.FieldError;
import org.slackerdb.installer.internal.response.ValidationErrors;
import org.slackerdb.installer.internal.response.YamlEmitter;
import org.slackerdb.installer.internal.response.Yamls;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/** 响应文件（YAML）与变量表互转。 */
public final class ResponseFiles {

    public static final String PRODUCT = "product";
    public static final String VERSION = "version";
    static final Set<String> RESERVED = Set.of(PRODUCT, VERSION);

    public enum Mode {
        /** 保存：敏感值明文不写出（{@code ${env:}} 引用保留）。 */
        SAVE,
        /** 界面/日志预览：敏感值打码。 */
        PREVIEW,
        /** 样例：所有字段，带注释，值为默认值。 */
        SAMPLE
    }

    private ResponseFiles() {
    }

    /**
     * 解析响应文件并并入变量表。
     *
     * @return 问题：格式错误（FORMAT）、不认识的字段（UNKNOWN）；YAML 语法错误时只有一条
     */
    public static ValidationErrors load(String text, VariableStore vars, ProductInfo product) {
        ValidationErrors errors = new ValidationErrors();
        Map<String, Object> tree;
        try {
            tree = Yamls.parseMap(text);
        } catch (IllegalArgumentException e) {
            errors.add("", e.getMessage(), FieldError.Kind.FORMAT);
            return errors;
        }
        Object p = tree.get(PRODUCT);
        if (p != null && !product.id().equals(String.valueOf(p))) {
            errors.add(PRODUCT, I18n.t("rsp.wrongProduct", p, product.id()), FieldError.Kind.FORMAT);
            return errors;
        }
        errors.addAll(vars.load(tree, RESERVED));
        return errors;
    }

    /**
     * 写出响应文件。
     *
     * @param include 要写出的字段（通常是可见页面上的可见字段）
     * @param missing 当前缺少的必填项数，写在文件头注释里
     */
    public static String write(VariableStore vars, ProductInfo product, Mode mode, Predicate<Field> include,
                               int missing) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put(PRODUCT, product.id());
        root.put(VERSION, product.version());
        for (Field f : vars.defs()) {
            if (!f.isValue() || !include.test(f) || (mode != Mode.PREVIEW && !f.isSaved())) {
                continue;
            }
            Object v = mode == Mode.SAMPLE ? f.getDefaultValue() : vars.raw(f.getKey());
            String comment = null;
            if (f.isSecret() && v != null) {
                boolean ref = EnvRefs.isRef(String.valueOf(v));
                if (mode == Mode.PREVIEW && !ref) {
                    v = Redactor.MASK;
                } else if (mode == Mode.SAVE && !ref) {
                    v = null;
                    comment = I18n.t("rsp.secretNotSaved");
                }
            }
            if (f.getType() == Field.Type.NODES && v instanceof java.util.Collection<?> c) {
                v = c.stream().map(Node::parse).map(n -> nodeValue(n, mode)).toList();
            }
            if (f.getType() == Field.Type.NODE_DIRS && v instanceof java.util.Collection<?> c) {
                v = c.stream().map(NodeDirs::parse).map(ResponseFiles::nodeDirsValue).toList();
            }
            if (mode == Mode.SAMPLE) {
                comment = sampleComment(f);
            } else if (v == null && comment == null) {
                if (!f.isRequired()) {
                    continue;
                }
                comment = I18n.t("rsp.toFill", f.getLabel());
            }
            put(root, f.getKey(), comment == null ? v : new YamlEmitter.Commented(v, comment));
        }
        if (mode != Mode.SAMPLE) {
            Map<String, Object> snap = vars.snapshot();
            for (Map.Entry<String, Object> e : snap.entrySet()) {
                if (vars.def(e.getKey()) == null && vars.isKnown(e.getKey())) {
                    putPrefixed(root, vars, e.getKey(), e.getValue());
                }
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(I18n.t("rsp.header", product.displayName(), product.version())).append('\n');
        switch (mode) {
            case SAVE -> {
                sb.append("# ").append(I18n.t("rsp.saveHint")).append('\n');
                if (missing > 0) {
                    sb.append("# ").append(I18n.t("rsp.missing", missing)).append('\n');
                }
            }
            case SAMPLE -> sb.append("# ").append(I18n.t("rsp.sampleHint")).append('\n')
                    .append("# ").append(I18n.t("rsp.sampleEnv")).append('\n');
            case PREVIEW -> {
                // 预览不加说明
            }
        }
        sb.append(YamlEmitter.emit(root));
        return sb.toString();
    }

    /** 只有主机名时写成一个字符串，否则写成映射；敏感值的处理与密码字段相同。 */
    private static Object nodeValue(Node n, Mode mode) {
        if (!n.hasSettings()) {
            return n.host();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("host", n.host());
        putIfSet(m, "os", n.os());
        putIfSet(m, "port", n.port());
        putIfSet(m, "user", n.user());
        putIfSet(m, "password", secret(n.password(), mode));
        putIfSet(m, "keyFile", n.keyFile());
        putIfSet(m, "keyPassphrase", secret(n.keyPassphrase(), mode));
        putIfSet(m, "dir", n.dir());
        return m;
    }

    private static Object nodeDirsValue(NodeDirs n) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("host", n.host());
        putIfSet(m, "address", n.address());
        m.put("dirs", n.dirs());
        return m;
    }

    private static void putIfSet(Map<String, Object> m, String key, Object v) {
        if (v != null) {
            m.put(key, v);
        }
    }

    private static Object secret(String v, Mode mode) {
        if (v == null || EnvRefs.isRef(v)) {
            return v;
        }
        return mode == Mode.PREVIEW ? Redactor.MASK : new YamlEmitter.Commented(null, I18n.t("rsp.secretNotSaved"));
    }

    private static String sampleComment(Field f) {
        StringBuilder c = new StringBuilder(f.getLabel());
        if (!f.getChoices().isEmpty()) {
            c.append(I18n.t("rsp.choices", String.join(" / ", f.getChoices().keySet())));
        }
        if (f.isSecret()) {
            c.append(I18n.t("rsp.secret"));
        }
        c.append(I18n.t(f.isRequired() ? (f.isConditional() ? "rsp.requiredWhenVisible" : "rsp.required") : "rsp.optional"));
        if (f.getHelp() != null) {
            c.append(I18n.t("rsp.helpSep")).append(f.getHelp().replace('\n', ' '));
        }
        return c.toString();
    }

    @SuppressWarnings("unchecked")
    private static void put(Map<String, Object> root, String key, Object value) {
        String[] parts = key.split("\\.");
        Map<String, Object> cur = root;
        for (int i = 0; i < parts.length - 1; i++) {
            Object next = cur.get(parts[i]);
            if (!(next instanceof Map<?, ?>)) {
                next = new LinkedHashMap<String, Object>();
                cur.put(parts[i], next);
            }
            cur = (Map<String, Object>) next;
        }
        cur.put(parts[parts.length - 1], value);
    }

    private static void putPrefixed(Map<String, Object> root, VariableStore vars, String key, Object value) {
        for (int i = key.indexOf('.'); i > 0; i = key.indexOf('.', i + 1)) {
            String p = key.substring(0, i + 1);
            if (vars.isPrefix(p)) {
                mergeInto(root, p.substring(0, p.length() - 1), key.substring(p.length()), value);
                return;
            }
        }
        put(root, key, value);
    }

    @SuppressWarnings("unchecked")
    private static void mergeInto(Map<String, Object> root, String path, String leaf, Object value) {
        String[] parts = path.split("\\.");
        Map<String, Object> cur = root;
        for (String part : parts) {
            Object next = cur.get(part);
            if (!(next instanceof Map<?, ?>)) {
                next = new LinkedHashMap<String, Object>();
                cur.put(part, next);
            }
            cur = (Map<String, Object>) next;
        }
        cur.put(leaf, value);
    }
}
