package org.slackerdb.dbserver.test;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbserver.service.S3ConfigReader;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 从 S3 读取 data_service_schema / mcp_config。
 *
 * <p>用 JDK 的 {@link HttpServer} 冒充一个 path-style 的 S3（只实现 GetObject 与 ListObjectsV2），
 * 请求由真实的 AWS SDK 发出。</p>
 */
class S3ConfigReaderTest {

    private static final Map<String, String> OBJECTS = new TreeMap<>();
    private static HttpServer s3;
    private static String endpoint;

    @BeforeAll
    static void start() throws IOException {
        OBJECTS.put("conf/one.service", "[{\"serviceName\":\"one\"}]");
        OBJECTS.put("conf/services/b.service", "B");
        OBJECTS.put("conf/services/a.service", "A");
        OBJECTS.put("conf/services/readme.txt", "not a service");
        OBJECTS.put("conf/services/nested/c.service", "C");
        OBJECTS.put("secret/x.service", "X");
        s3 = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        s3.createContext("/", S3ConfigReaderTest::handle);
        s3.start();
        endpoint = "http://127.0.0.1:" + s3.getAddress().getPort();
    }

    @AfterAll
    static void stop() {
        s3.stop(0);
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getRawPath();
        String[] parts = path.substring(1).split("/", 2);
        String bucket = parts[0];
        String key = parts.length > 1 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
        if (!"lake".equals(bucket)) {
            respond(exchange, 404, error("NoSuchBucket"));
            return;
        }
        if (key.startsWith("secret/")) {
            respond(exchange, 403, error("AccessDenied"));
            return;
        }
        Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
        if (key.isEmpty() && "2".equals(query.get("list-type"))) {
            String prefix = query.getOrDefault("prefix", "");
            if (prefix.startsWith("secret/")) {
                respond(exchange, 403, error("AccessDenied"));
                return;
            }
            StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                    + "<ListBucketResult><Name>lake</Name><Prefix>" + prefix + "</Prefix><IsTruncated>false</IsTruncated>");
            TreeSet<String> folders = new TreeSet<>();
            for (String k : OBJECTS.keySet()) {
                if (!k.startsWith(prefix)) {
                    continue;
                }
                String rest = k.substring(prefix.length());
                int slash = rest.indexOf('/');
                if (slash >= 0) {
                    folders.add(prefix + rest.substring(0, slash + 1));
                } else {
                    xml.append("<Contents><Key>").append(k).append("</Key><Size>1</Size></Contents>");
                }
            }
            for (String folder : folders) {
                xml.append("<CommonPrefixes><Prefix>").append(folder).append("</Prefix></CommonPrefixes>");
            }
            respond(exchange, 200, xml.append("</ListBucketResult>").toString());
            return;
        }
        String content = OBJECTS.get(key);
        if (content == null) {
            respond(exchange, 404, error("NoSuchKey"));
        } else {
            respond(exchange, 200, content);
        }
    }

    private static String error(String code) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>" + code + "</Code><Message>" + code
                + "</Message></Error>";
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> map = new HashMap<>();
        if (raw != null) {
            for (String pair : raw.split("&")) {
                int eq = pair.indexOf('=');
                String name = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                map.put(name, eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return map;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String at(String key) {
        return "us-east-1:" + endpoint + "/lake/" + key;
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
