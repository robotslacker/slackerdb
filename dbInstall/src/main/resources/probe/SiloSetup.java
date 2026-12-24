import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Run by the SlackerDB installer on every cluster node with the node's own JDK after silo was started:
 * waits until the silo cluster can be written to and creates the buckets that do not exist yet.
 *
 *   java SiloSetup.java <endpoint> <timeout seconds> <bucket,bucket>
 *
 * Credentials come from SILO_USER and SILO_PASSWORD. Prints SILO_OK on success.
 */
public class SiloSetup {

    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();

    public static void main(String[] a) throws Exception {
        String endpoint = a[0];
        long deadline = System.nanoTime() + Duration.ofSeconds(Long.parseLong(a[1])).toNanos();
        String last = retry(deadline, () -> {
            int code = HTTP.send(HttpRequest.newBuilder(URI.create(endpoint + "/minio/health/cluster"))
                    .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            return code == 200 ? null : "not ready, HTTP " + code + " (not enough drives online)";
        });
        if (last != null) {
            fail("cluster " + endpoint + ": " + last);
        }
        for (String bucket : a[2].split(",")) {
            // several nodes create the bucket at the same time: "already owned by you" is fine, other conflicts are retried
            last = retry(deadline, () -> {
                HttpResponse<String> r = signed("PUT", endpoint, "/" + bucket);
                if (r.statusCode() == 200 || r.body().contains("BucketAlreadyOwnedByYou")) {
                    return null;
                }
                String text = "HTTP " + r.statusCode() + " " + r.body();
                if (r.statusCode() == 400 || r.statusCode() == 403) {
                    fail("bucket " + bucket + ": " + text);
                }
                return text;
            });
            if (last != null) {
                fail("bucket " + bucket + ": " + last);
            }
        }
        System.out.println("SILO_OK");
    }

    interface Attempt {
        /** null when done, otherwise the reason to try again */
        String run() throws Exception;
    }

    static String retry(long deadline, Attempt body) throws Exception {
        while (true) {
            String why;
            try {
                why = body.run();
            } catch (java.io.IOException e) {
                why = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            }
            if (why == null || System.nanoTime() > deadline) {
                return why;
            }
            Thread.sleep(1000);
        }
    }

    static void fail(String message) {
        System.out.println("SILO_FAILED " + message);
        System.exit(1);
    }

    /** AWS signature version 4, empty body. */
    static HttpResponse<String> signed(String method, String endpoint, String path) throws Exception {
        URI uri = URI.create(endpoint + path);
        String time = ZonedDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"));
        String scope = time.substring(0, 8) + "/us-east-1/s3/aws4_request";
        String host = uri.getRawAuthority().replaceFirst(":80$", "");
        String empty = hex(MessageDigest.getInstance("SHA-256").digest(new byte[0]));
        String headers = "host;x-amz-content-sha256;x-amz-date";
        String request = method + "\n" + path + "\n\nhost:" + host + "\nx-amz-content-sha256:" + empty + "\nx-amz-date:" + time
                + "\n\n" + headers + "\n" + empty;
        String toSign = "AWS4-HMAC-SHA256\n" + time + "\n" + scope + "\n"
                + hex(MessageDigest.getInstance("SHA-256").digest(request.getBytes(StandardCharsets.UTF_8)));
        byte[] key = ("AWS4" + System.getenv("SILO_PASSWORD")).getBytes(StandardCharsets.UTF_8);
        for (String part : scope.split("/")) {
            key = hmac(key, part);
        }
        return HTTP.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
                .method(method, HttpRequest.BodyPublishers.noBody())
                .header("x-amz-content-sha256", empty).header("x-amz-date", time)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + System.getenv("SILO_USER") + "/" + scope
                        + ", SignedHeaders=" + headers + ", Signature=" + hex(hmac(key, toSign)))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    static byte[] hmac(byte[] key, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    }

    static String hex(byte[] b) {
        return HexFormat.of().formatHex(b);
    }
}
