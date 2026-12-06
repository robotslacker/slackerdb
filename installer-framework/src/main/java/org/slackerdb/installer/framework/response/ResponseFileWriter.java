package org.slackerdb.installer.framework.response;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 把模型写成响应文件 YAML。
 *
 * <ul>
 *   <li>{@link Mode#SAVE}：保存到文件。{@link Secret} 字段只保留 {@code ${env:}} 引用，明文写成空值并加注释（D13）。</li>
 *   <li>{@link Mode#PREVIEW}：摘要页/日志预览。敏感明文显示为 {@code ******}。</li>
 *   <li>{@link Mode#SAMPLE}：{@code --print-sample}，输出全部字段（含未填写的）并附说明注释。</li>
 * </ul>
 */
public final class ResponseFileWriter {

    public enum Mode { SAVE, PREVIEW, SAMPLE }

    public static final String SECRET_NOT_SAVED = "敏感值未保存：请填写明文或 ${env:NAME} 后重新加载";

    private ResponseFileWriter() {
    }

    /**
     * @param spec          模型
     * @param mode          输出模式
     * @param headerLines   文件头注释（不含 {@code #}），可为空
     */
    public static String write(Object spec, Mode mode, List<String> headerLines) {
        StringBuilder sb = new StringBuilder();
        if (headerLines != null) {
            for (String h : headerLines) {
                sb.append("# ").append(h).append('\n');
            }
        }
        sb.append(YamlEmitter.emit(toTree(spec, mode)));
        return sb.toString();
    }

    /** 保存用的标准文件头：生成信息，加上“不完整”标记（缺项数 &gt; 0 时）。 */
    public static List<String> standardHeader(String productName, int missingCount) {
        List<String> h = new ArrayList<>();
        h.add("由 " + productName + " 安装程序生成于 "
                + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        if (missingCount > 0) {
            h.add("状态：不完整（缺少 " + missingCount + " 项），只能在 Web 向导中加载");
        }
        return h;
    }

    public static Map<String, Object> toTree(Object spec, Mode mode) {
        return objectToMap(spec, mode);
    }

    private static Map<String, Object> objectToMap(Object obj, Mode mode) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Field f : SpecFields.fields(obj.getClass())) {
            Object v = SpecFields.get(f, obj);
            String doc = mode == Mode.SAMPLE ? sampleComment(f) : null;
            if (f.isAnnotationPresent(Secret.class)) {
                putSecret(out, f.getName(), v, mode, doc);
                continue;
            }
            if (v == null) {
                if (mode == Mode.SAMPLE) {
                    Object placeholder = isModel(f.getType()) ? sampleModel(f.getType()) : null;
                    out.put(f.getName(), new YamlEmitter.Commented(placeholder, doc));
                }
                continue;
            }
            Object converted = convert(v, mode);
            if (mode != Mode.SAMPLE && isEmpty(converted)) {
                continue;
            }
            out.put(f.getName(), doc == null ? converted : new YamlEmitter.Commented(converted, doc));
        }
        return out;
    }

    private static Object sampleModel(Class<?> type) {
        return objectToMap(YamlBinder.newInstance(type), Mode.SAMPLE);
    }

    private static void putSecret(Map<String, Object> out, String name, Object v, Mode mode, String doc) {
        String s = v == null ? null : v.toString();
        boolean empty = s == null || s.isBlank();
        switch (mode) {
            case SAVE -> {
                if (!empty && EnvRefs.isRef(s)) {
                    out.put(name, s);
                } else if (!empty) {
                    out.put(name, new YamlEmitter.Commented("", SECRET_NOT_SAVED));
                } else {
                    out.put(name, new YamlEmitter.Commented("", SECRET_NOT_SAVED));
                }
            }
            case PREVIEW -> {
                if (!empty) {
                    out.put(name, EnvRefs.isRef(s) ? s : Secrets.MASK);
                }
            }
            case SAMPLE -> out.put(name, new YamlEmitter.Commented(empty ? null : s,
                    (doc == null ? "" : doc + "；") + "敏感值：建议写成 ${env:NAME}"));
        }
    }

    private static Object convert(Object v, Mode mode) {
        if (v instanceof Enum<?> e) {
            return e.name().toLowerCase(Locale.ROOT);
        }
        if (SpecFields.isScalar(v.getClass())) {
            return v;
        }
        if (v instanceof Collection<?> c) {
            List<Object> list = new ArrayList<>();
            for (Object x : c) {
                if (x != null) {
                    list.add(convert(x, mode));
                }
            }
            return list;
        }
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> map = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getValue() != null) {
                    map.put(String.valueOf(e.getKey()), convert(e.getValue(), mode));
                }
            }
            return map;
        }
        return objectToMap(v, mode);
    }

    private static boolean isEmpty(Object v) {
        return (v instanceof Collection<?> c && c.isEmpty()) || (v instanceof Map<?, ?> m && m.isEmpty());
    }

    private static boolean isModel(Class<?> c) {
        return !SpecFields.isScalar(c) && !Collection.class.isAssignableFrom(c) && !Map.class.isAssignableFrom(c)
                && c != Object.class;
    }

    private static String sampleComment(Field f) {
        List<String> parts = new ArrayList<>();
        if (f.isAnnotationPresent(Required.class)) {
            parts.add("必填");
        }
        Doc doc = f.getAnnotation(Doc.class);
        if (doc != null) {
            parts.add(doc.value());
        }
        if (f.getType().isEnum()) {
            List<String> values = new ArrayList<>();
            for (Object c : f.getType().getEnumConstants()) {
                values.add(((Enum<?>) c).name().toLowerCase(Locale.ROOT));
            }
            parts.add("可选值：" + String.join(" / ", values));
        }
        return parts.isEmpty() ? null : String.join("；", parts);
    }
}
