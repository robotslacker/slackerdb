package org.slackerdb.dbmoraine;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * {@code ducklake_path} 的解析结果。S3 兼容存储的区域与地址写在路径前面：
 *
 * <ul>
 *   <li>{@code us-east-1:http://s3-host:9000/my-bucket/prod/data/}：区域 {@code us-east-1}，
 *       地址 {@code http://s3-host:9000}（路径风格），数据路径 {@code s3://my-bucket/prod/data/}；</li>
 *   <li>{@code us-east-1:s3://my-bucket/prod/data/}：AWS S3，只写区域；</li>
 *   <li>其他写法（{@code s3://...}、本地路径、空）原样作为数据路径，区域与地址为空。</li>
 * </ul>
 *
 * @param region   区域；没有写时为空串
 * @param endpoint S3 兼容存储地址（含协议，不含路径）；AWS 或没有写时为空串
 * @param dataPath 交给 DuckLake 的 {@code DATA_PATH}
 */
public record S3DataPath(String region, String endpoint, String dataPath) {

    /** 没有写区域时使用的区域。 */
    public static final String DEFAULT_REGION = "us-east-1";

    private static final Pattern WITH_ENDPOINT =
            Pattern.compile("([A-Za-z0-9][A-Za-z0-9-]*):(https?://[^/]+)/(.*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern AWS = Pattern.compile("([A-Za-z0-9][A-Za-z0-9-]*):(s3://.*)", Pattern.CASE_INSENSITIVE);

    public static S3DataPath parse(String ducklakePath) {
        String path = ducklakePath == null ? "" : ducklakePath.trim();
        Matcher m = WITH_ENDPOINT.matcher(path);
        if (m.matches()) {
            return new S3DataPath(m.group(1), m.group(2), "s3://" + m.group(3));
        }
        m = AWS.matcher(path);
        if (m.matches()) {
            return new S3DataPath(m.group(1), "", m.group(2));
        }
        return new S3DataPath("", "", path);
    }

    /** 交给 DuckLake 的数据路径：去掉区域与地址。 */
    public static String dataPathOf(String ducklakePath) {
        return parse(ducklakePath).dataPath();
    }

    /** 路径前面写了区域（以及地址）。 */
    public boolean hasRegion() {
        return !region.isEmpty();
    }

    /** 区域；没有写时为 {@value #DEFAULT_REGION}。 */
    public String regionOrDefault() {
        return region.isEmpty() ? DEFAULT_REGION : region;
    }
}
