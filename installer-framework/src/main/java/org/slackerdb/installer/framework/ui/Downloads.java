package org.slackerdb.installer.framework.ui;

import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.server.streams.DownloadHandler;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** 浏览器下载（保存响应文件、日志、root 脚本）。 */
public final class Downloads {

    private Downloads() {
    }

    public static Anchor text(String fileName, String content, String label) {
        try {
            Path dir = Files.createTempDirectory("installer-dl-");
            Path f = dir.resolve(fileName.replaceAll("[^0-9A-Za-z._-]", "_"));
            Files.writeString(f, content, StandardCharsets.UTF_8);
            f.toFile().deleteOnExit();
            dir.toFile().deleteOnExit();
            return file(f, label);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static Anchor file(Path file, String label) {
        Anchor a = new Anchor(DownloadHandler.forFile(file.toFile()), label);
        a.getElement().setAttribute("download", file.getFileName().toString());
        return a;
    }
}
