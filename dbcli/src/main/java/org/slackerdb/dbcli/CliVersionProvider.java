package org.slackerdb.dbcli;

import picocli.CommandLine.IVersionProvider;

import java.io.InputStream;
import java.util.Properties;

/**
 * 版本信息提供者：从 Maven 过滤生成的 {@code /org/slackerdb/dbcli/version.properties} 读取。
 *
 * <p>为什么不用硬编码：版本号只有一处来源（父 POM 的 {@code project.version}），发版时不会漏改；
 * 读不到时退化为 {@code unknown} 而不是抛异常 —— 版本信息缺失不应该让客户端起不来。</p>
 */
public class CliVersionProvider implements IVersionProvider {

    private static final String VERSION_RESOURCE = "/org/slackerdb/dbcli/version.properties";
    private static final String DEFAULT_NAME = "dbcli (SlackerDB command line client)";
    private static final String UNKNOWN_VERSION = "unknown";

    @Override
    public String[] getVersion() {
        String name = DEFAULT_NAME;
        String version = UNKNOWN_VERSION;
        try (InputStream in = CliVersionProvider.class.getResourceAsStream(VERSION_RESOURCE)) {
            if (in != null) {
                Properties properties = new Properties();
                properties.load(in);
                name = properties.getProperty("dbcli.name", name);
                version = properties.getProperty("dbcli.version", version);
            }
        } catch (Exception ignored) {
            // 版本信息拿不到不影响任何功能，静默退化即可
        }
        return new String[]{name + " " + version};
    }
}
