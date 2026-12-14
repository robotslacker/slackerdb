package org.slackerdb.dbmoraine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** {@code ducklake_path} 前面的 S3 区域与地址。 */
class S3DataPathTest {

    @Test
    void a_region_and_an_endpoint_in_front_of_the_bucket() {
        S3DataPath p = S3DataPath.parse("us-east-1:http://s3-host:9000/my-bucket/prod/data/");
        assertEquals(new S3DataPath("us-east-1", "http://s3-host:9000", "s3://my-bucket/prod/data/"), p);
        assertEquals("https://s3.example.com",
                S3DataPath.parse("cn-north-1:https://s3.example.com/b/x").endpoint());
    }

    @Test
    void a_region_alone_means_aws() {
        assertEquals(new S3DataPath("eu-west-1", "", "s3://b/data/"), S3DataPath.parse("eu-west-1:s3://b/data/"));
    }

    @Test
    void other_paths_are_kept_as_they_are() {
        for (String path : new String[]{"", "s3://b/data/", "/data/lake", "C:\\data\\lake", "C:/data/lake",
                "file:///data/lake"}) {
            S3DataPath p = S3DataPath.parse(path);
            assertEquals(path, p.dataPath(), path);
            assertFalse(p.hasRegion(), path);
            assertEquals("us-east-1", p.regionOrDefault(), path);
        }
        assertEquals("", S3DataPath.parse(null).dataPath());
    }

    @Test
    void the_rest_port_is_read_from_the_moraine_query_string() {
        assertEquals(18432, Moraine.restPort("moraine:s3://b/lake?rest_port=18432"));
        assertEquals(18432, Moraine.restPort("ducklake:moraine:s3://b/lake?a=1&rest_port=18432"));
        assertEquals(0, Moraine.restPort("moraine:s3://b/lake"));
        assertEquals(-1, Moraine.restPort("moraine:s3://b/lake?rest_port=x"));
        assertEquals("moraine:s3://b/lake", Moraine.withoutQuery("ducklake:moraine:s3://b/lake?rest_port=1"));
    }
}
