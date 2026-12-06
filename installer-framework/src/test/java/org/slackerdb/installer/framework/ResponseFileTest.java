package org.slackerdb.installer.framework;

import org.junit.jupiter.api.Test;
import org.slackerdb.installer.demoapp.DemoInstaller;
import org.slackerdb.installer.demoapp.DemoSpec;
import org.slackerdb.installer.framework.response.FieldError;
import org.slackerdb.installer.framework.response.LoadResult;
import org.slackerdb.installer.framework.response.ResponseFileWriter;
import org.slackerdb.installer.framework.response.Secrets;
import org.slackerdb.installer.framework.response.SpecPaths;
import org.slackerdb.installer.framework.response.Yamls;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResponseFileTest {

    static final String FULL = """
            apiVersion: demo/v1
            action: install
            deployment:
              mode: local
              platform: linux-x64
              installDir: /opt/demo
              components: [server]
            demo:
              port: 7000
              dataDir: /data/demo
              adminPassword: secret123
            """;

    final InstallerRuntime rt = InstallerRuntime.builder(new DemoInstaller()).env(Map.of("PW", "envsecret")).build();

    @Test
    void completeFile() {
        LoadResult r = rt.loader().load(FULL);
        assertTrue(r.canRunHeadless(), () -> r.problems().render(""));
        assertEquals(7000, ((DemoSpec) r.spec()).getDemo().getPort());
    }

    @Test
    void yamlIsStrict() {
        assertThrows(IllegalArgumentException.class, () -> Yamls.parseMap("a: 1\na: 2\n"));
        Map<String, Object> m = Yamls.parseMap("a: yes\nb: 2024-01-01\n");
        assertEquals("yes", m.get("a"), "yes 不能被当成布尔值");
        assertEquals("2024-01-01", m.get("b"), "日期保持字符串");
        LoadResult bad = rt.loader().load("apiVersion: demo/v1\naction: install\n  bad: [\n");
        assertFalse(bad.canLoadInWeb());
        assertTrue(bad.format().getFirst().message().contains("行"), bad.format().toString());
    }

    @Test
    void versionAndActionAreChecked() {
        assertFalse(rt.loader().load(FULL.replace("demo/v1", "demo/v2")).canLoadInWeb());
        assertFalse(rt.loader().load(FULL.replace("action: install", "action: nope")).canLoadInWeb());
    }

    @Test
    void problemKinds() {
        LoadResult r = rt.loader().load(FULL.replace("port: 7000", "port: 70000\n  colour: red")
                .replace("  adminPassword: secret123\n", ""));
        assertTrue(r.format().stream().anyMatch(e -> e.path().equals("demo.port")), r.problems().render(""));
        assertTrue(r.unknown().stream().anyMatch(e -> e.path().equals("demo.colour")));
        assertTrue(r.missing().stream().anyMatch(e -> e.path().equals("demo.adminPassword")));
        assertFalse(r.canLoadInWeb(), "端口越界是格式错误");
    }

    @Test
    void wrongTypeIsFormatError() {
        LoadResult r = rt.loader().load(FULL.replace("port: 7000", "port: abc"));
        assertEquals("demo.port", r.format().getFirst().path());
    }

    @Test
    void businessRulesRunOnlyWhenComplete() {
        LoadResult r = rt.loader().load(FULL.replace("secret123", "abc"));
        assertEquals(1, r.business().size());
        assertEquals("demo.adminPassword", r.business().getFirst().path());
    }

    @Test
    void envReferences() {
        assertTrue(rt.loader().load(FULL.replace("secret123", "${env:PW}")).canRunHeadless());
        LoadResult r = rt.loader().load(FULL.replace("secret123", "${env:NOPE}"));
        assertEquals(FieldError.Kind.MISSING, r.missing().getFirst().kind());
        assertTrue(Secrets.plaintextValues(rt.loader().load(FULL.replace("secret123", "${env:PW}")).spec(), rt.env())
                .contains("envsecret"));
    }

    @Test
    void saveStripsSecretsAndRoundTrips() {
        LoadResult r = rt.loader().load(FULL);
        String saved = ResponseFileWriter.write(r.spec(), ResponseFileWriter.Mode.SAVE,
                ResponseFileWriter.standardHeader("Demo", 0));
        assertFalse(saved.contains("secret123"));
        assertTrue(saved.contains(ResponseFileWriter.SECRET_NOT_SAVED));
        LoadResult back = rt.loader().load(saved);
        assertTrue(back.canLoadInWeb());
        assertEquals(1, back.missing().size());
        assertEquals("demo.adminPassword", back.missing().getFirst().path());

        String preview = ResponseFileWriter.write(r.spec(), ResponseFileWriter.Mode.PREVIEW, null);
        assertTrue(preview.contains("******"));
        LoadResult env = rt.loader().load(FULL.replace("secret123", "${env:PW}"));
        assertTrue(ResponseFileWriter.write(env.spec(), ResponseFileWriter.Mode.SAVE, null).contains("${env:PW}"),
                "环境变量引用可以保存");
    }

    @Test
    void sampleLoadsWithoutFormatErrors() {
        String sample = ResponseFileWriter.write(rt.newSpec("install"), ResponseFileWriter.Mode.SAMPLE, null);
        LoadResult r = rt.loader().load(sample);
        assertTrue(r.format().isEmpty(), r.problems().render(""));
        assertFalse(r.missing().isEmpty());
    }

    @Test
    void incompleteHeader() {
        assertTrue(String.join("\n", ResponseFileWriter.standardHeader("Demo", 3)).contains("不完整"));
    }

    @Test
    void specPaths() {
        DemoSpec s = (DemoSpec) rt.newSpec("install");
        SpecPaths.set(s, "demo.port", "8000");
        SpecPaths.set(s, "deployment.ssh.port", 2222);
        SpecPaths.set(s, "deployment.mode", "cluster");
        SpecPaths.set(s, "deployment.nodes", "a, b c");
        assertEquals(8000, s.getDemo().getPort());
        assertEquals(2222, s.getDeployment().getSsh().getPort());
        assertTrue(s.getDeployment().isCluster());
        assertEquals(3, s.getDeployment().getNodes().size());
        assertEquals(8000, SpecPaths.get(s, "demo.port"));
    }
}
