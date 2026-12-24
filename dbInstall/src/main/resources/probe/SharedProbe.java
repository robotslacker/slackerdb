import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;

/**
 * Shared storage / DuckLake metadata probe, run by the SlackerDB installer on every cluster node
 * with the node's own JDK, the installed dbserver jar (it bundles DuckDB) and the offline extensions:
 *
 *   java -cp jlib/slackerdb-dbserver-*-standalone.jar SharedProbe.java \
 *        <extension_dir> <storage_path> <metadata_type> <metadata_location> <node> <token>
 *
 * metadata_type and metadata_location: postgres / quack with the connection string, moraine with the root path
 * of the catalogs, sqlite / duckdb with the directory of the metadata files. storage_path "-" checks the
 * metadata only (the connection test of the installer's web page).
 *
 * S3 credentials come from the same environment variables the dbserver service gets (AWS_*, DUCKDB_S3_*);
 * the metadata password comes from SLACKERDB_PROBE_META_PASSWORD. Prints PROBE_OK on success.
 * The probe file <storage_path>/_install_probe/<node>.parquet is left in place (other nodes read it).
 */
public class SharedProbe {

    public static void main(String[] a) throws Exception {
        if (a.length != 6) {
            System.err.println("usage: SharedProbe <extension_dir> <storage_path> <metadata_type> <metadata_location> <node> <token>");
            System.exit(2);
        }
        String extDir = a[0];
        boolean storage = !"-".equals(a[1]);
        String root = a[1].endsWith("/") ? a[1] : a[1] + "/";
        String type = a[2];
        String meta = a[3].trim();
        String node = a[4].replaceAll("[^A-Za-z0-9_.-]", "_");
        String token = a[5];
        String password = System.getenv("SLACKERDB_PROBE_META_PASSWORD");
        boolean moraine = "moraine".equals(type);

        Driver driver = driver();
        Properties config = new Properties();
        // like dbserver: the moraine extension is not signed by DuckDB
        config.setProperty("allow_unsigned_extensions", "true");
        try (Connection c = driver.connect("jdbc:duckdb:", config);
             Statement s = c.createStatement()) {
            step("extensions", () -> {
                s.execute("SET extension_directory = '" + q(extDir) + "'");
                s.execute("SET autoinstall_known_extensions = false");
                if (moraine || root.startsWith("s3://")) {
                    s.execute("LOAD httpfs");
                }
                // moraine brings its own DuckLake; both cannot be loaded into one process
                s.execute(moraine ? "LOAD moraine" : "LOAD ducklake");
                switch (type) {
                    case "postgres" -> s.execute("LOAD postgres_scanner");
                    case "quack" -> s.execute("LOAD quack");
                    case "sqlite" -> s.execute("LOAD sqlite_scanner");
                    default -> {
                    }
                }
                if (moraine && root.startsWith("s3://")) {
                    s.execute(moraineSecret(System.getenv()));
                }
            });
            if (storage) {
                String file = root + "_install_probe/" + node + ".parquet";
                if (!root.startsWith("s3://")) {
                    Files.createDirectories(Path.of(root, "_install_probe"));
                }
                step("storage write " + file, () ->
                        s.execute("COPY (SELECT '" + q(token) + "' AS token, '" + q(node) + "' AS node) TO '"
                                + q(file) + "' (FORMAT parquet)"));
                step("storage read " + file, () -> {
                    try (ResultSet r = s.executeQuery("SELECT token FROM read_parquet('" + q(file) + "')")) {
                        if (!r.next() || !token.equals(r.getString(1))) {
                            throw new IllegalStateException("read back a different value");
                        }
                    }
                });
            }
            step("metadata " + redact(meta), () -> {
                switch (type) {
                    case "postgres" -> {
                        s.execute("ATTACH '" + q(libpq(meta.substring("postgres:".length()), password))
                                + "' AS probe_meta (TYPE postgres, READ_ONLY)");
                        s.execute("DETACH probe_meta");
                    }
                    case "quack" -> {
                        s.execute(quackAttach(meta, password));
                        s.execute("DETACH probe_meta");
                    }
                    case "moraine" -> {
                        // a catalog of its own per node: moraine allows one writer
                        String dir = (meta.endsWith("/") ? meta : meta + "/") + "_install_probe/" + node + "/";
                        lake(s, "moraine:" + dir + "catalog", dir + "data/");
                    }
                    case "sqlite", "duckdb" -> {
                        Path dir = Path.of(meta, "_install_probe_" + token);
                        Files.createDirectories(dir);
                        try {
                            Path f = dir.resolve("catalog");
                            lake(s, (type.equals("sqlite") ? "sqlite:" : "") + f, dir.resolve("data") + "/");
                        } finally {
                            deleteTree(dir);
                        }
                    }
                    default -> throw new IllegalStateException("unknown metadata type " + type);
                }
            });
        }
        System.out.println("PROBE_OK");
    }

