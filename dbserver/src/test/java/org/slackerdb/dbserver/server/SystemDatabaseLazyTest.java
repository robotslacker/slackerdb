package org.slackerdb.dbserver.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.dbserver.configuration.ServerConfiguration;
import org.slackerdb.dbserver.test.EncryptKeyTest;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 系统库懒加载：没有写入就没有文件；第一次保存定义时创建；重启后直接挂载。 */
class SystemDatabaseLazyTest {

    private static final String KEY_PROPERTY = "SLACKERDB_LAZYDB_KEY";

    @TempDir
    Path dir;

    private DBInstance start(boolean encrypted) throws Exception {
        ServerConfiguration cfg = new ServerConfiguration();
        cfg.setPort(0);
        cfg.setPortX(0);
        cfg.setData("lazydb");
        cfg.setData_dir(dir.toString());
        cfg.setDataEncrypt(encrypted);
        cfg.setLog_level("WARN");
        DBInstance instance = new DBInstance(cfg);
        instance.start();
        return instance;
    }

    private static HttpResponse<String> send(DBInstance instance, String method, String path, String body)
            throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + instance.serverConfiguration.getPortX() + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private void createdByFirstWriteOnly(boolean encrypted) throws Exception {
        Path file = dir.resolve("lazydb.sysaux.db");
        DBInstance instance = start(encrypted);
        try {
            HttpResponse<String> list = send(instance, "GET", "/definitions/dashboards", null);
            assertEquals(200, list.statusCode());
            assertEquals("{\"items\":[]}", list.body());
            assertEquals(404, send(instance, "GET", "/definitions/dashboards/d1", null).statusCode());
            assertEquals(404, send(instance, "PUT", "/definitions/dashboards/d1", "{\"name\":\"n\"}").statusCode());
            assertEquals(404, send(instance, "DELETE", "/definitions/dashboards/d1", null).statusCode());
            assertEquals(400, send(instance, "POST", "/definitions/dashboards", "{\"id\":\"d1\"}").statusCode());
            assertFalse(instance.isSystemDatabaseAttached());
            assertFalse(Files.exists(file), "reads and rejected writes must not create the system database");

            assertEquals(201, send(instance, "POST", "/definitions/dashboards",
                    "{\"id\":\"d1\",\"name\":\"n\"}").statusCode());
            assertTrue(Files.exists(file));
            assertEquals(200, send(instance, "GET", "/definitions/dashboards/d1", null).statusCode());
        } finally {
            instance.stop();
        }

        instance = start(encrypted);
        try {
            assertTrue(instance.isSystemDatabaseAttached(), "an existing file is mounted at startup");
            assertEquals(200, send(instance, "GET", "/definitions/dashboards/d1", null).statusCode());
        } finally {
            instance.stop();
        }
    }

    @Test
    void plain() throws Exception {
        createdByFirstWriteOnly(false);
    }

    @Test
    void encrypted() throws Exception {
        assumeTrue(EncryptKeyTest.httpfsInstalled(), "the httpfs extension is not installed in DuckDB's extension directory");
        System.setProperty(KEY_PROPERTY, "k'ey");
        try {
            createdByFirstWriteOnly(true);
        } finally {
            System.clearProperty(KEY_PROPERTY);
        }
    }

    @Test
    void pluginFileDetection() throws Exception {
        assertFalse(DBInstanceX.pluginFileExists("", "scheduler"));
        assertFalse(DBInstanceX.pluginFileExists(dir.resolve("missing").toString(), "scheduler"));
        assertFalse(DBInstanceX.pluginFileExists(dir.toString(), "scheduler"));
        Files.createFile(dir.resolve("SlackerDB-Plugin-Scheduler-0.2.4.jar"));
        assertTrue(DBInstanceX.pluginFileExists(dir.toString(), "scheduler"));
        assertFalse(DBInstanceX.pluginFileExists(dir.toString(), "dbsyncer"));
    }
}
