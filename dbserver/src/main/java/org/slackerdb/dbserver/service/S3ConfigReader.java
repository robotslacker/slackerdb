package org.slackerdb.dbserver.service;

import org.slackerdb.dbmoraine.S3DataPath;
import org.slackerdb.dbmoraine.lease.S3LeaseStore;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 从 S3 读取配置文件（{@code data_service_schema}、{@code mcp_config}）；保存接口经 {@link ConfigLocation} 写回。
 *
 * <p>位置的写法与 {@code ducklake_path} 相同：</p>
 * <ul>
 *   <li>{@code s3://bucket/key}：端点与区域沿用 {@code ducklake_path}（它写了 {@code <region>:<endpoint>/...} 时），
 *       否则用 AWS 默认端点和 {@value S3DataPath#DEFAULT_REGION}；</li>
 *   <li>{@code <region>:http(s)://host[:port]/bucket/key}：显式指定端点和区域。</li>
 * </ul>
 *
 * <p>与本地路径一样，位置可以是单个对象，也可以是一个「目录」（前缀）：以 {@code /} 结尾，或者没有同名对象时，
 * 读取这个前缀下一层中名字被接受的对象，按名字排序。凭据只从环境变量 {@code AWS_ACCESS_KEY_ID} /
 * {@code AWS_SECRET_ACCESS_KEY} 读取；没有时不签名，需要认证的存储会拒绝访问。</p>
 */
public final class S3ConfigReader {

    /** 读到的一个对象：{@code name} 是对象名（最后一个 {@code /} 之后），{@code location} 是完整的 {@code s3://} 地址。 */
    public record Source(String name, String location, String content) {
    }

    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private S3ConfigReader() {
    }

    /** 这个位置是否在 S3 上（{@code s3://...} 或 {@code <region>:<endpoint>/<bucket>/...}）。 */
    public static boolean isS3(String location) {
        return location != null && S3DataPath.parse(location.trim()).dataPath().startsWith("s3://");
    }

    /**
     * 读取位置上的配置文件。
     *
     * @param accept 「目录」时用来挑选对象名；单个对象不经过它
     * @return 读到的文件；位置上什么都没有时返回 {@code null}
     * @throws IOException 访问 S3 失败（连不上、拒绝访问等）
     */
    public static List<Source> read(String location, String ducklakePath, Predicate<String> accept) throws IOException {
        return read(location, ducklakePath, accept, System.getenv());
    }

    /** 解析后的 S3 位置：桶、键（可能为空或以 {@code /} 结尾），以及要用的端点与区域。 */
    record Target(String bucket, String key, String endpoint, String region) {
        String url(String k) {
            return "s3://" + bucket + "/" + k;
        }

        /** 把位置当作「目录」时的前缀：空，或以 {@code /} 结尾。 */
        String directoryPrefix() {
            return key.isEmpty() || key.endsWith("/") ? key : key + "/";
        }
    }

    static Target target(String location, String ducklakePath) throws IOException {
        S3DataPath path = S3DataPath.parse(location.trim());
        if (path.endpoint().isEmpty() && !path.hasRegion() && ducklakePath != null) {
            // 只写了 s3://：和数据湖在同一个存储上时不必再写一遍端点
            S3DataPath lake = S3DataPath.parse(ducklakePath.trim());
            if (lake.dataPath().startsWith("s3://")) {
                path = new S3DataPath(lake.region(), lake.endpoint(), path.dataPath());
            }
        }
        String rest = path.dataPath().substring("s3://".length());
        int slash = rest.indexOf('/');
        String bucket = slash < 0 ? rest : rest.substring(0, slash);
        String key = slash < 0 ? "" : rest.substring(slash + 1);
        if (bucket.isEmpty()) {
            throw new IOException("[" + location + "] does not name a bucket");
        }
        return new Target(bucket, key, path.endpoint(), path.regionOrDefault());
    }

    static S3Client client(Target target, Map<String, String> env) {
        return S3LeaseStore.client(target.endpoint(), target.region(),
                env.getOrDefault("AWS_ACCESS_KEY_ID", ""), env.getOrDefault("AWS_SECRET_ACCESS_KEY", ""), TIMEOUT);
    }

    static List<Source> read(String location, String ducklakePath, Predicate<String> accept,
                             Map<String, String> env) throws IOException {
        Target target = target(location, ducklakePath);
        String bucket = target.bucket();
        String key = target.key();
        try (S3Client s3 = client(target, env)) {
            String prefix = key;
            if (!key.isEmpty() && !key.endsWith("/")) {
                String content = get(s3, bucket, key);
                if (content != null) {
                    return List.of(new Source(nameOf(key), "s3://" + bucket + "/" + key, content));
                }
                prefix = key + "/";
            }
            return list(s3, bucket, prefix, accept);
        } catch (SdkException e) {
            throw new IOException("cannot read [" + location + "] from S3: " + e.getMessage(), e);
        }
    }

    private static List<Source> list(S3Client s3, String bucket, String prefix, Predicate<String> accept) {
        List<String> keys = new ArrayList<>();
        boolean anything = false;
        String token = null;
        do {
            ListObjectsV2Response page = s3.listObjectsV2(ListObjectsV2Request.builder()
                    .bucket(bucket).prefix(prefix).delimiter("/").continuationToken(token).build());
            anything |= !page.contents().isEmpty() || !page.commonPrefixes().isEmpty();
            for (S3Object object : page.contents()) {
                String name = nameOf(object.key());
                if (!name.isEmpty() && accept.test(name)) {
                    keys.add(object.key());
                }
            }
            token = Boolean.TRUE.equals(page.isTruncated()) ? page.nextContinuationToken() : null;
        } while (token != null);
        if (!anything) {
            return null;
        }
        keys.sort(Comparator.comparing(S3ConfigReader::nameOf));
        List<Source> sources = new ArrayList<>(keys.size());
        for (String key : keys) {
            String content = get(s3, bucket, key);
            if (content != null) {
                sources.add(new Source(nameOf(key), "s3://" + bucket + "/" + key, content));
            }
        }
        return sources;
    }

    /** 前缀下有没有任何东西（对象或下一层的前缀）。 */
    static boolean hasAnything(S3Client s3, String bucket, String prefix) {
        ListObjectsV2Response page = s3.listObjectsV2(ListObjectsV2Request.builder()
                .bucket(bucket).prefix(prefix).delimiter("/").maxKeys(1).build());
        return !page.contents().isEmpty() || !page.commonPrefixes().isEmpty();
    }

    static void put(S3Client s3, String bucket, String key, String content) {
        s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key).contentType("application/json").build(),
                RequestBody.fromString(content, StandardCharsets.UTF_8));
    }

    /** 对象内容；不存在时返回 {@code null}。 */
    static String get(S3Client s3, String bucket, String key) {
        try {
            return s3.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build())
                    .asString(StandardCharsets.UTF_8);
        } catch (NoSuchKeyException e) {
            return null;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return null;
            }
            throw e;
        }
    }

    private static String nameOf(String key) {
        return key.substring(key.lastIndexOf('/') + 1);
    }
}
