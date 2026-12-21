package org.slackerdb.dbinstall.pages;

import org.slackerdb.dbinstall.Keys;
import org.slackerdb.dbinstall.Operation;
import org.slackerdb.installer.FormPage;
import org.slackerdb.installer.Result;
import org.slackerdb.installer.Variables;

/**
 * 集群的共享存储与 DuckLake 元数据库（D5：由客户提供，安装器只写参数）。cluster-lake 数据库使用它们。
 * 口令与密钥用密码字段：保存响应文件时不写明文，可以写成 {@code ${env:变量名}}。
 */
public class SharedStoragePage extends FormPage {

    @Override
    public void init() {
        setTitle(msg("page.shared.title"));
        setMessage(msg("page.shared.message"));
        addSection(msg("page.shared.storage"));
        addChoice(Keys.STORAGE_TYPE, msg("page.shared.type"))
                .choice("s3", msg("page.shared.type.s3"))
                .choice("fs", msg("page.shared.type.fs"))
                .defaultValue("s3");
        addTextField(Keys.STORAGE_PATH, msg("page.shared.path")).required()
                .placeholder("s3://bucket/slackerdb/").help(msg("page.shared.path.help"));
        addTextField(Keys.STORAGE_ENDPOINT, msg("page.shared.endpoint")).optional()
                .placeholder("http://minio.local:9000").help(msg("page.shared.endpoint.help")).visibleWhen(SharedStoragePage::s3);
        addTextField(Keys.STORAGE_REGION, msg("page.shared.region")).optional()
                .placeholder("us-east-1").visibleWhen(SharedStoragePage::s3);
        addPasswordField(Keys.STORAGE_ACCESS_KEY, msg("page.shared.accessKey")).optional()
                .help(msg("page.shared.secret.help")).visibleWhen(SharedStoragePage::s3);
        addPasswordField(Keys.STORAGE_SECRET_KEY, msg("page.shared.secretKey")).optional()
                .visibleWhen(SharedStoragePage::s3);
        addSection(msg("page.shared.metadata"));
        addTextField(Keys.META_URL, msg("page.shared.metaUrl")).required()
                .placeholder("postgres:dbname=ducklake host=pg.local?user=slackerdb").help(msg("page.shared.metaUrl.help"));
        addPasswordField(Keys.META_PASSWORD, msg("page.shared.metaPassword")).optional()
                .help(msg("page.shared.secret.help"));
    }

    private static boolean s3(Variables v) {
        return "s3".equals(v.getString(Keys.STORAGE_TYPE));
    }

    @Override
    public boolean isVisible() {
        Operation op = OperationPage.op(this::getString);
        return isCluster() && (op == Operation.INSTALL || op == Operation.ADD_NODES
                || op == Operation.CREATE_DATABASE || op == Operation.ALTER_DATABASE);
    }

    @Override
    public Result validate() {
        Result warning = Result.ok();
        String path = getString(Keys.STORAGE_PATH).trim();
        if ("s3".equals(getString(Keys.STORAGE_TYPE))) {
            if (!path.startsWith("s3://") || path.length() <= "s3://".length()) {
                return Result.error(Keys.STORAGE_PATH, msg("page.shared.path.s3"));
            }
            boolean ak = notBlank(getString(Keys.STORAGE_ACCESS_KEY));
            boolean sk = notBlank(getString(Keys.STORAGE_SECRET_KEY));
            if (ak != sk) {
                return Result.error(ak ? Keys.STORAGE_SECRET_KEY : Keys.STORAGE_ACCESS_KEY, msg("page.shared.keyPair"));
            }
            String ep = getString(Keys.STORAGE_ENDPOINT);
            if (notBlank(ep) && !ep.trim().matches("(https?://)?[A-Za-z0-9.\\-]+(:\\d{1,5})?/?")) {
                return Result.error(Keys.STORAGE_ENDPOINT, msg("page.shared.endpoint.bad"));
            }
        } else if (!(path.startsWith("/") || path.matches("[A-Za-z]:\\\\.*") || path.matches("\\\\\\\\[^\\\\]+\\\\.+"))) {
            return Result.error(Keys.STORAGE_PATH, msg("page.shared.path.fs"));
        } else if (isWindows() && !path.startsWith("\\\\")) {
            // Windows 服务以 LocalSystem 运行，看不到登录用户映射的盘符：共享文件系统应写 UNC 路径
            warning = Result.warn(Keys.STORAGE_PATH, msg("page.shared.path.windowsUnc", path));
        }
        String meta = getString(Keys.META_URL).trim();
        if (!meta.startsWith("postgres:") && !meta.matches("quack:[^:?]+:\\d{1,5}(\\?.*)?")) {
            return Result.error(Keys.META_URL, msg("page.shared.metaUrl.bad"));
        }
        if (meta.matches(".*[?&](password|token)=.*")) {
            return Result.error(Keys.META_URL, msg("page.shared.metaUrl.noSecret"));
        }
        return warning;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
