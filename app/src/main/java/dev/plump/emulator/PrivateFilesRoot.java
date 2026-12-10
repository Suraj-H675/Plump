package dev.plump.emulator;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/** Resolve only the framework-owned Android user-directory alias (e.g. /data/user/0).
 * App-controlled directories must not become trusted merely because a link resolves. */
final class PrivateFilesRoot {
    private PrivateFilesRoot() { }

    static File of(Context app) throws IOException {
        return resolve(app.getDataDir().toPath(), app.getFilesDir().toPath()).toFile();
    }

    static Path resolve(Path data, Path files) throws IOException {
        if (!data.isAbsolute() || !data.equals(data.normalize()) || data.getParent() == null ||
                !files.equals(data.resolve("files")))
            throw new IOException("Unexpected application-private storage layout");
        Path parent = data.getParent().toFile().getCanonicalFile().toPath();
        Path anchoredData = parent.resolve(data.getFileName());
        Path anchoredFiles = anchoredData.resolve("files");
        if (!Files.isDirectory(anchoredData, LinkOption.NOFOLLOW_LINKS) ||
                !Files.isDirectory(anchoredFiles, LinkOption.NOFOLLOW_LINKS) ||
                !Files.isSameFile(anchoredFiles, files))
            throw new IOException("Application-private storage could not be verified");
        return anchoredFiles;
    }
}
