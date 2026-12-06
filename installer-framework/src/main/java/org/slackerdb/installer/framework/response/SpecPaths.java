package org.slackerdb.installer.framework.response;

import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 按点分路径读写模型字段（如 {@code deployment.ssh.port}），供 Web 表单绑定使用。
 * 中间对象为 null 时写入会自动创建。
 */
public final class SpecPaths {

    private SpecPaths() {
    }

    public static Optional<Field> field(Class<?> type, String path) {
        Class<?> c = type;
        Field f = null;
        for (String part : path.split("\\.")) {
            if (c == null) {
                return Optional.empty();
            }
            f = find(c, part);
            if (f == null) {
                return Optional.empty();
            }
            c = SpecFields.isScalar(f.getType()) || Collection.class.isAssignableFrom(f.getType())
                    || Map.class.isAssignableFrom(f.getType()) ? null : f.getType();
        }
        return Optional.ofNullable(f);
    }

    public static Object get(Object root, String path) {
        Object o = root;
        for (String part : path.split("\\.")) {
            if (o == null) {
                return null;
            }
            Field f = find(o.getClass(), part);
            if (f == null) {
                throw new IllegalArgumentException("模型中没有字段 " + path);
            }
            o = SpecFields.get(f, o);
        }
        return o;
    }

    public static void set(Object root, String path, Object value) {
        String[] parts = path.split("\\.");
        Object o = root;
        for (int i = 0; i < parts.length - 1; i++) {
            Field f = find(o.getClass(), parts[i]);
            if (f == null) {
                throw new IllegalArgumentException("模型中没有字段 " + path);
            }
            Object next = SpecFields.get(f, o);
            if (next == null) {
                next = YamlBinder.newInstance(f.getType());
                SpecFields.set(f, o, next);
            }
            o = next;
        }
        Field f = find(o.getClass(), parts[parts.length - 1]);
        if (f == null) {
            throw new IllegalArgumentException("模型中没有字段 " + path);
        }
        SpecFields.set(f, o, convert(value, f));
    }

    private static Field find(Class<?> type, String name) {
        for (Field f : SpecFields.fields(type)) {
            if (f.getName().equals(name)) {
                return f;
            }
        }
        return null;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    static Object convert(Object value, Field f) {
        Class<?> t = f.getType();
        if (value == null || (value instanceof String s && s.isBlank() && t != String.class)) {
            if (t.isPrimitive()) {
                throw new IllegalArgumentException(f.getName() + " 不能为空");
            }
            if (List.class.isAssignableFrom(t)) {
                return new ArrayList<>();
            }
            if (Map.class.isAssignableFrom(t)) {
                return new LinkedHashMap<>();
            }
            return null;
        }
        if (t.isInstance(value)) {
            if (value instanceof List<?> l) {
                return new ArrayList<>(l);
            }
            if (value instanceof Map<?, ?> m) {
                return new LinkedHashMap<>(m);
            }
            return value;
        }
        String s = String.valueOf(value).trim();
        if (t == String.class) {
            return s;
        }
        if (t == Integer.class || t == int.class) {
            return value instanceof Number n ? n.intValue() : Integer.parseInt(s);
        }
        if (t == Long.class || t == long.class) {
            return value instanceof Number n ? n.longValue() : Long.parseLong(s);
        }
        if (t == Boolean.class || t == boolean.class) {
            return Boolean.parseBoolean(s);
        }
        if (t.isEnum()) {
            return Enum.valueOf((Class<Enum>) t, s.toUpperCase(Locale.ROOT).replace('-', '_'));
        }
        if (List.class.isAssignableFrom(t) && f.getGenericType() instanceof ParameterizedType) {
            List<String> out = new ArrayList<>();
            for (String part : s.split("[,\\s]+")) {
                if (!part.isBlank()) {
                    out.add(part);
                }
            }
            return out;
        }
        throw new IllegalArgumentException("无法把 " + value.getClass().getSimpleName() + " 写入 " + f.getName());
    }
}
