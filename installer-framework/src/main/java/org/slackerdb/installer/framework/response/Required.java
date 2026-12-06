package org.slackerdb.installer.framework.response;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 必填。null、空白字符串、空集合都视为缺失。
 *
 * <p>框架把它的违反归为“缺项”（MISSING）而不是格式错误：Web 可以先空着，终端模式和执行前必须补齐。
 * 不要用 {@code @NotNull}/{@code @NotBlank} 表达必填，否则 Web 无法加载不完整的响应文件。</p>
 */
@Documented
@Constraint(validatedBy = RequiredValidator.class)
@Target({ElementType.FIELD, ElementType.TYPE_USE})
@Retention(RetentionPolicy.RUNTIME)
public @interface Required {

    String message() default "必填";

    Class<?>[] groups() default {};

    Class<? extends Payload>[] payload() default {};
}
