package org.slackerdb.dbserver.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.service.S3ConfigReader;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 从 S3 读取 data_service_schema / mcp_config。
 *
 * <p>S3 由 {@link FakeS3} 冒充，请求由真实的 AWS SDK 发出。</p>
 */
class S3ConfigReaderTest {

    private static FakeS3 s3;
    private static String endpoint;

    @BeforeAll
    static void start() throws IOException {
        s3 = new FakeS3();
        s3.objects.put("conf/one.service", "[{\"serviceName\":\"one\"}]");
        s3.objects.put("conf/services/b.service", "B");
        s3.objects.put("conf/services/a.service", "A");
        s3.objects.put("conf/services/readme.txt", "not a service");
        s3.objects.put("conf/services/nested/c.service", "C");
        s3.objects.put("secret/x.service", "X");
        endpoint = s3.endpoint;
    }

    @AfterAll
    static void stop() {
        s3.close();
    }

    private static String at(String key) {
        return s3.at(key);
    }

    private static List<String> names(List<S3ConfigReader.Source> sources) {
        return sources.stream().map(S3ConfigReader.Source::name).toList();
    }

    @Test
    void recognises_s3_locations() {
        assertTrue(S3ConfigReader.isS3("s3://lake/conf/"));
        assertTrue(S3ConfigReader.isS3("us-east-1:http://minio:9000/lake/conf/"));
        assertTrue(S3ConfigReader.isS3("eu-west-1:s3://lake/conf/x.service"));
        assertFalse(S3ConfigReader.isS3("/opt/conf/x.service"));
        assertFalse(S3ConfigReader.isS3("C:\\conf\\x.service"));
        assertFalse(S3ConfigReader.isS3("conf/services"));
        assertFalse(S3ConfigReader.isS3(""));
    }

    @Test
    void a_single_object_is_read_whatever_its_name() throws IOException {
        List<S3ConfigReader.Source> sources = S3ConfigReader.read(at("conf/one.service"), "", name -> false);
        assertEquals(1, sources.size());
        assertEquals("one.service", sources.get(0).name());
        assertEquals("s3://lake/conf/one.service", sources.get(0).location());
        assertEquals("[{\"serviceName\":\"one\"}]", sources.get(0).content());
    }

    @Test
    void a_prefix_reads_the_accepted_objects_one_level_down_sorted_by_name() throws IOException {
        List<S3ConfigReader.Source> sources = S3ConfigReader.read(at("conf/services/"), "",
                name -> name.endsWith(".service"));
        assertEquals(List.of("a.service", "b.service"), names(sources));
        assertEquals("A", sources.get(0).content());
    }

    @Test
    void a_key_with_no_object_is_read_as_a_prefix() throws IOException {
        List<S3ConfigReader.Source> sources = S3ConfigReader.read(at("conf/services"), "",
                name -> name.endsWith(".service"));
        assertEquals(List.of("a.service", "b.service"), names(sources));
    }

    @Test
    void a_prefix_with_no_accepted_object_is_empty_and_a_missing_one_is_null() throws IOException {
        assertEquals(List.of(), S3ConfigReader.read(at("conf/services/nested/"), "", name -> name.endsWith(".mcp")));
        assertNull(S3ConfigReader.read(at("nothing/here"), "", name -> true));
    }

    @Test
    void a_plain_s3_location_uses_the_endpoint_of_ducklake_path() throws IOException {
        List<S3ConfigReader.Source> sources = S3ConfigReader.read("s3://lake/conf/one.service",
                "us-east-1:" + endpoint + "/lake/data/", name -> true);
        assertEquals(List.of("one.service"), names(sources));
    }

    @Test
    void an_access_error_is_an_io_exception_that_names_the_location() {
        IOException e = assertThrows(IOException.class,
                () -> S3ConfigReader.read(at("secret/x.service"), "", name -> true));
        assertTrue(e.getMessage().contains("secret/x.service"), e.getMessage());
    }
}
