package org.slackerdb.dbproxy.test;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slackerdb.dbproxy.instance.LaunchSpec;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link LaunchSpec}：JVM 参数在命令行里的位置与顺序。
 *
 * <p>顺序不是审美问题：JVM 参数必须出现在 {@code -jar} 之前，而 {@code -Dfile.encoding=UTF-8}
 * 是启动器基线（放在最前，允许被实例参数覆盖）；控制命令则不应带上实例参数。</p>
 */
class LaunchSpecTest {

    private static final Path CONF = Path.of("instance.conf");

    @Test
    @DisplayName("command: encoding baseline, then JVM options, then the dbserver launch form")
    void commandOrder() {
        LaunchSpec spec = new LaunchSpec("java", List.of("-jar", "dbserver.jar"), true, "jar");

        List<String> command = spec.command("start", CONF, List.of("-Xms1g", "-Xmx2g"));

        assertEquals(List.of(
                "java",
                "-Dfile.encoding=UTF-8",
                "-Xms1g",
                "-Xmx2g",
                "-jar",
                "dbserver.jar",
                "start",
                "--conf",
                "instance.conf"), command);
    }

    @Test
    @DisplayName("command: stop/status stay free of instance JVM options")
    void controlCommandsHaveNoJvmOptions() {
        LaunchSpec spec = new LaunchSpec("java", List.of("-jar", "dbserver.jar"), true, "jar");

        List<String> stop = spec.command("stop", CONF);

        assertEquals(List.of("java", "-Dfile.encoding=UTF-8", "-jar", "dbserver.jar",
                "stop", "--conf", "instance.conf"), stop);
        assertFalse(stop.contains("-Xmx2g"));
    }

    @Test
    @DisplayName("daemonCommand: JVM options come before -jar and --daemon true is appended")
    void daemonCommandCarriesJvmOptions() {
        LaunchSpec spec = new LaunchSpec("java", List.of("-cp", "classes", "org.slackerdb.dbserver.Main"),
                false, "classpath");

        List<String> command = spec.daemonCommand(CONF, List.of("-Xmx2g"));

        assertEquals("java", command.get(0));
        assertEquals("-Dfile.encoding=UTF-8", command.get(1));
        assertEquals("-Xmx2g", command.get(2));
        assertTrue(command.contains("-cp"));
        assertTrue(command.subList(command.size() - 2, command.size())
                .equals(List.of("--daemon", "true")));
    }
}
