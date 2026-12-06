package org.slackerdb.installer.framework.response;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.ElementKind;
import jakarta.validation.Path;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.hibernate.validator.HibernateValidator;
import org.hibernate.validator.messageinterpolation.ParameterMessageInterpolator;
import org.slackerdb.installer.framework.target.TargetPaths;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 两层校验（F-RSP-02）。
 *
 * <ul>
 *   <li>{@link #format}：类型与取值（除 {@link Required} 以外的约束），以及部署段的跨字段格式规则；只检查已填写的值。</li>
 *   <li>{@link #missing}：必填项（{@link Required}），以及集群模式下 ssh/nodes 必填。</li>
 * </ul>
 */
public final class SpecValidator {

    private static final Validator VALIDATOR = Validation.byProvider(HibernateValidator.class)
            .configure()
            .messageInterpolator(new ParameterMessageInterpolator())
            .buildValidatorFactory()
            .getValidator();

    private SpecValidator() {
    }

    public static ValidationErrors format(ActionSpec spec) {
        ValidationErrors errors = new ValidationErrors();
        for (ConstraintViolation<ActionSpec> v : VALIDATOR.validate(spec)) {
            if (!isRequired(v)) {
                errors.add(path(v.getPropertyPath()), v.getMessage(), FieldError.Kind.FORMAT);
            }
        }
        DeploymentSpec d = spec.getDeployment();
        if (d != null) {
            if (d.getInstallDir() != null && !d.getInstallDir().isBlank()) {
                if (!TargetPaths.isAbsolute(d.getInstallDir())) {
                    errors.add("deployment.installDir", "应为绝对路径", FieldError.Kind.FORMAT);
                } else if (TargetPaths.isRoot(d.getInstallDir())) {
                    errors.add("deployment.installDir", "不能是根目录", FieldError.Kind.FORMAT);
                }
            }
            if (d.getPlatform() != null && !d.getPlatform().isBlank()
                    && !d.getPlatform().matches("[a-z0-9]+-[a-z0-9_]+")) {
                errors.add("deployment.platform", "应为 <os>-<arch> 形式，例如 linux-x64", FieldError.Kind.FORMAT);
            }
            if (d.isCluster()) {
                Set<String> seen = new HashSet<>();
                List<String> nodes = d.getNodes();
                for (int i = 0; i < nodes.size(); i++) {
                    String n = nodes.get(i);
                    if (n == null || n.isBlank()) {
                        errors.add("deployment.nodes[" + i + "]", "不能为空", FieldError.Kind.FORMAT);
                    } else if (!seen.add(n.trim())) {
                        errors.add("deployment.nodes[" + i + "]", "节点重复：" + n, FieldError.Kind.FORMAT);
                    } else if (n.trim().contains(" ")) {
                        errors.add("deployment.nodes[" + i + "]", "主机名不能包含空格", FieldError.Kind.FORMAT);
                    }
                }
                if (d.getRoles() != null) {
                    for (String n : d.getRoles().keySet()) {
                        if (!seen.contains(n)) {
                            errors.add("deployment.roles." + n, "不是 deployment.nodes 中的节点", FieldError.Kind.FORMAT);
                        }
                    }
                }
                if (d.getPlatform() != null && d.getPlatform().startsWith("windows")) {
                    errors.add("deployment.platform", "集群模式只支持 Linux 节点", FieldError.Kind.FORMAT);
                }
            }
        }
        return errors;
    }

    public static ValidationErrors missing(ActionSpec spec) {
        ValidationErrors errors = new ValidationErrors();
        for (ConstraintViolation<ActionSpec> v : VALIDATOR.validate(spec)) {
            if (isRequired(v)) {
                errors.add(path(v.getPropertyPath()), v.getMessage(), FieldError.Kind.MISSING);
            }
        }
        DeploymentSpec d = spec.getDeployment();
        if (d != null && d.isCluster()) {
            if (d.getSsh() == null) {
                errors.add("deployment.ssh", "集群模式必填", FieldError.Kind.MISSING);
            }
            if (d.getNodes() == null || d.getNodes().isEmpty()) {
                errors.add("deployment.nodes", "集群模式至少需要一个节点", FieldError.Kind.MISSING);
            }
        }
        return errors;
    }

    private static boolean isRequired(ConstraintViolation<?> v) {
        return v.getConstraintDescriptor().getAnnotation() instanceof Required;
    }

    /** 校验任意对象（产品可用于自己的子模型）。 */
    public static <T> Set<ConstraintViolation<T>> validate(T object, Class<?>... groups) {
        return VALIDATOR.validate(object, groups);
    }

    /** 把 Bean Validation 的属性路径转成 {@code a.b[2].c} 形式。 */
    public static String path(Path propertyPath) {
        StringBuilder sb = new StringBuilder();
        for (Path.Node n : propertyPath) {
            if (n.isInIterable()) {
                if (n.getIndex() != null) {
                    sb.append('[').append(n.getIndex()).append(']');
                } else if (n.getKey() != null) {
                    sb.append('.').append(n.getKey());
                }
            }
            if (n.getKind() == ElementKind.CONTAINER_ELEMENT || n.getName() == null) {
                continue;
            }
            if (!sb.isEmpty()) {
                sb.append('.');
            }
            sb.append(n.getName());
        }
        return sb.toString();
    }
}
