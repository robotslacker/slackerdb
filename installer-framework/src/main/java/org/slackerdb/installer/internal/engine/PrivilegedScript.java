package org.slackerdb.installer.internal.engine;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.target.Platform;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 没有 root/管理员权限时累积的特权命令（F-SVC-04）。节点执行成功后写成
 * {@code <installDir>/.install/root-actions-<时间戳>.sh|.bat}，由用户手工执行。内容要求幂等。
 */
public final class PrivilegedScript {

    private record Item(String description, String line) {
    }

    private final List<Item> items = new ArrayList<>();

    public synchronized void add(String description, String commandLine) {
        items.add(new Item(description, commandLine));
    }

    public synchronized boolean isEmpty() {
        return items.isEmpty();
    }

    public synchronized List<String> commandLines() {
        return items.stream().map(Item::line).toList();
    }

    public synchronized String render(Platform platform, String product, String node) {
        String stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        StringBuilder sb = new StringBuilder();
        if (platform.isWindows()) {
            sb.append("@echo off\r\n");
            // 脚本是 UTF-8：中文注释、以及包含中文的安装路径都要靠 UTF-8 代码页才能正确解析
            sb.append("chcp 65001 >NUL\r\n");
            sb.append("rem ").append(I18n.t("script.generated", product, stamp, node)).append("\r\n");
            sb.append("rem ").append(I18n.t("script.runAsAdmin")).append("\r\n");
            for (Item i : items) {
                sb.append("\r\nrem ").append(i.description()).append("\r\n");
                sb.append(i.line()).append("\r\n");
                sb.append("if errorlevel 1 exit /b 1\r\n");
            }
        } else {
            sb.append("#!/bin/sh\n");
            sb.append("# ").append(I18n.t("script.generated", product, stamp, node)).append('\n');
            sb.append("# ").append(I18n.t("script.runAsRoot")).append('\n');
            sb.append("set -e\n");
            for (Item i : items) {
                sb.append("\n# ").append(i.description()).append('\n');
                sb.append(i.line()).append('\n');
            }
        }
        return sb.toString();
    }

    public synchronized List<String> descriptions() {
        return new ArrayList<>(items.stream().map(Item::description).toList());
    }
}
