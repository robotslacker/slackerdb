package org.slackerdb.installer.framework.response;

import org.slackerdb.installer.framework.InstallerRuntime;
import org.slackerdb.installer.framework.engine.Action;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;

/**
 * 加载响应文件：解析 → 核对 apiVersion/action → 绑定 → 两层校验 → 环境变量 → 组件选择 → 业务规则。
 * 结果里同时包含全部问题，由调用方按终端/Web 的规则决定能否继续（见 {@link LoadResult}）。
 */
public final class ResponseFileLoader {

    private final InstallerRuntime runtime;

    public ResponseFileLoader(InstallerRuntime runtime) {
        this.runtime = runtime;
    }

    public LoadResult load(Path file) {
        try {
            return load(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException e) {
            ValidationErrors errors = new ValidationErrors()
                    .add("", "无法读取响应文件 " + file + "：" + e.getMessage(), FieldError.Kind.FORMAT);
            return new LoadResult(null, null, errors, 0);
        }
    }

    public LoadResult load(String text) {
        ValidationErrors errors = new ValidationErrors();
        Map<String, Object> data;
        try {
            data = Yamls.parseMap(text);
        } catch (IllegalArgumentException e) {
            errors.add("", e.getMessage(), FieldError.Kind.FORMAT);
            return new LoadResult(null, null, errors, 0);
        }
        String expectedApi = runtime.product().apiVersion();
        Object api = data.get("apiVersion");
        if (api == null) {
            errors.add("apiVersion", "缺少 apiVersion（应为 " + expectedApi + "）", FieldError.Kind.FORMAT);
        } else if (!String.valueOf(api).equals(expectedApi)) {
            errors.add("apiVersion", "版本不符：应为 " + expectedApi + "，实际为 " + api, FieldError.Kind.FORMAT);
        }
        Object actionName = data.get("action");
        Action<?> action = actionName == null ? null : runtime.registry().action(String.valueOf(actionName)).orElse(null);
        if (actionName == null) {
            errors.add("action", "缺少 action，可选：" + actionNames(), FieldError.Kind.FORMAT);
        } else if (action == null) {
            errors.add("action", "未知动作 " + actionName + "，可选：" + actionNames(), FieldError.Kind.FORMAT);
        }
        if (action == null || errors.has(FieldError.Kind.FORMAT)) {
            return new LoadResult(action, null, errors, 0);
        }
        ActionSpec spec = YamlBinder.bind(data, action.specType(), errors);
        int filled = countLeaves(data);
        ValidationErrors checked = validate(action, spec, true);
        errors.addAll(checked);
        return new LoadResult(action, spec, errors, filled);
    }

    /**
     * 校验内存中的模型（Web 表单使用，也是 {@link #load} 的后半段）。
     *
     * @param includeBusiness 格式与完整性都通过时，是否再执行产品的业务规则
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public ValidationErrors validate(Action<?> action, ActionSpec spec, boolean includeBusiness) {
        ValidationErrors errors = new ValidationErrors();
        errors.addAll(SpecValidator.format(spec));
        DeploymentSpec d = spec.getDeployment();
        if (d != null && !runtime.components().isEmpty()) {
            if (d.getComponents() == null || d.getComponents().isEmpty()) {
                errors.add("deployment.components", "请选择要安装的组件", FieldError.Kind.MISSING);
            } else {
                errors.addAll(runtime.components().validateSelection(d.getComponents(), d.getPlatform()));
            }
        }
        errors.addAll(SpecValidator.missing(spec));
        errors.addAll(EnvRefs.undefined(spec, runtime.env()));
        if (includeBusiness && errors.isEmpty()) {
            ValidationErrors business = new ValidationErrors();
            ((Action) action).validate(spec, business);
            for (FieldError e : business.all()) {
                errors.add(e.path(), e.message(), FieldError.Kind.BUSINESS);
            }
        }
        return errors;
    }

    private String actionNames() {
        return String.join(" / ", runtime.registry().actions().stream().map(Action::name).toList());
    }

    private static int countLeaves(Object node) {
        if (node instanceof Map<?, ?> m) {
            int n = 0;
            for (Object v : m.values()) {
                n += countLeaves(v);
            }
            return n;
        }
        if (node instanceof Collection<?> c) {
            int n = 0;
            for (Object v : c) {
                n += countLeaves(v);
            }
            return n;
        }
        if (node == null || (node instanceof String s && s.isBlank())) {
            return 0;
        }
        return 1;
    }
}
