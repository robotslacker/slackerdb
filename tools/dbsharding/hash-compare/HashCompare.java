import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

/**
 * Computes DuckDB hash() over the cases in hash_cases.sql through the DuckDB JDBC driver and prints one digest per
 * section, so the digests of different platforms can be compared line by line.
 *
 * <pre>
 * java -cp duckdb_jdbc-2.0.1.0.jar HashCompare.java [hash_cases.sql] [output directory]
 * </pre>
 *
 * Writes cases.csv (every case with its hash) to the output directory, for a diff when two platforms disagree.
 */
public class HashCompare {
    public static void main(String[] args) throws Exception {
        Path sqlFile = Path.of(args.length > 0 ? args[0] : "hash_cases.sql");
        Path outDir = Path.of(args.length > 1 ? args[1] : ".");
        Files.createDirectories(outDir);
        String sql = Files.readString(sqlFile, StandardCharsets.UTF_8);

        try (Connection connection = DriverManager.getConnection("jdbc:duckdb:");
             Statement statement = connection.createStatement()) {
            // the text of some values depends on the session; pin what it can
            statement.execute("SET TimeZone = 'UTC'");
            for (String part : sql.split(";\\s*\\n")) {
                String stmt = stripComments(part).trim();
                if (!stmt.isEmpty()) {
                    statement.execute(stmt);
                }
            }

            System.out.println("os=" + System.getProperty("os.name") + " " + System.getProperty("os.version")
                    + " arch=" + System.getProperty("os.arch") + " java=" + System.getProperty("java.version"));
            print(statement, "SELECT 'duckdb=' || library_version || ' ' || source_id FROM pragma_version()");
            print(statement, "SELECT 'platform=' || platform FROM pragma_platform()");
            print(statement, "SELECT 'cases=' || count(*) || ' bulk=' || (SELECT count(*) FROM bulk) FROM cases");
            print(statement, """
                    SELECT 'section ' || rpad(section, 8, ' ') || ' ' || count(*) || ' ' || md5(string_agg(row, chr(10) ORDER BY row))
                    FROM (SELECT section, label || '|' || coalesce(v, 'NULL') || '|' || coalesce(h::VARCHAR, 'NULL')
                                 || '|' || coalesce(p::VARCHAR, 'NULL') AS row FROM cases)
                    GROUP BY section ORDER BY section""");
            print(statement, """
                    SELECT 'bulk    ' || rpad(label, 22, ' ') || ' ' || count(*) || ' ' || md5(string_agg(h::VARCHAR, ',' ORDER BY i))
                    FROM bulk GROUP BY label ORDER BY label""");
            // the partition sizes that a 16-way shuffle of each bulk key would produce
            print(statement, """
                    SELECT 'parts16 ' || rpad(label, 22, ' ') || ' ' || md5(string_agg(p || ':' || n, ',' ORDER BY p))
                    FROM (SELECT label, h % 16 AS p, count(*) AS n FROM bulk GROUP BY ALL) GROUP BY label ORDER BY label""");
            print(statement, """
                    SELECT 'all ' || md5((SELECT string_agg(section || label || coalesce(v, 'NULL') || coalesce(h::VARCHAR, 'NULL'),
                                                            chr(10) ORDER BY section, label, v, h) FROM cases)
                                     || (SELECT string_agg(label || i || h, ',' ORDER BY label, i) FROM bulk))""");
            String csv = outDir.resolve("cases.csv").toAbsolutePath().toString().replace("'", "''");
            statement.execute("COPY (SELECT * FROM cases ORDER BY section, label, v, h) TO '" + csv + "' (HEADER)");
        }
    }

    private static String stripComments(String part) {
        StringBuilder result = new StringBuilder();
        for (String line : part.split("\n")) {
            if (!line.stripLeading().startsWith("--")) {
                result.append(line).append('\n');
            }
        }
        return result.toString();
    }

    private static void print(Statement statement, String query) throws Exception {
        try (ResultSet rs = statement.executeQuery(query)) {
            while (rs.next()) {
                System.out.println(rs.getString(1));
            }
        }
    }
}
