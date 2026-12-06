package org.slackerdb.installer.framework.response;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 敏感字段（口令、密钥）。只能用在 {@code String} 字段上。
 *
 * <ul>
 *   <li>保存响应文件时：{@code ${env:NAME}} 引用原样保存；明文一律不写出，写成空值加注释提示补填。</li>
 *   <li>日志、计划、YAML 预览中显示为 {@code ******}。</li>
 *   <li>加载时空值按缺失处理（配合 {@link Required}）。</li>
 * </ul>
 */
@Documented
@Target(ElementType.FIELD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Secret {
}
