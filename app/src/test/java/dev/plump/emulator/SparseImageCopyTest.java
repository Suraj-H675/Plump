package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.*;

public final class SparseImageCopyTest {
    @Rule public final TemporaryFolder tmp=new TemporaryFolder();
    private static final int SIZE=1024*1024;
    private static final VirtualSdGenerationStore.TransactionControl NORMAL=VirtualSdGenerationStore.NO_CANCELLATION;
    private static final VirtualSdGenerationStore.ImageAllocation NONE=(p,n)->false;
    private static final SparseImageCopy.Evidence SILENT=(s,t,w,a,n,b,c,v)->{};
    private static final CheckpointStore.Identity ID=new CheckpointStore.Identity("ds","a".repeat(64),
            "melondsds-libretro","b".repeat(40),"c".repeat(40),"d".repeat(64),"x86_64",1);

    @Test public void exactMixedTrailingAndEntropyImages() throws Exception {
        for(int kind=0;kind<4;kind++) {
            byte[] b=new byte[SIZE+17];
            if(kind==1) { b[0]=1;b[4095]=2;b[65536]=3;b[SIZE-1]=4; }
            if(kind==2) new Random(123).nextBytes(b);
            if(kind==3) b[b.length-1]=9;
            Path root=tmp.newFolder().toPath(),source=root.resolve("source"),target=root.resolve("target");
            Files.write(source,b);
            AtomicLong writes=new AtomicLong();
            SparseImageCopy.copy(source,target,NORMAL,NONE,false,null,(s,t,w,a,n,x,c,v)->writes.set(x));
            assertArrayEquals(b,Files.readAllBytes(target));assertArrayEquals(b,Files.readAllBytes(source));
            if(kind==2) assertEquals(b.length,writes.get());
            else assertTrue(writes.get()<=5*4096+1);
        }
    }
    @Test public void writableFallbackIsDenseAndReservedCopySkipsOnlyZeros() throws Exception {
        Path r=tmp.newFolder().toPath(), source=r.resolve("source");
        byte[] b=new byte[SIZE]; b[4096]=1; Files.write(source,b);
        SparseImageCopy.copy(source,r.resolve("dense"),NORMAL,NONE,true,null,(s,t,w,a,n,x,c,v)->{
            assertFalse(a); assertEquals(SIZE,x);
        });
        // Synthetic allocator tests copy semantics, not physical reservation.
        SparseImageCopy.copy(source,r.resolve("reserved"),NORMAL,(p,n)->{
            try(RandomAccessFile f=new RandomAccessFile(p.toFile(),"rw")) { f.setLength(n); }return true;
        },true,null,(s,t,w,a,n,x,c,v)->{ assertTrue(a);assertEquals(4096,x); });
        assertArrayEquals(b,Files.readAllBytes(r.resolve("reserved")));
    }
    @Test public void wrongAllocationAndDestinationAndHashRejected() throws Exception {
        Path r=tmp.newFolder().toPath(),s=r.resolve("source"); Files.write(s,new byte[SIZE]);
        assertThrows(IOException.class,()->SparseImageCopy.copy(s,r.resolve("badallocation"),NORMAL,
                (p,n)->true,true,null,SILENT));
        assertThrows(IOException.class,()->SparseImageCopy.copy(s,r.resolve("allocfail"),NORMAL,
                (p,n)->{throw new IOException("allocation denied");},true,null,SILENT));
        assertThrows(IOException.class,()->SparseImageCopy.copy(s,r.resolve("wronghash"),NORMAL,NONE,false,
                "0".repeat(64),SILENT));
        assertThrows(IOException.class,()->SparseImageCopy.copy(s,s,NORMAL,NONE,false,null,SILENT));
        assertEquals(SIZE,Files.size(s));
    }
    @Test public void cancellationLeavesOnlyOwnedPartialCopy() throws Exception {
        Path r=tmp.newFolder().toPath(),s=r.resolve("source"),t=r.resolve("partial");
        byte[] b=new byte[SIZE];new Random(1).nextBytes(b);Files.write(s,b);
        AtomicLong calls=new AtomicLong();
        assertThrows(IOException.class,()->SparseImageCopy.copy(s,t,new VirtualSdGenerationStore.TransactionControl(){
            public void checkCancellation() throws IOException {if(calls.incrementAndGet()>10)throw new IOException("cancel");}
            public boolean authorizePublication(String id){return false;}
            public void publicationResolved(String id,VirtualSdGenerationStore.Outcome outcome){}
        },NONE,false,null,SILENT));
        assertTrue(Files.exists(t));assertTrue(Files.size(t)<SIZE);
        assertArrayEquals(b,Files.readAllBytes(s));
    }
    @Test public void corruptClosedCandidateAndCapacityDenialPreserveHead() throws Exception {
        for(boolean corrupt:new boolean[]{true,false}) {
            Path r=tmp.newFolder().toPath(), seed=r.resolve("seed");Files.write(seed,new byte[SIZE]);
            AtomicBoolean armed=new AtomicBoolean();
            var store=new VirtualSdGenerationStore(r.resolve("canonical"),ID,"canonical",SIZE,
                    SparseImageCopyTest::sync,p->{if(Files.size(p)!=SIZE)throw new IOException("size");},p->{},
                    StorageCapacity.host(),NONE,(s,t,w,a,n,x,c,v)->{
                        if(armed.get()&&!w&&corrupt)
                            try(var f=FileChannel.open(t,StandardOpenOption.WRITE)){f.write(ByteBuffer.wrap(new byte[]{99}));f.force(true);}
                    },n->{if(armed.get()&&!corrupt)throw new IOException("additional capacity denied");});
            var head=store.initialize(seed);
            var working=store.openSession();
            try(var f=FileChannel.open(working.imageFile,StandardOpenOption.WRITE)){f.write(ByteBuffer.wrap(new byte[]{2}));f.force(true);}
            armed.set(true);
            var result=store.commitTransaction(working,receipt(),"none",UUID.randomUUID().toString(),NORMAL);
            assertEquals(VirtualSdGenerationStore.Outcome.NOT_COMMITTED,result.outcome);
            assertEquals(head.id,store.currentForWrite().id);
            assertArrayEquals(new byte[SIZE],Files.readAllBytes(head.imageFile));
            assertEquals(2,Files.readAllBytes(working.imageFile)[0]);
            assertFalse(Files.exists(r.resolve("canonical/PENDING_TRANSACTION.vsd")));
        }
    }
    @Test public void committedSparseReplacementPreservesRollbackAndExactBytes() throws Exception {
        Path r=tmp.newFolder().toPath(),seed=r.resolve("seed");Files.write(seed,new byte[SIZE]);
        var store=new VirtualSdGenerationStore(r.resolve("canonical"),ID,"canonical",SIZE,
                SparseImageCopyTest::sync,p->{if(Files.size(p)!=SIZE)throw new IOException("size");},p->{},
                StorageCapacity.host(),NONE,SILENT,n->{});
        var first=store.initialize(seed);var w=store.openSession();
        try(var f=FileChannel.open(w.imageFile,StandardOpenOption.WRITE)){f.position(8192);f.write(ByteBuffer.wrap(new byte[]{3}));f.force(true);}
        byte[] exact=Files.readAllBytes(w.imageFile);
        var second=store.commit(w,receipt());
        assertEquals(2,second.sequence);assertEquals(first.id,second.parentGenerationId);
        assertArrayEquals(exact,Files.readAllBytes(second.imageFile));
        assertArrayEquals(new byte[SIZE],Files.readAllBytes(first.imageFile));
        assertEquals(second.id,store.currentForWrite().id);
    }
    private static VirtualSdGenerationStore.CoreCloseReceipt receipt(){
        return new VirtualSdGenerationStore.CoreCloseReceipt(1,4,0,0,SIZE,0,0,0,0,
                false,false,true,true,true,true,true,true);
    }
    private static void sync(Path p)throws IOException {
        try(var c=FileChannel.open(p,StandardOpenOption.READ)){c.force(true);}
    }
}
