package org.slackerdb.poc.m0;

import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchBucketException;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * M0 S3 一致性探针：逐项验证集群方案依赖的 S3 语义，同一个程序可以对 SILO、AWS S3
 * 或其他 S3 兼容存储运行，用来比较它们之间的差异。
 *
 * <p>依赖的语义来自两处：SlackerDB 的租约（If-Match / If-None-Match 条件写），以及
 * moraine 底层的 SlateDB / object_store（If-None-Match 创建、If-Match 更新、用户元数据中的
 * put id 用于识别「写成功但响应丢失」、LIST 的强一致性）。
 *
 * <p>环境变量：S3_BUCKET（必填）、S3_ENDPOINT（AWS 留空）、AWS_REGION（默认 us-east-1）、
 * AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY、S3_PATH_STYLE（默认 true）、
 * S3_CREATE_BUCKET（true 时自动建桶）、PROBE_ROUNDS（并发竞争轮数，默认 100）。
 * SDK 自动重试被关闭，观察到的是存储的原始响应。
 */
public final class S3Conformance {

    private enum Verdict { PASS, FAIL, INFO }

    private record Result(String id, String check, String expected, String observed, Verdict verdict) { }

    private final S3Client s3;
    private final S3Client second;
    private final String bucket;
    private final String prefix;
    private final int rounds;
    private final List<Result> results = Collections.synchronizedList(new ArrayList<>());

    private S3Conformance(S3Client s3, S3Client second, String bucket, String prefix, int rounds) {
        this.s3 = s3;
        this.second = second;
        this.bucket = bucket;
        this.prefix = prefix;
        this.rounds = rounds;
    }

    public static void main(String[] args) throws Exception {
        String bucket = requireEnv("S3_BUCKET");
        int rounds = Integer.parseInt(env("PROBE_ROUNDS", "100"));
        String prefix = "m0-conformance/" + UUID.randomUUID() + "/";

        try (S3Client s3 = client(); S3Client second = client()) {
            if (Boolean.parseBoolean(env("S3_CREATE_BUCKET", "false"))) {
                try {
                    s3.headBucket(b -> b.bucket(bucket));
                } catch (NoSuchBucketException e) {
                    s3.createBucket(b -> b.bucket(bucket));
                }
            }
            S3Conformance probe = new S3Conformance(s3, second, bucket, prefix, rounds);
            System.out.println("# S3 conformance probe");
            System.out.println();
            System.out.println("- endpoint: " + env("S3_ENDPOINT", "(AWS default)"));
            System.out.println("- bucket: " + bucket + ", prefix: " + prefix);
            System.out.println("- rounds: " + rounds);
            System.out.println();
            probe.runAll();
            probe.cleanup();
            System.exit(probe.report());
        }
    }

    private void runAll() throws Exception {
        createIfAbsent();
        createWhenPresent();
        updateWithCurrentEtag();
        updateWithStaleEtag();
        updateWhenMissing();
        metadataRoundTrip();
        etagStableAcrossReads();
        conditionalGetNotModified();
        readAfterWriteFromSecondClient();
        listAfterCreate();
        createAfterDelete();
        updateRace();
        createRace();
        conditionalPutLatency();
    }

    /** C1：不存在的键，If-None-Match: * 创建成功。 */
    private void createIfAbsent() {
        String key = key("c1");
        Outcome o = put(key, "v1", "*", null, null);
        record("C1", "If-None-Match: * 创建新对象", "200，返回 ETag",
                o.describe(), o.ok() && o.etag != null);
    }

    /** C2：已存在的键，If-None-Match: * 必须失败且不覆盖。 */
    private void createWhenPresent() {
        String key = key("c2");
        put(key, "original", "*", null, null);
        Outcome o = put(key, "intruder", "*", null, null);
        String body = getBody(key);
        record("C2", "If-None-Match: * 覆盖已存在对象", "412（object_store 也接受 304），内容不变",
                o.describe() + "，内容=" + body,
                (o.status == 412 || o.status == 304) && "original".equals(body));
    }

    /** C3：If-Match 当前 ETag，更新成功且 ETag 改变。 */
    private void updateWithCurrentEtag() {
        String key = key("c3");
        Outcome first = put(key, "v1", "*", null, null);
        Outcome o = put(key, "v2", null, first.etag, null);
        record("C3", "If-Match 当前 ETag 更新", "200，新 ETag 与旧 ETag 不同",
                o.describe(), o.ok() && o.etag != null && !o.etag.equals(first.etag));
    }

