package org.slackerdb.dbdesk.access;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ConnectionStore} 的用例：默认值、往返、upsert/remove、坏文件降级、原子写。
 */
class ConnectionStoreTest {

    @TempDir
    Path tempDir;

    private ConnectionStore store() {
        return new ConnectionStore(tempDir.resolve("connections.json"));
    }

    @Test
    void seedsDefaultWhenFileMissing() {
        List<ConnectionProfile> profiles = store().load();

        assertEquals(1, profiles.size());
        assertEquals("本机 m0", profiles.get(0).name());
        assertTrue(profiles.get(0).jdbcUrl().startsWith("jdbc:postgresql://"));
    }

    @Test
    void roundTripsProfiles() throws Exception {
        ConnectionStore store = store();
        store.save(List.of(
                new ConnectionProfile("dev", "jdbc:postgresql://127.0.0.1:4409/m0", "http://127.0.0.1:8409"),
                new ConnectionProfile("prod", "jdbc:postgresql://db.local:5432/app", "")));

        List<ConnectionProfile> loaded = store.load();

        assertEquals(2, loaded.size());
        assertEquals("dev", loaded.get(0).name());
        assertEquals("http://127.0.0.1:8409", loaded.get(0).managementUrl());
        assertEquals("prod", loaded.get(1).name());
        assertEquals("", loaded.get(1).managementUrl());
    }

    @Test
    void upsertsByNameAndAppendsNew() throws Exception {
        ConnectionStore store = store();
        store.save(List.of(ConnectionProfile.localDefault()));

        store.upsert(new ConnectionProfile("本机 m0", "jdbc:postgresql://127.0.0.1:4500/m1", "http://127.0.0.1:8500"));
        store.upsert(new ConnectionProfile("远端", "jdbc:postgresql://10.0.0.5:4309/db1", ""));

        List<ConnectionProfile> loaded = store.load();
        assertEquals(2, loaded.size(), "同名应替换而不是新增");
        assertEquals("jdbc:postgresql://127.0.0.1:4500/m1", loaded.get(0).jdbcUrl());
        assertEquals("远端", loaded.get(1).name());
    }

    @Test
    void removesByName() throws Exception {
        ConnectionStore store = store();
        store.save(List.of(ConnectionProfile.localDefault(),
                new ConnectionProfile("x", "jdbc:postgresql://h:1/d", "")));

        List<ConnectionProfile> remaining = store.remove("x");

        assertEquals(1, remaining.size());
        assertEquals("本机 m0", remaining.get(0).name());
    }

    @Test
    void degradesToDefaultOnCorruptFile() throws Exception {
        Path file = tempDir.resolve("connections.json");
        Files.writeString(file, "{ this is not json", StandardCharsets.UTF_8);

        List<ConnectionProfile> profiles = new ConnectionStore(file).load();

        assertEquals(1, profiles.size(), "坏文件不应让控制台起不来");
        assertEquals("本机 m0", profiles.get(0).name());
    }

    @Test
    void skipsBrokenEntriesButKeepsGoodOnes() throws Exception {
        Path file = tempDir.resolve("connections.json");
        Files.writeString(file, """
                {"connections":[
                  {"name":"good","jdbcUrl":"jdbc:postgresql://h:1/d"},
                  {"name":"","jdbcUrl":"jdbc:postgresql://h:2/d"}
                ]}
                """, StandardCharsets.UTF_8);

        List<ConnectionProfile> profiles = new ConnectionStore(file).load();

        assertEquals(1, profiles.size());
        assertEquals("good", profiles.get(0).name());
    }

    @Test
    void writeIsAtomicAndLeavesNoTempFile() throws Exception {
        ConnectionStore store = store();
        store.save(List.of(ConnectionProfile.localDefault()));

        assertFalse(Files.exists(tempDir.resolve("connections.json.tmp")), "临时文件应已被 move 掉");
        assertTrue(Files.isRegularFile(tempDir.resolve("connections.json")));
    }

    @Test
    void rejectsInvalidProfile() {
        assertThrows(IllegalArgumentException.class, () -> new ConnectionProfile("", "jdbc:postgresql://h/d", ""));
        assertThrows(IllegalArgumentException.class, () -> new ConnectionProfile("n", "  ", ""));
    }
}
