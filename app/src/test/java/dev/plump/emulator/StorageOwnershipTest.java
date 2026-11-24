package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public final class StorageOwnershipTest {
    @Rule public final TemporaryFolder temp=new TemporaryFolder();
    private static final VirtualSdGenerationStore.TransactionControl NORMAL=VirtualSdGenerationStore.NO_CANCELLATION;
    private StorageOwnership owner(Path root,long budget,long floor,long free)throws IOException {
        return new StorageOwnership(root,budget,floor,p->free,p->free,
                p->Files.isRegularFile(p)?Files.size(p):0);
    }
    @Test public void admissionAndAllocationRequireTheSameLease()throws Exception {
        Path root=temp.newFolder().toPath();
        var o=owner(root,100,10,1000);
        assertThrows(IOException.class,()->o.require(1));
        o.run(NORMAL,()->{
            o.require(60);
            Files.write(root.resolve("abandoned"),new byte[60]);
            o.require(40);
            assertThrows(IOException.class,()->o.require(41));
            assertEquals(60,o.allocatedBytes());
            return null;
        });
        assertThrows(IOException.class,()->o.allocatedBytes());
        assertTrue(Files.exists(root.resolve(StorageOwnership.LOCK_NAME)));
    }
    @Test public void competingInstancesAndThreadsDoNotOpenSecondLock()throws Exception {
        Path root=temp.newFolder().toPath();
        var a=owner(root,100,0,1000);var b=owner(root,100,0,1000);
        CountDownLatch ready=new CountDownLatch(1),release=new CountDownLatch(1);
        AtomicReference<Throwable> error=new AtomicReference<>();
        Thread t=new Thread(()->{
            try{a.run(NORMAL,()->{
                ready.countDown();
                try{if(!release.await(5,TimeUnit.SECONDS))throw new IOException("timeout");}
                catch(InterruptedException e){throw new IOException(e);}
                return null;
            });}catch(Throwable e){error.set(e);}
        });
        t.start();
        try{
            assertTrue(ready.await(5,TimeUnit.SECONDS));
            assertThrows(IOException.class,()->b.run(NORMAL,()->{fail("second lease");return null;}));
            assertThrows(IOException.class,()->a.run(NORMAL,()->{fail("foreign thread");return null;}));
        }finally{release.countDown();t.join(5000);}
        assertFalse(t.isAlive());assertNull(error.get());
        b.run(NORMAL,()->{b.require(1);return null;});
    }
    @Test public void nestingIsLexicalAndFailureReleasesOwnership()throws Exception {
        var root=temp.newFolder().toPath();var a=owner(root,100,0,1000);
        assertThrows(IOException.class,()->a.run(NORMAL,()->a.run(NORMAL,()->{
            a.require(1);throw new IOException("nested failure");
        })));
        a.run(NORMAL,()->{a.require(1);return null;});
    }
    @Test public void capacityFloorOverflowAndIndependentAllocationProbe()throws Exception {
        var root=temp.newFolder().toPath();var a=owner(root,100,30,50);
        a.run(NORMAL,()->{
            a.require(20);
            assertThrows(IOException.class,()->a.require(21));
            assertThrows(IOException.class,()->a.require(Long.MAX_VALUE));
            return null;
        });
        var b=new StorageOwnership(root,100,30,p->1000,p->40,p->0);
        b.run(NORMAL,()->{assertThrows(IOException.class,()->b.require(11));return null;});
    }
    @Test public void cancellationBeforeAcquisitionDoesNotMutate()throws Exception {
        var root=temp.newFolder().toPath();var a=owner(root,100,0,1000);
        var c=new VirtualSdGenerationStore.TransactionControl(){
            public void checkCancellation()throws IOException{throw new IOException("cancelled");}
            public boolean authorizePublication(String id){return false;}
            public void publicationResolved(String id,VirtualSdGenerationStore.Outcome o){}
        };
        assertThrows(IOException.class,()->a.run(c,()->{fail("cancelled body");return null;}));
        assertFalse(Files.exists(root.resolve(StorageOwnership.LOCK_NAME)));
    }
    @Test public void malformedLockOrLinkedDataFailsClosed()throws Exception {
        var root=temp.newFolder().toPath();var a=owner(root,100,0,1000);
        Files.write(root.resolve(StorageOwnership.LOCK_NAME),new byte[]{1});
        assertThrows(IOException.class,()->a.run(NORMAL,()->null));
        // Only our synthetic test file, not any existing application lock.
        Files.delete(root.resolve(StorageOwnership.LOCK_NAME));
        Files.createSymbolicLink(root.resolve("link"),root.resolve("missing"));
        a.run(NORMAL,()->{assertThrows(IOException.class,()->a.require(1));return null;});
    }
    @Test public void coordinatedReceiptCannotBypassAnotherOwner()throws Exception {
        var root=temp.newFolder().toPath();var a=owner(root,1024*1024,0,1024*1024);
        var b=owner(root,1024*1024,0,1024*1024);
        var receipts=new SessionReceiptStore(root.resolve("session-receipts"),SessionReceiptStore.NO_FAULTS,b);
        String game="a".repeat(64);
        a.run(NORMAL,()->{
            assertThrows(IOException.class,()->receipts.publish(SessionReceiptStore.Console.DS,game,SessionReceiptStore.State.RUNNING));
            assertFalse(Files.exists(root.resolve("session-receipts")));return null;
        });
        assertEquals(SessionReceiptStore.State.RUNNING,
                receipts.publish(SessionReceiptStore.Console.DS,game,SessionReceiptStore.State.RUNNING).state);
    }
}