    /** C4：If-Match 过期 ETag，必须失败且不覆盖。 */
    private void updateWithStaleEtag() {
        String key = key("c4");
        Outcome first = put(key, "v1", "*", null, null);
        put(key, "v2", null, first.etag, null);
        Outcome o = put(key, "stale", null, first.etag, null);
        String body = getBody(key);
        record("C4", "If-Match 过期 ETag 更新", "412，内容不变",
                o.describe() + "，内容=" + body, o.status == 412 && "v2".equals(body));
    }

    /** C5：If-Match 不存在的对象。AWS 返回 404，object_store 把它当作 412；两者都不能写入。 */
    private void updateWhenMissing() {
        String key = key("c5");
        Outcome o = put(key, "ghost", null, "\"00000000000000000000000000000000\"", null);
        boolean exists = exists(key);
        record("C5", "If-Match 不存在的对象", "404 或 412，且对象仍不存在",
                o.describe() + "，存在=" + exists, (o.status == 404 || o.status == 412) && !exists);
    }

    /** C6：条件创建时写入的用户元数据能被 HEAD 读回（SlateDB 用它识别响应丢失的写）。 */
    private void metadataRoundTrip() {
        String key = key("c6");
        String putId = UUID.randomUUID().toString();
        Outcome o = put(key, "v1", "*", null, Map.of("slatedb-put-id", putId));
        HeadObjectResponse head = s3.headObject(h -> h.bucket(bucket).key(key));
        String back = head.metadata().get("slatedb-put-id");
        record("C6", "条件创建 + 用户元数据读回", "HEAD 返回同一个 put id",
                o.describe() + "，读回=" + back, putId.equals(back));
    }

    /** C7：PUT 返回的 ETag 与 HEAD、GET 看到的一致（租约用 ETag 判断是否变化）。 */
    private void etagStableAcrossReads() {
        String key = key("c7");
        Outcome o = put(key, "v1", "*", null, null);
        String headEtag = s3.headObject(h -> h.bucket(bucket).key(key)).eTag();
        String getEtag = s3.getObjectAsBytes(g -> g.bucket(bucket).key(key)).response().eTag();
        record("C7", "PUT / HEAD / GET 的 ETag 一致", "三者相同",
                "put=" + o.etag + " head=" + headEtag + " get=" + getEtag,
                o.etag != null && o.etag.equals(headEtag) && o.etag.equals(getEtag));
    }

