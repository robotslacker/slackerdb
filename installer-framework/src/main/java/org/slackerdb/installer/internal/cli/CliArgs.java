package org.slackerdb.installer.internal.cli;

import org.slackerdb.installer.Language;
import org.slackerdb.installer.internal.i18n.I18n;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 命令行参数（F-RUN-01..04）。
 *
 * <pre>
 * install.sh                       启动 Web 向导（默认端口 8088）
 * install.sh --port 9000           指定 Web 端口
 * install.sh --lang en            界面语言（zh / en）
 * install.sh -f install.yaml       终端执行（响应文件必须完整）
 * install.sh -f x.yaml --dry-run   预演：只校验、连接、检查，不做任何改动
 * install.sh --print-sample       输出响应文件样例
 * install.sh -f x.yaml --yes       终端执行，页面上的确认问题一律回答“是”
 * install.sh --uninstall --install-dir DIR [--remove-data] --yes
 *                                  卸载本机：注销服务、删除程序目录；加 --remove-data 才删除数据目录
 * install.sh --uninstall -f install.yaml [--remove-data] --yes
 *                                  按安装用的响应文件卸载（集群：每个节点）
 * </pre>
 */
public record CliArgs(Path responseFile, boolean dryRun, Integer port, String bind, Path packageHome,
                      boolean printSample, boolean yes, boolean noBrowser, boolean help, boolean version, Language lang,
                      boolean uninstall, String installDir, boolean removeData, List<String> errors) {

    public static CliArgs parse(String... args) {
        Path file = null;
        boolean dry = false;
        Integer port = null;
        String bind = null;
        Path home = null;
        boolean sample = false;
        boolean yes = false;
        boolean noBrowser = false;
        Language lang = null;
        boolean help = false;
        boolean version = false;
        boolean uninstall = false;
        String installDir = null;
        boolean removeData = false;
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
                                errors.add(I18n.t("cli.portRange"));
                            }
                        } catch (NumberFormatException e) {
                            errors.add(I18n.t("cli.portNumber", v));
                        }
                    }
                }
                case "--bind" -> bind = value != null ? value : next(args, ++i, a, errors);
                case "--package-home" -> {
                    String v = value != null ? value : next(args, ++i, a, errors);
                    home = v == null ? null : Path.of(v);
                }
                case "--print-sample" -> sample = true;
                case "-y", "--yes" -> yes = true;
                case "--no-browser" -> noBrowser = true;
                case "--lang" -> {
                    String v = value != null ? value : next(args, ++i, a, errors);
                    if (v != null) {
                        lang = Language.parse(v);
                        if (lang == null) {
                            errors.add(I18n.t("cli.badLang", v));
                        }
                    }
                }
                case "--uninstall" -> uninstall = true;
                case "--install-dir" -> installDir = value != null ? value : next(args, ++i, a, errors);
                case "--remove-data" -> removeData = true;
                case "-h", "--help" -> help = true;
                case "-v", "--version" -> version = true;
                default -> errors.add(I18n.t("cli.unknownArg", args[i]));
            }
        }
        if (yes && file == null && !uninstall) {
            errors.add(I18n.t("cli.yesNeedsF"));
        }
        if (dry && file == null && !uninstall) {
            errors.add(I18n.t("cli.dryRunNeedsF"));
        }
        if (uninstall) {
            if (installDir == null && file == null && !errors.stream().anyMatch(e -> e.contains("--install-dir"))) {
                errors.add(I18n.t("cli.uninstallNeedsDir"));
            }
        } else if (installDir != null || removeData) {
            errors.add(I18n.t("cli.needsUninstall"));
        }
        return new CliArgs(file, dry, port, bind, home, sample, yes, noBrowser, help, version, lang,
                uninstall, installDir, removeData, List.copyOf(errors));
    }

    private static String next(String[] args, int i, String opt, List<String> errors) {
        if (i >= args.length || args[i].startsWith("-")) {
            errors.add(I18n.t("cli.needsValue", opt));
            return null;
        }
        return args[i];
    }

    public boolean headless() {
        return responseFile != null;
    }

    public static String usage(String launcher) {
        return I18n.t("cli.usage", launcher);
    }
}
