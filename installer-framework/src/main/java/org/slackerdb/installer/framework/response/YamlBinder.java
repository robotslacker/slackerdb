package org.slackerdb.installer.framework.response;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 把解析好的 YAML 树绑定到模型 POJO。
 *
 * <p>与直接用 SnakeYAML 绑定相比：一次收集全部问题、每个问题带字段路径、未知字段单独归类（Web 忽略、终端报错）。
 * 字段名就是 YAML 键名；枚举写作小写（{@code cluster}），{@code -} 与 {@code _} 等价。</p>
 */
public final class YamlBinder {

    private YamlBinder() {
    }

    public static <T> T newInstance(Class<T> type) {
        try {
            Constructor<T> c = type.getDeclaredConstructor();
            c.setAccessible(true);
            return c.newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("模型类 " + type.getName() + " 需要无参构造方法", e);
        }
    }

    /** 把 {@code data} 绑定到新实例；问题写入 {@code errors}。 */
    public static <T> T bind(Map<String, Object> data, Class<T> type, ValidationErrors errors) {
        T obj = newInstance(type);
        bindInto(obj, data, "", errors);
        return obj;
    }

    /** 把 {@code data} 中出现的字段写入已有对象（未出现的字段保持原值）。 */
    public static void bindInto(Object target, Map<String, Object> data, String basePath, ValidationErrors errors) {
        Map<String, Field> byName = new LinkedHashMap<>();
        for (Field f : SpecFields.fields(target.getClass())) {
            byName.put(f.getName(), f);
        }
        for (Map.Entry<String, Object> e : data.entrySet()) {
            String key = String.valueOf(e.getKey());
            String path = SpecFields.join(basePath, key);
            Field f = byName.get(key);
            if (f == null) {
                errors.add(path, "未知字段", FieldError.Kind.UNKNOWN);
                continue;
            }
            Object raw = e.getValue();
            if (raw == null) {
                setNull(target, f);
                continue;
            }
            Object current = SpecFields.get(f, target);
            Object converted = convert(raw, f.getGenericType(), current, path, errors);
            if (converted != INVALID) {
                SpecFields.set(f, target, converted);
            }
        }
    }

    private static final Object INVALID = new Object();

    private static void setNull(Object target, Field f) {
        Class<?> t = f.getType();
        if (t.isPrimitive()) {
            return;
        }
        if (List.class.isAssignableFrom(t)) {
            SpecFields.set(f, target, new ArrayList<>());
        } else if (Set.class.isAssignableFrom(t)) {
            SpecFields.set(f, target, new LinkedHashSet<>());
        } else if (Map.class.isAssignableFrom(t)) {
            SpecFields.set(f, target, new LinkedHashMap<>());
        } else {
            SpecFields.set(f, target, null);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object convert(Object raw, Type type, Object current, String path, ValidationErrors errors) {
        Class<?> cls = rawClass(type);
        if (cls == Object.class) {
            return raw;
        }
        if (cls == String.class) {
            if (raw instanceof Map || raw instanceof Collection) {
                return fail(path, "应为文本", errors);
            }
            return String.valueOf(raw);
        }
        if (cls == Integer.class || cls == int.class) {
            if (raw instanceof Integer i) {
                return i;
            }
            if (raw instanceof Long l && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                return l.intValue();
            }
            return fail(path, "应为整数", errors);
        }
        if (cls == Long.class || cls == long.class) {
            if (raw instanceof Integer || raw instanceof Long) {
                return ((Number) raw).longValue();
            }
            return fail(path, "应为整数", errors);
        }
        if (cls == Double.class || cls == double.class) {
            if (raw instanceof Number n) {
                return n.doubleValue();
            }
            return fail(path, "应为数字", errors);
        }
        if (cls == Boolean.class || cls == boolean.class) {
            if (raw instanceof Boolean b) {
                return b;
            }
            return fail(path, "应为 true 或 false", errors);
        }
        if (cls.isEnum()) {
            String s = String.valueOf(raw).trim().toUpperCase(Locale.ROOT).replace('-', '_');
            for (Object c : cls.getEnumConstants()) {
                if (((Enum<?>) c).name().equals(s)) {
                    return c;
                }
            }
            String allowed = Arrays.stream(cls.getEnumConstants())
                    .map(c -> ((Enum<?>) c).name().toLowerCase(Locale.ROOT)).collect(Collectors.joining(" / "));
            return fail(path, "应为 " + allowed, errors);
        }
        if (List.class.isAssignableFrom(cls) || Set.class.isAssignableFrom(cls)) {
            if (!(raw instanceof List<?> list)) {
                return fail(path, "应为列表", errors);
            }
            Type elem = typeArg(type, 0);
            Collection out = Set.class.isAssignableFrom(cls) ? new LinkedHashSet<>() : new ArrayList<>();
            boolean ok = true;
            for (int i = 0; i < list.size(); i++) {
                Object x = list.get(i);
                String p = path + "[" + i + "]";
                if (x == null) {
                    errors.add(p, "不能为空", FieldError.Kind.FORMAT);
                    ok = false;
                    continue;
                }
                Object c = convert(x, elem, null, p, errors);
                if (c == INVALID) {
                    ok = false;
                } else {
                    out.add(c);
                }
            }
            return ok ? out : INVALID;
        }
        if (Map.class.isAssignableFrom(cls)) {
            if (!(raw instanceof Map<?, ?> m)) {
                return fail(path, "应为键值映射", errors);
            }
            Type valType = typeArg(type, 1);
            Map out = new LinkedHashMap<>();
            boolean ok = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                String k = String.valueOf(e.getKey());
                String p = SpecFields.join(path, k);
                if (e.getValue() == null) {
                    out.put(k, null);
                    continue;
                }
                Object c = convert(e.getValue(), valType, null, p, errors);
                if (c == INVALID) {
                    ok = false;
                } else {
                    out.put(k, c);
                }
            }
            return ok ? out : INVALID;
        }
        if (SpecFields.isScalar(cls)) {
            return fail(path, "不支持的字段类型 " + cls.getSimpleName(), errors);
        }
        // 嵌套模型对象：在已有实例上合并（保留默认值）
        if (!(raw instanceof Map<?, ?> m)) {
            return fail(path, "应为对象（键值映射）", errors);
        }
        Object obj = current != null ? current : newInstance(cls);
        bindInto(obj, (Map<String, Object>) m, path, errors);
        return obj;
    }

    private static Object fail(String path, String message, ValidationErrors errors) {
        errors.add(path, message, FieldError.Kind.FORMAT);
        return INVALID;
    }

    private static Class<?> rawClass(Type t) {
        if (t instanceof Class<?> c) {
            return c;
        }
        if (t instanceof ParameterizedType p) {
            return (Class<?>) p.getRawType();
        }
        return Object.class;
    }

    private static Type typeArg(Type t, int i) {
        if (t instanceof ParameterizedType p && p.getActualTypeArguments().length > i) {
            return p.getActualTypeArguments()[i];
        }
        return Object.class;
    }
}
