package org.slackerdb.installer;

import java.util.List;
import java.util.Map;

/**
 * 安装变量表：所有页面读写同一张表，key 是点分路径（如 {@code db.port}），整张表就是响应文件。
 *
 * <p>取值时：有填写值用填写值，否则用字段声明的默认值；{@code ${env:NAME}} 会解析成环境变量的值。</p>
 */
public interface Variables {

    String getString(String key);

    /** 没有值或不是整数时返回 null。 */
    Integer getInt(String key);

    boolean getBool(String key);

    List<String> getList(String key);

    /** 节点列表字段的值；{@link #getList} 对这种字段只返回主机名。 */
    List<Node> getNodeList(String key);

    /** “节点目录”字段的值；{@link #getList} 对这种字段只返回主机名。 */
    List<NodeDirs> getNodeDirs(String key);

    /** 以某前缀开头的所有变量（去掉前缀），如 {@code getMap("install.roles.")}。 */
    Map<String, Object> getMap(String prefix);

    /** 用户（或响应文件）明确给过值。 */
    boolean isSet(String key);

    void set(String key, Object value);
}
