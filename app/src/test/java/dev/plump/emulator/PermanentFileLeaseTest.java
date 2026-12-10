package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.Assert.*;

public final class PermanentFileLeaseTest {
    @Rule public final TemporaryFolder temp=new TemporaryFolder();

    @Test public void aliasesThreadsAndIndependentBranches()throws Exception {
        Path dir=temp.newFolder().toPath(), lock=dir.resolve("ACTIVE.lock");
        Path alias=temp.getRoot().toPath().resolve("alias");
        Files.createSymbolicLink(alias,dir);
        try(var owner=PermanentFileLease.acquire(lock,true,false)) {
            assertThrows(PermanentFileLease.Busy.class,()->PermanentFileLease.acquire(alias.resolve("ACTIVE.lock"),true,false));
            AtomicReference<Throwable> error=new AtomicReference<>();
            Thread other=new Thread(()->{
                try { assertThrows(PermanentFileLease.Busy.class,()->PermanentFileLease.acquire(lock,true,false)); }
                catch(Throwable failure){error.set(failure);}
            });
            other.start();other.join(5000);
            assertFalse(other.isAlive());assertNull(error.get());
            try(var independent=PermanentFileLease.acquire(dir.resolve("other.lock"),true,false)) {
                owner.requireValid();independent.requireValid();
            }
            Path hard=dir.resolve("hard.lock");
            Files.createLink(hard,lock);
            assertThrows(IOException.class,()->PermanentFileLease.acquire(hard,false,false));
            assertThrows(IOException.class,owner::requireValid);
            Files.delete(hard);
            owner.requireValid();
            Path linked=dir.resolve("linked.lock");
            Files.createSymbolicLink(linked,lock);
            assertThrows(IOException.class,()->PermanentFileLease.acquire(linked,false,false));
            owner.requireValid();
        }
        try(var next=PermanentFileLease.acquire(lock,false,false)){next.requireValid();}
    }

    @Test public void abandonedRecoveryRetainsRealLockUntilProcessExit() throws Exception {
        Path directory = temp.newFolder().toPath();
        Path lock = directory.resolve("ACTIVE.lock");
        Path log = directory.resolve("probe.log");
        // Gradle's test worker may place app classes in a separate class loader rather
        // than on java.class.path. Bind the probe to these two exact compiled roots.
        String classpath = classRoot(LeaseReachabilityProbe.class) + File.pathSeparator
                + classRoot(PermanentFileLease.class);
        Process child = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xint", "-XX:+UseSerialGC", "-Xmx64m", "-cp", classpath,
                LeaseReachabilityProbe.class.getName(), lock.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue("Lease GC subprocess did not finish", child.waitFor(20, TimeUnit.SECONDS));
            assertEquals(new String(Files.readAllBytes(log), StandardCharsets.UTF_8), 0, child.exitValue());
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertTrue("Could not clean up the test VM", child.waitFor(5, TimeUnit.SECONDS));
            }
        }
        try (PermanentFileLease next = PermanentFileLease.acquire(lock, false, false)) {
            next.requireValid();
        }
    }

    private static String classRoot(Class<?> type) throws Exception {
        return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI()).toString();
    }

    @Test public void replacementAndExceptionFailClosed()throws Exception {
        Path dir=temp.newFolder().toPath(), lock=dir.resolve("ACTIVE.lock");
        try(var owner=PermanentFileLease.acquire(lock,true,false)) {
            Path original=dir.resolve("original.lock");
            Files.move(lock,original);
            Files.createFile(lock);
            assertThrows(IOException.class,owner::requireValid);
            assertThrows(PermanentFileLease.Busy.class,()->PermanentFileLease.acquire(lock,true,false));
            assertThrows(PermanentFileLease.Busy.class,()->PermanentFileLease.acquire(original,false,false));
            Files.delete(lock);Files.move(original,lock);
            owner.requireValid();
        }
        assertThrows(IOException.class,()->{
            try(var lease=PermanentFileLease.acquire(lock,false,false)){throw new IOException("injected");}
        });
        try(var next=PermanentFileLease.acquire(lock,false,false)){next.requireValid();}
    }
}
