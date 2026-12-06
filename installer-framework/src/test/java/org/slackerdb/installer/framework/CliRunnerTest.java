package org.slackerdb.installer.framework;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.slackerdb.installer.demoapp.DemoInstaller;
import org.slackerdb.installer.framework.cli.CliRunner;
import org.slackerdb.installer.framework.engine.RunReport;
import org.slackerdb.installer.framework.testing.ActionTester;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisabledOnOs(OS.WINDOWS)
class CliRunnerTest {

    @TempDir
    Path tmp;

    @Test
    void incompleteFileIsRejectedInTerminal() throws Exception {
        ActionTester t = ActionTester.of(new DemoInstaller(), tmp);
        Path f = tmp.resolve("x.yaml");
        Files.writeString(f, t.expand(ResponseFileTest.FULL.replace("  adminPassword: secret123\n", "")));
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int code = new CliRunner(t.runtime(), new PrintStream(buf, true, StandardCharsets.UTF_8)).run(f, false);
        String out = buf.toString(StandardCharsets.UTF_8);
        assertEquals(RunReport.NOT_STARTED, code);
        assertTrue(out.contains("demo.adminPassword"), out);
        assertTrue(out.contains("Web 向导"), out);
    }

    @Test
    void dryRunPrintsChecks() throws Exception {
        ActionTester t = ActionTester.of(new DemoInstaller(), tmp);
        Path f = tmp.resolve("x.yaml");
        Files.writeString(f, ResponseFileTest.FULL.replace("/opt/demo", tmp.resolve("demo").toString()));
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int code = new CliRunner(t.runtime(), new PrintStream(buf, true, StandardCharsets.UTF_8)).run(f, true);
        String out = buf.toString(StandardCharsets.UTF_8);
        assertEquals(RunReport.OK, code, out);
        assertTrue(out.contains("安装前检查"), out);
        assertTrue(out.contains("预演通过"), out);
    }

    @Test
    void printSample() {
        ActionTester t = ActionTester.of(new DemoInstaller(), tmp);
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        assertEquals(0, new CliRunner(t.runtime(), new PrintStream(buf, true, StandardCharsets.UTF_8)).printSample("install"));
        String out = buf.toString(StandardCharsets.UTF_8);
        assertTrue(out.contains("adminPassword"), out);
        assertTrue(out.contains("apiVersion: demo/v1"), out);
    }

    @Test
    void updatedFileName() {
        assertEquals("install.new.yaml", CliRunner.updatedName(Path.of("/x/install.yaml")).getFileName().toString());
    }
}
