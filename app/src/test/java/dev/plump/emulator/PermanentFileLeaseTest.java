package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