    /** Creates a DuckLake with one small table on this metadata, reads it back and detaches it. */
    static void lake(Statement s, String meta, String data) throws Exception {
        s.execute("ATTACH 'ducklake:" + q(meta) + "' AS probe_lake (DATA_PATH '" + q(data) + "')");
        s.execute("CREATE OR REPLACE TABLE probe_lake.probe AS SELECT 42 AS i");
        try (ResultSet r = s.executeQuery("SELECT i FROM probe_lake.probe")) {
            if (!r.next() || r.getInt(1) != 42) {
                throw new IllegalStateException("read back a different value");
            }
        }
        s.execute("DETACH probe_lake");
    }

    /** The same S3 secret dbserver creates for moraine (path style for a given endpoint). */
    static String moraineSecret(Map<String, String> env) {
        StringBuilder sb = new StringBuilder("CREATE OR REPLACE SECRET probe_s3 (TYPE s3");
        String key = env.getOrDefault("AWS_ACCESS_KEY_ID", "");
        String secret = env.getOrDefault("AWS_SECRET_ACCESS_KEY", "");
        if (!key.isEmpty() && !secret.isEmpty()) {
            sb.append(", KEY_ID '").append(q(key)).append("', SECRET '").append(q(secret)).append("'");
        }
        sb.append(", REGION '").append(q(env.getOrDefault("AWS_REGION", "us-east-1"))).append("'");
        String endpoint = env.getOrDefault("DUCKDB_S3_ENDPOINT", "");
        if (!endpoint.isEmpty()) {
            sb.append(", ENDPOINT '").append(q(endpoint)).append("', URL_STYLE 'path', USE_SSL ")
                    .append(env.getOrDefault("DUCKDB_S3_USE_SSL", "true"));
        }
        return sb.append(")").toString();
    }

    /** "quack:host:port?disable_ssl=true" + token -> ATTACH with the options dbserver passes as META_* */
    static String quackAttach(String url, String password) {
        String[] parts = url.split("\\?", 2);
        StringBuilder sb = new StringBuilder("ATTACH '").append(q(parts[0])).append("' AS probe_meta (TYPE quack");
        if (parts.length == 2) {
            for (String kv : parts[1].split("&")) {
                String[] p = kv.split("=", 2);
                if (p.length == 2 && !p[0].isBlank() && !p[0].equalsIgnoreCase("token")) {
                    boolean raw = p[1].matches("(?i)true|false|\\d+");
                    sb.append(", ").append(p[0].trim().toUpperCase(Locale.ROOT)).append(' ')
                            .append(raw ? p[1] : "'" + q(p[1]) + "'");
                }
            }
        }
        if (password != null && !password.isEmpty()) {
            sb.append(", TOKEN '").append(q(password)).append("'");
        }
        return sb.append(")").toString();
    }

    /** "dbname=x host=y?user=u&sslmode=z" + password -> "dbname=x host=y user=u sslmode=z password='p'" */
    static String libpq(String spec, String password) {
        String[] parts = spec.split("\\?", 2);
        StringBuilder sb = new StringBuilder(parts[0].trim());
        if (parts.length == 2) {
            for (String kv : parts[1].split("&")) {
                if (!kv.isBlank() && !kv.startsWith("password=")) {
                    sb.append(' ').append(kv.trim());
                }
            }
        }
        if (password != null && !password.isEmpty()) {
            sb.append(" password='").append(password.replace("\\", "\\\\").replace("'", "\\'")).append("'");
        }
        if (!sb.toString().contains("connect_timeout=")) {
            sb.append(" connect_timeout=10");
        }
        return sb.toString();
    }

    static void deleteTree(Path dir) throws Exception {
        try (var files = Files.walk(dir)) {
            for (Path p : files.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    static String redact(String meta) {
        return meta.replaceAll("(password|token)=[^&\\s]*", "$1=******");
    }

    static String q(String s) {
        return s.replace("'", "''");
    }

    interface Body {
        void run() throws Exception;
    }

    static void step(String name, Body body) {
        try {
            body.run();
        } catch (Exception e) {
            System.out.println("PROBE_FAILED " + name + ": " + e.getMessage());
            System.exit(1);
        }
    }

    /** dbserver's jar is a Spring Boot jar: the DuckDB driver is a jar inside it, which -cp does not see. */
    private static Driver driver() throws Exception {
        String name = "org.duckdb.DuckDBDriver";
        try {
            return (Driver) Class.forName(name).getDeclaredConstructor().newInstance();
        } catch (ClassNotFoundException notOnClasspath) {
            try (JarFile jar = new JarFile(System.getProperty("java.class.path"))) {
                JarEntry nested = jar.stream().filter(e -> e.getName().matches("BOOT-INF/lib/duckdb_jdbc-.*\\.jar"))
                        .findFirst().orElseThrow(() -> notOnClasspath);
                Path copy = Files.createTempFile("slackerdb-probe-", ".jar");
                copy.toFile().deleteOnExit();
                try (InputStream in = jar.getInputStream(nested)) {
                    Files.copy(in, copy, StandardCopyOption.REPLACE_EXISTING);
                }
                ClassLoader loader = new URLClassLoader(new URL[] {copy.toUri().toURL()}, SharedProbe.class.getClassLoader());
                return (Driver) Class.forName(name, true, loader).getDeclaredConstructor().newInstance();
            }
        }
    }
}
