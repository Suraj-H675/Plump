package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.Assert.*;

public final class PrivateFilesRootTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void frameworkUserAliasAndDirectDirectoryHaveTheSameRoot() throws Exception {
        Path real = temporary.newFolder("data").toPath();
        Path actual = Files.createDirectories(real.resolve("app/files"));
        Path user = Files.createSymbolicLink(real.getParent().resolve("user-zero"), real);
        assertEquals(actual.toRealPath(), PrivateFilesRoot.resolve(user.resolve("app"), user.resolve("app/files")));
        assertEquals(actual.toRealPath(), PrivateFilesRoot.resolve(real.resolve("app"), actual));
    }

    @Test public void appDirectoryAliasIsNotAFrameworkAlias() throws Exception {
        Path root = temporary.getRoot().toPath();
        Path data = Files.createDirectories(root.resolve("foreign"));
        Path files = Files.createDirectory(data.resolve("files"));
        Path alias = Files.createSymbolicLink(root.resolve("app"), data);
        refused(alias, alias.resolve("files"));
        assertEquals(0, files.toFile().list().length);
    }

    @Test public void linkedFilesDirectoryIsNeverAdopted() throws Exception {
        Path root=temporary.getRoot().toPath();
        Path data=Files.createDirectory(root.resolve("app"));
        Path other=Files.createDirectory(root.resolve("foreign"));
        Path marker=Files.write(other.resolve("sentinel"), new byte[]{42});
        Path files=Files.createSymbolicLink(data.resolve("files"), other);
        refused(data,files);
        assertArrayEquals(new byte[]{42}, Files.readAllBytes(marker));
    }

    @Test public void missingMismatchedAndUnnormalisedPathsRefuseWithoutCreation() throws Exception {
        Path root=temporary.newFolder("app").toPath();
        refused(root, root.resolve("files"));
        refused(root, root.resolve("other"));
        refused(root.resolve("odd/.."), root.resolve("odd/../files"));
        assertEquals(0, root.toFile().list().length);
    }

    private static void refused(Path data, Path files) throws Exception {
        try { PrivateFilesRoot.resolve(data,files); fail("untrusted private directory accepted"); }
        catch (IOException expected) { /* Refusal is non-mutating. */ }
    }
}
