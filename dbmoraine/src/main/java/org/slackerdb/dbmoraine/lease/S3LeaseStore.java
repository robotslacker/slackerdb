package org.slackerdb.dbmoraine.lease;

import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.DefaultRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.PutObjectResponse;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * S3 上的租约对象。条件写用 If-None-Match / If-Match；SDK 重试关闭，所有失败原样交给
 * {@link LeaseManager} 判断。
 *
 * <p>与 AWS S3 的差异（docs/CLUSTER-POC-DESIGN.md「S3 兼容存储与 AWS S3 的差异」）：
 * 412、If-Match 时对象不存在的 404、并发条件写的 409 都归为确定的 {@link WriteOutcome.Conflict}；
 * 其余错误（超时、5xx、503 SlowDown、连接失败）归为 {@link WriteOutcome.Unknown}。
 * 请求校验和只在必需时计算，以兼容不支持新校验和头的存储。
 */
public final class S3LeaseStore implements LeaseStore, AutoCloseable {

    /** 建客户端的方法；为空时 {@link #reconnect()} 不做任何事。 */
    private final Supplier<S3Client> factory;
    private final String bucket;
    private final String key;
    private volatile S3Client s3;

    /** 使用给定的客户端；{@link #reconnect()} 不做任何事。 */
    public S3LeaseStore(S3Client s3, String bucket, String key) {
        this(null, Objects.requireNonNull(s3, "s3"), bucket, key);
    }

    /** 用 {@code factory} 建客户端；{@link #reconnect()} 时再建一个新的。 */
    public S3LeaseStore(Supplier<S3Client> factory, String bucket, String key) {
        this(Objects.requireNonNull(factory, "factory"), factory.get(), bucket, key);
    }

    private S3LeaseStore(Supplier<S3Client> factory, S3Client s3, String bucket, String key) {
        this.factory = factory;
        this.s3 = s3;
        this.bucket = Objects.requireNonNull(bucket, "bucket");
        this.key = Objects.requireNonNull(key, "key");
    }

    /**
     * 换一个新建的客户端，再关闭旧的。正在旧客户端上进行的请求会失败（关闭后的客户端抛
     * {@code RejectedExecutionException}），按读失败或「结果未知」处理，与超时没有区别。
     */
    @Override
    public void reconnect() {
        if (factory == null) {
            return;
        }
        S3Client fresh = factory.get();
        S3Client old = s3;
        s3 = fresh;
        old.close();
    }

    /**
     * 构造一个适合租约使用的客户端：不重试，单次请求超时 {@code requestTimeout}。
     * {@code endpoint} 为空时使用 AWS 默认端点；非空时使用 path-style 访问。
     */
    public static S3Client client(String endpoint, String region, String accessKey, String secretKey,
                                  Duration requestTimeout) {
        var builder = S3Client.builder()
                .region(Region.of(region))
                .credentialsProvider(accessKey == null || accessKey.isEmpty() || secretKey == null || secretKey.isEmpty()
                        // 没有凭据（如不需要认证的内网 S3）：不签名；需要认证时由存储拒绝
                        ? AnonymousCredentialsProvider.create()
                        : StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(requestTimeout)
                        .socketTimeout(requestTimeout))
                .overrideConfiguration(c -> c
                        .retryStrategy(DefaultRetryStrategy.doNotRetry())
                        .apiCallTimeout(requestTimeout)
                        .apiCallAttemptTimeout(requestTimeout))
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
        if (endpoint != null && !endpoint.isEmpty()) {
            builder.endpointOverride(URI.create(endpoint)).forcePathStyle(true);
        }
        return builder.build();
    }

    @Override
    public Optional<VersionedLease> read() throws LeaseStoreException {
        ResponseBytes<GetObjectResponse> bytes;
        try {
            bytes = s3.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build());
        } catch (NoSuchKeyException e) {
            return Optional.empty();
        } catch (RuntimeException e) {
            // SdkException，以及请求途中客户端被 reconnect() 关闭时的 RejectedExecutionException 等
            throw new LeaseStoreException("cannot read s3://" + bucket + "/" + key, e);
        }
        LeaseRecord record;
        try {
            record = LeaseRecord.fromBytes(bytes.asByteArray());
        } catch (IllegalArgumentException e) {
            throw new LeaseStoreException("lease object s3://" + bucket + "/" + key + " is malformed", e);
        }
        return Optional.of(new VersionedLease(record, bytes.response().eTag()));
    }

    @Override
    public WriteOutcome create(LeaseRecord record) {
        return put(PutObjectRequest.builder().bucket(bucket).key(key)
                .contentType("application/json").ifNoneMatch("*").build(), record);
    }

    @Override
    public WriteOutcome replace(LeaseRecord record, String expectedEtag) {
        return put(PutObjectRequest.builder().bucket(bucket).key(key)
                .contentType("application/json").ifMatch(expectedEtag).build(), record);
    }

    private WriteOutcome put(PutObjectRequest request, LeaseRecord record) {
        try {
            PutObjectResponse response = s3.putObject(request, RequestBody.fromBytes(record.toBytes()));
            if (response.eTag() == null) {
                return new WriteOutcome.Unknown(new IllegalStateException("PUT returned no ETag"));
            }
            return new WriteOutcome.Written(response.eTag());
        } catch (S3Exception e) {
            int status = e.statusCode();
            if (status == 412 || status == 409 || status == 404) {
                return new WriteOutcome.Conflict(status + " " + errorCode(e));
            }
            return new WriteOutcome.Unknown(e);
        } catch (RuntimeException e) {
            // SdkException，以及请求途中客户端被 reconnect() 关闭时的 RejectedExecutionException 等
            return new WriteOutcome.Unknown(e);
        }
    }

    private static String errorCode(S3Exception e) {
        return e.awsErrorDetails() == null ? "" : String.valueOf(e.awsErrorDetails().errorCode());
    }

    @Override
    public void close() {
        s3.close();
    }
}
