package org.slackerdb.installer.framework.response;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.concurrent.ConcurrentHashMap;

/** 响应文件模型的反射工具：字段顺序、读写、遍历叶子值。 */
public final class SpecFields {

    private static final Map<Class<?>, List<Field>> CACHE = new ConcurrentHashMap<>();
    private static final List<String> ACTION_SPEC_HEAD = List.of("apiVersion", "action", "deployment");

    private SpecFields() {
    }

    /**
     * 模型字段，按 YAML 输出顺序：父类在前；{@link ActionSpec} 的 apiVersion/action/deployment 打头、checks 收尾。
     */
    public static List<Field> fields(Class<?> type) {
        return CACHE.computeIfAbsent(type, SpecFields::collect);
    }

    private static List<Field> collect(Class<?> type) {
        List<Class<?>> chain = new ArrayList<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            chain.addFirst(c);
        }
        List<Field> head = new ArrayList<>();
        List<Field> body = new ArrayList<>();
        Field checks = null;
        for (Class<?> c : chain) {
            for (Field f : c.getDeclaredFields()) {
                int m = f.getModifiers();
                if (Modifier.isStatic(m) || Modifier.isTransient(m) || f.isSynthetic()) {
                    continue;
                }
                f.setAccessible(true);
                if (c == ActionSpec.class && ACTION_SPEC_HEAD.contains(f.getName())) {
                    head.add(f);
                } else if (c == ActionSpec.class && f.getName().equals("checks")) {
                    checks = f;
                } else {
                    body.add(f);
                }
            }
        }
        List<Field> all = new ArrayList<>(head);
        all.addAll(body);
        if (checks != null) {
            all.add(checks);
        }
        return List.copyOf(all);
    }

    public static Object get(Field f, Object owner) {
        try {
            return f.get(owner);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    public static void set(Field f, Object owner, Object value) {
        try {
            f.set(owner, value);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 标量类型（不再向下展开）。 */
    public static boolean isScalar(Class<?> c) {
        return c.isPrimitive() || c == String.class || Number.class.isAssignableFrom(c) || c == Boolean.class
                || c.isEnum() || c == Character.class || c == BigDecimal.class || c == BigInteger.class;
    }

    /** 叶子访问者：路径、所在字段（集合元素沿用集合字段）、值。 */
    @FunctionalInterface
    public interface LeafVisitor {
        void visit(String path, Field field, Object value);
    }

    /** 深度优先访问所有非空叶子值。 */
    public static void visitLeaves(Object spec, LeafVisitor visitor) {
        visit("", null, spec, visitor);
    }

    private static void visit(String path, Field field, Object value, LeafVisitor visitor) {
        if (value == null) {
            return;
        }
        if (isScalar(value.getClass())) {
            visitor.visit(path, field, value);
            return;
        }
        if (value instanceof Collection<?> c) {
            int i = 0;
            for (Object x : c) {
                visit(path + "[" + i++ + "]", field, x, visitor);
            }
            return;
        }
        if (value instanceof Map<?, ?> m) {
            for (Entry<?, ?> e : m.entrySet()) {
                visit(join(path, String.valueOf(e.getKey())), field, e.getValue(), visitor);
            }
            return;
        }
        for (Field f : fields(value.getClass())) {
            visit(join(path, f.getName()), f, get(f, value), visitor);
        }
    }

    public static String join(String base, String name) {
        return base == null || base.isEmpty() ? name : base + "." + name;
    }

    /** 已填写的叶子值个数（Web 加载时显示“已带入 N 项”）。 */
    public static int countFilled(Object spec) {
        int[] n = {0};
        visitLeaves(spec, (p, f, v) -> {
            if (!(v instanceof String s) || !s.isBlank()) {
                n[0]++;
            }
        });
        return n[0];
    }
}
