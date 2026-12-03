package org.slackerdb.common.utils;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * macOS 相关分支的纯逻辑测试。
 *
 * <p>这些用例在 Windows/Linux 构建机上也能跑：被测方法是
 * “给定 os.name / 给定 shell 可用性”的纯函数，不依赖真实的 macOS 进程。</p>
 */
class OSUtilTest {

    @Test
    @DisplayName("os.name=Darwin 不能被 contains(\"win\") 误判成 Windows")
    void darwinIsMacAndNotWindows() {
        // 旧实现是 os.name.contains("win")：Darwin 会命中，后台启动会错误地走 cmd /c start。
        assertFalse(OSUtil.isWindows("Darwin"), "Darwin 是 macOS，不是 Windows");
        assertFalse(OSUtil.isWindows("Mac OS X"), "Mac OS X 是 macOS，不是 Windows");

        assertTrue(OSUtil.isMac("Darwin"));
        assertTrue(OSUtil.isMac("Mac OS X"));
        assertFalse(OSUtil.isMac("Linux"));
        assertFalse(OSUtil.isMac("Windows 11"));
    }

    @Test
    @DisplayName("Windows 判定只认 windows，不认任意含 win 的字符串")
    void windowsDetectionIsExactEnough() {
        assertTrue(OSUtil.isWindows("Windows 11"));
        assertTrue(OSUtil.isWindows("windows server 2022"));
        assertFalse(OSUtil.isWindows("Darwin"));
        assertFalse(OSUtil.isWindows("Linux"));
        assertFalse(OSUtil.isWindows((String) null));
    }

    @Test
    @DisplayName("Linux 判定与 macOS/Windows 互斥")
    void linuxDetection() {
        assertTrue(OSUtil.isLinux("Linux"));
        assertFalse(OSUtil.isLinux("Mac OS X"));
        assertFalse(OSUtil.isLinux("Windows 11"));
        assertFalse(OSUtil.isLinux((String) null));
    }

    @Test
    @DisplayName("POSIX shell 优先 /bin/sh，$SHELL 只做兜底")
    void posixShellPrefersBinSh() {
        // macOS 默认 $SHELL=/bin/zsh；daemon 启动仍应使用 /bin/sh，避免 fish/zsh 语法差异。
        assertEquals("/bin/sh", OSUtil.resolvePosixShell(true, "/bin/zsh"));
        assertEquals("/bin/sh", OSUtil.resolvePosixShell(true, "/usr/local/bin/fish"));

        // 裁剪过的容器里没有 /bin/sh 时才退回用户 shell。
        assertEquals("/bin/zsh", OSUtil.resolvePosixShell(false, "/bin/zsh"));

        assertNull(OSUtil.resolvePosixShell(false, ""));
        assertNull(OSUtil.resolvePosixShell(false, "   "));
        assertNull(OSUtil.resolvePosixShell(false, null));
    }

    @Test
    @DisplayName("macOS 路径里的空格必须被 shell 引号保住")
    void macPathsWithSpacesAreQuoted() {
        String[] command = {
                "/Library/Java/JavaVirtualMachines/jdk-21.jdk/Contents/Home/bin/java",
                "-jar", "/Users/alice/My Apps/slackerdb.jar",
                "--log", "/Users/alice/Library/Logs/slackerdb/console log.log",
                "start"
        };
        String[] wrapped = OSUtil.buildPosixDaemonCommand("/bin/sh", command);

        assertEquals("/bin/sh", wrapped[0]);
        assertEquals("-c", wrapped[1]);
        assertTrue(wrapped[2].startsWith("nohup "), wrapped[2]);
        assertTrue(wrapped[2].contains("'/Users/alice/My Apps/slackerdb.jar'"), wrapped[2]);
        assertTrue(wrapped[2].contains("'/Users/alice/Library/Logs/slackerdb/console log.log'"), wrapped[2]);
        assertTrue(wrapped[2].endsWith(" >/dev/null 2>&1 &"), wrapped[2]);
    }
}
