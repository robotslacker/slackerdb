import java.net.InetSocketAddress;
import java.net.Socket;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * Shared storage / DuckLake metadata probe, run by the SlackerDB installer on every cluster node
 * with the node's own JDK, the installed dbserver jar (it bundles DuckDB) and the offline extensions:
 *
 *   java -cp jlib/slackerdb-dbserver-*-standalone.jar SharedProbe.java \
 *        <extension_dir> <storage_path> <metadata_url> <node> <token>
 *
 * S3 credentials come from the same environment variables the dbserver service gets (AWS_*, DUCKDB_S3_*);
 * the metadata password comes from SLACKERDB_PROBE_META_PASSWORD. Prints PROBE_OK on success.
 * The probe file <storage_path>/_install_probe/<node>.parquet is left in place (other nodes read it).
 */
public class SharedProbe {

    public static void main(String[] a) throws Exception {
        if (a.length != 5) {
            System.err.println("usage: SharedProbe <extension_dir> <storage_path> <metadata_url> <node> <token>");
            System.exit(2);
        }
        String extDir = a[0];
        String root = a[1].endsWith("/") ? a[1] : a[1] + "/";
        String meta = a[2].trim();
        String node = a[3];
        String token = a[4];
        String password = System.getenv("SLACKERDB_PROBE_META_PASSWORD");

        Class.forName("org.duckdb.DuckDBDriver");
        try (Connection c = DriverManager.getConnection("jdbc:duckdb:");
             Statement s = c.createStatement()) {
            step("extensions", () -> {
                s.execute("SET extension_directory = '" + q(extDir) + "'");
                s.execute("SET autoinstall_known_extensions = false");
                if (root.startsWith("s3://")) {
                    s.execute("LOAD httpfs");
                }
                s.execute("LOAD ducklake");
            });
            String file = root + "_install_probe/" + node.replaceAll("[^A-Za-z0-9_.-]", "_") + ".parquet";
            if (!root.startsWith("s3://")) {
                java.nio.file.Files.createDirectories(java.nio.file.Path.of(root, "_install_probe"));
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
            step("metadata " + redact(meta), () -> {
                if (meta.startsWith("postgres:")) {
                    s.execute("LOAD postgres");
                    s.execute("ATTACH '" + q(libpq(meta.substring("postgres:".length()), password))
                            + "' AS probe_meta (TYPE postgres, READ_ONLY)");
                    try (ResultSet r = s.executeQuery("SELECT 1")) {
                        r.next();
                    }
                    s.execute("DETACH probe_meta");
                } else if (meta.startsWith("quack:")) {
                    String hostPort = meta.substring("quack:".length()).split("\\?")[0];
                    int i = hostPort.lastIndexOf(':');
                    try (Socket sock = new Socket()) {
                        sock.connect(new InetSocketAddress(hostPort.substring(0, i),
                                Integer.parseInt(hostPort.substring(i + 1))), 5000);
                    }
                } else {
                    throw new IllegalStateException("cluster metadata must be postgres:... or quack:host:port");
                }
            });
        }
        System.out.println("PROBE_OK");
    }

    /** "dbname=x host=y?user=u&sslmode=z" + password -> "dbname=x host=y user=u sslmode=z password=p" */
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
            sb.append(" password=").append(password);
        }
        return sb.toString();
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
}
