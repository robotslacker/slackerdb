package org.slackerdb.dbserver.service;

import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Map;

/**
 * 保存接口写回 {@code data_service_schema} / {@code mcp_config} 的目标：本地的文件或目录，或 S3 上的对象或前缀。
 *
 * <p>与启动时的读取规则一致：</p>
 * <ul>
 *   <li>本地：已有的文件是 {@link Kind#FILE}，已有的目录是 {@link Kind#DIRECTORY}，其余是 {@link Kind#MISSING}；</li>
 *   <li>S3：有同名对象是 {@link Kind#FILE}；以 {@code /} 结尾、或前缀下已有东西是 {@link Kind#DIRECTORY}
 *       （S3 没有真正的目录，以 {@code /} 结尾的空前缀也算）；其余是 {@link Kind#MISSING}。</li>
 * </ul>
 *
 * <p>目录里的文件用 {@code child} 指名（例如 {@code <category>.service}）。一个实例只在一个请求里使用，用完关闭。</p>
 */
abstract class ConfigLocation implements AutoCloseable {

    enum Kind { FILE, DIRECTORY, MISSING }

    static ConfigLocation of(String location, String ducklakePath) throws IOException {
        return of(location, ducklakePath, System.getenv());
    }

    static ConfigLocation of(String location, String ducklakePath, Map<String, String> env) throws IOException {
        return S3ConfigReader.isS3(location)
                ? new S3(S3ConfigReader.target(location, ducklakePath), env)
                : new Local(new File(location.trim()));
    }

    abstract Kind kind() throws IOException;

    /** 位置本身（单个文件）的内容；不存在或为空时返回 {@code null}。 */
    abstract String read() throws IOException;

    /** 目录里一个文件的内容；不存在或为空时返回 {@code null}。 */
    abstract String read(String child) throws IOException;

    /** 写位置本身（单个文件）；不存在时创建。 */
    abstract void write(String content) throws IOException;

    /** 写目录里的一个文件；不存在时创建。 */
    abstract void write(String child, String content) throws IOException;

    /** 显示给用户的路径（本地是绝对路径，S3 是 {@code s3://} 地址）。 */
    abstract String path();

    abstract String path(String child);

    @Override
    public void close() {
    }

    private static final class Local extends ConfigLocation {
        private final File file;

        Local(File file) {
            this.file = file;
        }

        @Override
        Kind kind() {
            return file.isFile() ? Kind.FILE : file.isDirectory() ? Kind.DIRECTORY : Kind.MISSING;
        }

        @Override
        String read() throws IOException {
            return read(file);
        }

        @Override
        String read(String child) throws IOException {
            return read(new File(file, child));
        }

        private static String read(File f) throws IOException {
            if (!f.isFile() || f.length() == 0) {
                return null;
            }
            return Files.readString(f.toPath(), StandardCharsets.UTF_8);
        }

        @Override
        void write(String content) throws IOException {
            File parent = file.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.exists()) {
                var ignored = parent.mkdirs();
            }
            Files.writeString(file.toPath(), content, StandardCharsets.UTF_8);
        }

        @Override
        void write(String child, String content) throws IOException {
            Files.writeString(new File(file, child).toPath(), content, StandardCharsets.UTF_8);
        }

        @Override
        String path() {
            return file.getAbsolutePath();
        }

        @Override
        String path(String child) {
            return new File(file, child).getAbsolutePath();
        }
    }

    private static final class S3 extends ConfigLocation {
        private final S3ConfigReader.Target target;
        private final Map<String, String> env;
        private S3Client client;
        private Kind kind;

        S3(S3ConfigReader.Target target, Map<String, String> env) {
            this.target = target;
            this.env = env;
        }

        private S3Client s3() {
            if (client == null) {
                client = S3ConfigReader.client(target, env);
            }
            return client;
        }

        @Override
        Kind kind() throws IOException {
            if (kind == null) {
                kind = call(() -> {
                    String key = target.key();
                    if (key.isEmpty() || key.endsWith("/")) {
                        return Kind.DIRECTORY;
                    }
                    if (S3ConfigReader.get(s3(), target.bucket(), key) != null) {
                        return Kind.FILE;
                    }
                    return S3ConfigReader.hasAnything(s3(), target.bucket(), key + "/") ? Kind.DIRECTORY : Kind.MISSING;
                });
            }
            return kind;
        }

        @Override
        String read() throws IOException {
            return blankToNull(call(() -> S3ConfigReader.get(s3(), target.bucket(), target.key())));
        }

        @Override
        String read(String child) throws IOException {
            return blankToNull(call(() -> S3ConfigReader.get(s3(), target.bucket(), target.directoryPrefix() + child)));
        }

        @Override
        void write(String content) throws IOException {
            call(() -> {
                S3ConfigReader.put(s3(), target.bucket(), target.key(), content);
                return null;
            });
        }

        @Override
        void write(String child, String content) throws IOException {
            call(() -> {
                S3ConfigReader.put(s3(), target.bucket(), target.directoryPrefix() + child, content);
                return null;
            });
        }

        @Override
        String path() {
            return target.url(target.key());
        }

        @Override
        String path(String child) {
            return target.url(target.directoryPrefix() + child);
        }

        @Override
        public void close() {
            if (client != null) {
                client.close();
            }
        }

        private static String blankToNull(String content) {
            return content == null || content.isEmpty() ? null : content;
        }

        private interface S3Call<T> {
            T run();
        }

        private <T> T call(S3Call<T> body) throws IOException {
            try {
                return body.run();
            } catch (SdkException e) {
                throw new IOException("S3 request for [" + path() + "] failed: " + e.getMessage(), e);
            }
        }
    }
}
