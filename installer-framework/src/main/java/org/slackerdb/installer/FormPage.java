package org.slackerdb.installer;

/**
 * 自定义页面的基类：在 {@link #init()} 里用 {@code addTextField}、{@code addPortField} 等声明字段，
 * 在 {@link #validate()} 里写业务规则。
 *
 * <pre>
 * public class DatabasePage extends FormPage {
 *     public void init() {
 *         setTitle("数据库设置");
 *         addPortField("db.port", "服务端口").defaultValue(4309);
 *         addSizeField("db.memoryLimit", "内存上限").defaultValue("4GB");
 *     }
 *     public Result validate() {
 *         return getInt("db.port") == 22 ? Result.error("db.port", "不能用 22") : Result.ok();
 *     }
 * }
 * </pre>
 */
public class FormPage extends InstallerPage {
}