    /** C8：GET 带 If-None-Match 当前 ETag 返回 304（租约轮询可用它省流量）。仅记录。 */
    private void conditionalGetNotModified() {
        String key = key("c8");
        Outcome o = put(key, "v1", "*", null, null);
        int status;
        try {
            s3.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).ifNoneMatch(o.etag).build());
            status = 200;
        } catch (S3Exception e) {
            status = e.statusCode();
        }
        results.add(new Result("C8", "GET If-None-Match 当前 ETag", "304（可选优化）",
                "HTTP " + status, status == 304 ? Verdict.PASS : Verdict.INFO));
    }

    /** C9：一个客户端写入后，另一个客户端立即读到新内容（强一致读）。 */
    private void readAfterWriteFromSecondClient() {
        String key = key("c9");
        Outcome prev = put(key, "0", "*", null, null);
        int stale = 0;
        for (int i = 1; i <= rounds; i++) {
            prev = put(key, Integer.toString(i), null, prev.etag, null);
            ResponseBytes<GetObjectResponse> got = second.getObjectAsBytes(g -> g.bucket(bucket).key(key));
            if (!Integer.toString(i).equals(got.asUtf8String()) || !prev.etag.equals(got.response().eTag())) {
                stale++;
            }
        }
        record("C9", "跨客户端写后读（" + rounds + " 次）", "0 次读到旧值",
                stale + " 次读到旧值", stale == 0);
    }

    /** C10：创建后立即 LIST 能看到（SlateDB 用 LIST 找最新 manifest）。 */
    private void listAfterCreate() {
        String dir = prefix + "c10/";
        int missing = 0;
        for (int i = 0; i < rounds; i++) {
            String key = dir + String.format("%020d.manifest", i);
            put(key, "m", "*", null, null);
            String after = i == 0 ? "" : dir + String.format("%020d.manifest", i - 1);
            boolean seen = second.listObjectsV2(l -> l.bucket(bucket).prefix(dir).startAfter(after))
                    .contents().stream().anyMatch(o -> o.key().equals(key));
            if (!seen) {
                missing++;
            }
        }
        record("C10", "创建后立即 LIST（" + rounds + " 次）", "每次都能列出新对象",
                missing + " 次未列出", missing == 0);
    }

    /** C11：删除后 If-None-Match 创建成功。 */
    private void createAfterDelete() {
        String key = key("c11");
        put(key, "v1", "*", null, null);
        s3.deleteObject(d -> d.bucket(bucket).key(key));
        Outcome o = put(key, "v2", "*", null, null);
        record("C11", "删除后再条件创建", "200", o.describe(), o.ok());
    }

    /** C12：多个客户端同时用同一个 ETag 做 If-Match，每轮恰好一个成功，最终内容是赢家的。 */
    private void updateRace() throws Exception {
        int writers = 8;
        String key = key("c12");
        Outcome current = put(key, "start", "*", null, null);
        Map<Integer, AtomicInteger> loserStatus = new ConcurrentHashMap<>();
        int badRounds = 0;
        int wrongContent = 0;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            for (int r = 0; r < rounds; r++) {
                String etag = current.etag;
                CountDownLatch go = new CountDownLatch(1);
                List<Future<Outcome>> futures = new ArrayList<>();
                for (int w = 0; w < writers; w++) {
                    String payload = "r" + r + "-w" + w;
                    S3Client client = (w % 2 == 0) ? s3 : second;
                    futures.add(pool.submit(() -> {
                        go.await();
                        return put(client, key, payload, null, etag, null);
                    }));
                }
                go.countDown();
                List<Outcome> winners = new ArrayList<>();
                for (Future<Outcome> f : futures) {
                    Outcome o = f.get();
                    if (o.ok()) {
                        winners.add(o);
                    } else {
                        loserStatus.computeIfAbsent(o.status, s -> new AtomicInteger()).incrementAndGet();
                    }
                }
                if (winners.size() != 1) {
                    badRounds++;
                    current = new Outcome(200, s3.headObject(h -> h.bucket(bucket).key(key)).eTag(), null, null);
                    continue;
                }
                current = winners.get(0);
                if (!current.payload.equals(getBody(key))) {
                    wrongContent++;
                }
            }
        } finally {
            pool.shutdownNow();
        }
        record("C12", "If-Match 并发竞争（" + rounds + " 轮 × " + writers + " 个写者）",
                "每轮恰好 1 个成功，内容等于赢家",
                "多赢或无赢家的轮数=" + badRounds + "，内容不符=" + wrongContent + "，失败者状态码=" + new TreeMap<>(loserStatus),
                badRounds == 0 && wrongContent == 0);
    }

    /** C13：多个客户端同时 If-None-Match 创建同一个新键，每轮恰好一个成功。 */
    private void createRace() throws Exception {
        int writers = 8;
        Map<Integer, AtomicInteger> loserStatus = new ConcurrentHashMap<>();
        int badRounds = 0;
        int wrongContent = 0;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            for (int r = 0; r < rounds; r++) {
                String key = key("c13-" + r);
                CountDownLatch go = new CountDownLatch(1);
                List<Future<Outcome>> futures = new ArrayList<>();
                for (int w = 0; w < writers; w++) {
                    String payload = "w" + w;
                    S3Client client = (w % 2 == 0) ? s3 : second;
                    futures.add(pool.submit(() -> {
                        go.await();
                        return put(client, key, payload, "*", null, null);
                    }));
                }
                go.countDown();
                List<Outcome> winners = new ArrayList<>();
                for (Future<Outcome> f : futures) {
                    Outcome o = f.get();
                    if (o.ok()) {
                        winners.add(o);
                    } else {
                        loserStatus.computeIfAbsent(o.status, s -> new AtomicInteger()).incrementAndGet();
                    }
                }
                if (winners.size() != 1) {
                    badRounds++;
                } else if (!winners.get(0).payload.equals(getBody(key))) {
                    wrongContent++;
                }
            }
        } finally {
            pool.shutdownNow();
        }
        record("C13", "If-None-Match 并发创建（" + rounds + " 轮 × " + writers + " 个写者）",
                "每轮恰好 1 个成功，内容等于赢家",
                "多赢或无赢家的轮数=" + badRounds + "，内容不符=" + wrongContent + "，失败者状态码=" + new TreeMap<>(loserStatus),
                badRounds == 0 && wrongContent == 0);
    }

    /** C14：串行 If-Match 更新的延迟分布（租约续约的代价）。仅记录。 */
    private void conditionalPutLatency() {
        String key = key("c14");
        Outcome prev = put(key, "0", "*", null, null);
        int n = Math.max(rounds * 2, 50);
        long[] micros = new long[n];
        for (int i = 0; i < n; i++) {
            long t0 = System.nanoTime();
            prev = put(key, Integer.toString(i), null, prev.etag, null);
            micros[i] = (System.nanoTime() - t0) / 1000;
            if (!prev.ok()) {
                record("C14", "条件写延迟", "全部成功", prev.describe(), false);
                return;
            }
        }
        java.util.Arrays.sort(micros);
        results.add(new Result("C14", "串行 If-Match 更新延迟（" + n + " 次）", "记录",
                String.format("p50=%.1fms p99=%.1fms max=%.1fms",
                        micros[n / 2] / 1000.0, micros[(int) (n * 0.99)] / 1000.0, micros[n - 1] / 1000.0),
                Verdict.INFO));
    }

    private record Outcome(int status, String etag, String error, String payload) {
        boolean ok() {
            return status == 200;
        }

        String describe() {
            return error == null ? "HTTP " + status : "HTTP " + status + " " + error;
        }
    }

    private Outcome put(String key, String payload, String ifNoneMatch, String ifMatch, Map<String, String> metadata) {
        return put(s3, key, payload, ifNoneMatch, ifMatch, metadata);
    }

    private Outcome put(S3Client client, String key, String payload, String ifNoneMatch, String ifMatch,
                        Map<String, String> metadata) {
        PutObjectRequest.Builder req = PutObjectRequest.builder().bucket(bucket).key(key);
        if (ifNoneMatch != null) {
            req.ifNoneMatch(ifNoneMatch);
        }
        if (ifMatch != null) {
            req.ifMatch(ifMatch);
        }
        if (metadata != null) {
            req.metadata(metadata);
        }
        try {
            String etag = client.putObject(req.build(), RequestBody.fromString(payload)).eTag();
            return new Outcome(200, etag, null, payload);
        } catch (S3Exception e) {
            String code = e.awsErrorDetails() == null ? null : e.awsErrorDetails().errorCode();
            return new Outcome(e.statusCode(), null, code, payload);
        }
    }

    private String getBody(String key) {
        return s3.getObjectAsBytes(g -> g.bucket(bucket).key(key)).asUtf8String();
    }

    private boolean exists(String key) {
        try {
            s3.headObject(h -> h.bucket(bucket).key(key));
            return true;
        } catch (S3Exception e) {
            if (e.statusCode() == 404) {
                return false;
            }
            throw e;
        }
    }

    private String key(String name) {
        return prefix + name;
    }

    private void record(String id, String check, String expected, String observed, boolean pass) {
        results.add(new Result(id, check, expected, observed, pass ? Verdict.PASS : Verdict.FAIL));
    }

    private void cleanup() {
        try {
            String token = null;
            do {
                String t = token;
                var page = s3.listObjectsV2(l -> l.bucket(bucket).prefix(prefix).continuationToken(t));
                for (var o : page.contents()) {
                    s3.deleteObject(d -> d.bucket(bucket).key(o.key()));
                }
                token = page.nextContinuationToken();
            } while (token != null);
        } catch (S3Exception e) {
            System.err.println("cleanup failed: " + e.getMessage());
        }
    }

    private int report() {
        System.out.println("| ID | 检查项 | 期望 | 实际 | 结论 |");
        System.out.println("| --- | --- | --- | --- | --- |");
        int failures = 0;
        for (Result r : results) {
            System.out.printf("| %s | %s | %s | %s | %s |%n", r.id(), r.check(), r.expected(), r.observed(), r.verdict());
            if (r.verdict() == Verdict.FAIL) {
                failures++;
            }
        }
        System.out.println();
        System.out.println(failures == 0 ? "RESULT: PASS" : "RESULT: FAIL (" + failures + ")");
        return failures == 0 ? 0 : 1;
    }

    private static S3Client client() {
        S3ClientBuilder builder = S3Client.builder()
                .region(Region.of(env("AWS_REGION", "us-east-1")))
                .credentialsProvider(DefaultCredentialsProvider.builder().build())
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(2))
                        .socketTimeout(Duration.ofSeconds(5)))
                .overrideConfiguration(o -> o.retryStrategy(AwsRetryStrategy.doNotRetry()))
                // 新版 SDK 默认附带 CRC 校验头，部分 S3 兼容存储不支持；只在必需时计算。
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
        String endpoint = System.getenv("S3_ENDPOINT");
        if (endpoint != null && !endpoint.isBlank()) {
            builder.endpointOverride(URI.create(endpoint));
        }
        builder.forcePathStyle(Boolean.parseBoolean(env("S3_PATH_STYLE", "true")));
        return builder.build();
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    private static String requireEnv(String name) {
        String v = System.getenv(name);
        if (v == null || v.isBlank()) {
            throw new IllegalArgumentException("missing environment variable " + name);
        }
        return v;
    }
}
