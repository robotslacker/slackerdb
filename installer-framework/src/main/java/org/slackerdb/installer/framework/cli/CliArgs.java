package org.slackerdb.installer.framework.cli;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 命令行参数（F-RUN-01..04）。
 *
 * <pre>
 * install.sh                       启动 Web 向导（默认端口 8088）
 * install.sh --port 9000           指定 Web 端口
 * install.sh -f install.yaml       终端执行（响应文件必须完整）
 * install.sh -f x.yaml --dry-run   预演：只校验、连接、检查，不做任何改动
 * install.sh --print-sample install  输出某动作的响应文件模板
 * </pre>
 */
public record CliArgs(Path responseFile, boolean dryRun, Integer port, String bind, Path packageHome,
                      String printSample, boolean noBrowser, boolean help, boolean version, List<String> errors) {

    public static CliArgs parse(String... args) {
        Path file = null;
        boolean dry = false;
        Integer port = null;
        String bind = null;
        Path home = null;
        String sample = null;
        boolean noBrowser = false;
        boolean help = false;
        boolean version = false;
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            String value = null;
            int eq = a.indexOf('=');
            if (a.startsWith("--") && eq > 0) {
                value = a.substring(eq + 1);
                a = a.substring(0, eq);
            }
            switch (a) {
                case "-f", "--response-file" -> {
                    String v = value != null ? value : next(args, ++i, a, errors);
                    file = v == null ? null : Path.of(v);
                }
                case "--dry-run" -> dry = true;
                case "--port" -> {
                    String v = value != null ? value : next(args, ++i, a, errors);
                    if (v != null) {
                        try {
                            port = Integer.parseInt(v);
                            if (port < 1 || port > 65535) {
                                errors.add("--port 必须在 1-65535 之间");
                            }
                        } catch (NumberFormatException e) {
                            errors.add("--port 需要数字：" + v);
                        }
                    }
                }
                case "--bind" -> bind = value != null ? value : next(args, ++i, a, errors);
                case "--package-home" -> {
                    String v = value != null ? value : next(args, ++i, a, errors);
                    home = v == null ? null : Path.of(v);
                }
                case "--print-sample" -> sample = value != null ? value : next(args, ++i, a, errors);
                case "--no-browser" -> noBrowser = true;
                case "-h", "--help" -> help = true;
                case "-v", "--version" -> version = true;
                default -> errors.add("未知参数：" + args[i]);
            }
        }
        if (dry && file == null) {
            errors.add("--dry-run 需要与 -f 一起使用");
        }
        return new CliArgs(file, dry, port, bind, home, sample, noBrowser, help, version, List.copyOf(errors));
    }

    private static String next(String[] args, int i, String opt, List<String> errors) {
        if (i >= args.length || args[i].startsWith("-")) {
            errors.add(opt + " 需要一个参数");
            return null;
        }
        return args[i];
    }

    public boolean headless() {
        return responseFile != null;
    }

    public static String usage(String launcher) {
        return """
                用法：
                  %1$s                          启动 Web 向导
                  %1$s --port <端口>            指定 Web 端口（默认 8088）
                  %1$s --bind <地址>            指定 Web 监听地址（默认 0.0.0.0）
                  %1$s --no-browser             不自动打开浏览器
                  %1$s -f <响应文件>            在终端执行（响应文件必须完整）
                  %1$s -f <响应文件> --dry-run  预演：只校验、连接、检查，不做任何改动
                  %1$s --print-sample <动作>    输出某动作的响应文件模板
                  %1$s --version                显示版本

                退出码：0 成功；1 校验或检查未通过（未做改动）；2 执行失败（已回滚）；3 部分节点失败
                """.formatted(launcher);
    }
}
