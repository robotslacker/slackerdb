package org.slackerdb.installer.internal.step;

import org.slackerdb.installer.internal.i18n.I18n;
import org.slackerdb.installer.internal.payload.PayloadStore;
import org.slackerdb.installer.internal.payload.TarWriter;
import org.slackerdb.installer.internal.target.ExecResult;
import org.slackerdb.installer.internal.target.LocalTarget;
import org.slackerdb.installer.internal.target.PathKind;
import org.slackerdb.installer.internal.target.Target;
import org.slackerdb.installer.internal.target.TargetPaths;
import org.slackerdb.installer.internal.config.Sizes;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 把安装程序所在机器上的文件或目录分发到当前节点：
 * 文件直接上传；目录先在本机打成 tar.gz，上传、校验 SHA-256、在节点上解压，然后删除压缩包。
 * 本机节点不上传，直接复制/解压。
 *
 * <p>记账：新建的目标目录（含上级）、目标目录下新出现的顶层文件和目录记入 Journal，失败时撤销；
 * 已存在的顶层目录里新增的文件不撤销。数据红线照常生效。</p>
 */
public final class Distribution {

    private Distribution() {
    }

    /**
     * @param source 本机路径；相对路径相对安装包目录
     * @param dest   节点上的目标：源是文件时为目标文件路径（是已存在的目录时放进该目录），源是目录时为目标目录
     */
    public static void distribute(StepContext ctx, Path source, String dest) {
        Path src = resolve(ctx, source);
        if (!Files.exists(src)) {
            throw new StepException(I18n.t("step.distribute.missing", src));
        }
        if (ctx.journal().touchesProtected(dest)) {
            throw new StepException(I18n.t("files.refuseDeleteData", dest));
        }
        if (Files.isDirectory(src)) {
            directory(ctx, src, dest);
        } else {
            file(ctx, src, dest);
        }
    }

    private static Path resolve(StepContext ctx, Path source) {
        if (source.isAbsolute()) {
            return source;
        }
        return ctx.payload().packageHome().map(h -> h.resolve(source)).orElse(source.toAbsolutePath());
    }

    private static void file(StepContext ctx, Path src, String dest) {
        Target t = ctx.target();
        String to = t.isDirectory(dest) ? TargetPaths.join(dest, src.getFileName().toString()) : dest;
        boolean existed = t.exists(to);
        String parent = TargetPaths.parent(to);
        if (parent != null) {
            ctx.files().mkdirs(parent, PathKind.PROGRAM);
        }
        ctx.log().info(I18n.t("step.distribute.file"), src.getFileName(), to);
        t.upload(src, to);
        if (!existed) {
            ctx.journal().createdFile(to);
        }
    }

    private static void directory(StepContext ctx, Path src, String dest) {
        Target t = ctx.target();
        List<String> top;
        try (Stream<Path> s = Files.list(src)) {
            top = s.map(p -> p.getFileName().toString()).sorted().toList();
        } catch (IOException e) {
            throw new StepException(I18n.t("step.distribute.packFailed", src, e.getMessage()), e);
        }
        boolean destExisted = t.isDirectory(dest);
        List<String> newTop = new ArrayList<>();
        if (destExisted) {
            for (String name : top) {
                if (!t.exists(TargetPaths.join(dest, name))) {
                    newTop.add(name);
                }
            }
        }
        ctx.files().mkdirs(dest, PathKind.PROGRAM);

        Path archive;
        try {
            archive = Files.createTempFile("installer-dist-", ".tar.gz");
            pack(src, archive);
        } catch (IOException | UncheckedIOException e) {
            throw new StepException(I18n.t("step.distribute.packFailed", src, e.getMessage()), e);
        }
        try {
            ctx.log().info(I18n.t("step.distribute.dir"), src, dest, Sizes.human(archive.toFile().length()));
            if (t instanceof LocalTarget) {
                extract(t, archive.toAbsolutePath().toString(), dest);
            } else {
                String remote = TargetPaths.join(ctx.installDir(), ".install/dist-" + System.nanoTime() + ".tar.gz");
                t.upload(archive, remote);
                try {
                    String expected = PayloadStore.sha256(archive);
                    String actual = t.sha256(remote);
                    if (!actual.equalsIgnoreCase(expected)) {
                        throw new StepException(I18n.t("step.deploy.uploadMismatch", TargetPaths.fileName(remote), expected, actual));
                    }
                    extract(t, remote, dest);
                } finally {
                    t.delete(remote);
                }
            }
        } finally {
            try {
                Files.deleteIfExists(archive);
            } catch (IOException ignored) {
                // 临时文件，删不掉也无妨
            }
        }
        for (String name : newTop) {
            String p = TargetPaths.join(dest, name);
            if (t.isDirectory(p)) {
                ctx.journal().createdDir(p);
            } else {
                ctx.journal().createdFile(p);
            }
        }
    }

    /** 打包目录内容（不含目录本身）；符号链接跳过。 */
    static void pack(Path src, Path archive) throws IOException {
        try (TarWriter w = new TarWriter(archive); Stream<Path> walk = Files.walk(src)) {
            for (Path p : (Iterable<Path>) walk.sorted()::iterator) {
                if (p.equals(src) || Files.isSymbolicLink(p)) {
                    continue;
                }
                String rel = src.relativize(p).toString().replace('\\', '/');
                if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                    w.directory(rel);
                } else {
                    w.file(rel, p, Files.isExecutable(p) ? 0755 : 0644);
                }
            }
        }
    }

    private static void extract(Target t, String archive, String dir) {
        List<String> cmd = new ArrayList<>(List.of("tar", "-xzf", archive, "-C", dir));
        if (t.platform().isPosix()) {
            cmd.add(1, "--no-same-owner");
        }
        ExecResult r = t.exec(cmd, Duration.ofMinutes(30));
        if (!r.ok()) {
            throw new StepException(r.describeFailure(I18n.t("step.deploy.extractFailed", TargetPaths.fileName(archive))));
        }
    }
}
