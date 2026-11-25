package dev.plump.emulator;
import org.junit.Test;
import static org.junit.Assert.*;
import java.util.concurrent.*;
import java.io.IOException;

public class FrameCheckpointMailboxTest {
    private FrameCheckpointMailbox.Request take(FrameCheckpointMailbox m,long run)throws Exception{
        long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
        do {
            var r=m.take(run);if(r!=null)return r;
            Thread.sleep(1);
        }while(System.nanoTime()<end);
        throw new AssertionError("Missing request");
    }
    @Test public void claimedCaptureWaitsUntilCompleteDespiteCancellation()throws Exception{
        var m=new FrameCheckpointMailbox();
        var worker=Executors.newSingleThreadExecutor();
        try {
            var f=worker.submit(()->m.request(7));
            var r=take(m,7);
            m.cancelPending();
            assertFalse(f.isDone());
            assertThrows(IOException.class,()->m.request(8));
            var capture=new EmulatorSessionOwner.FrameCapture(7,50,CheckpointStore.Capture.unsupported(1,"test"));
            r.complete(capture,null);
            assertSame(capture,f.get(1,TimeUnit.SECONDS));
        } finally {worker.shutdownNow();}
    }
    @Test public void staleRequestCannotBeCaptured()throws Exception{
        var m=new FrameCheckpointMailbox();
        var worker=Executors.newSingleThreadExecutor();
        try {
            var f=worker.submit(()->m.request(7));
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
            while(!f.isDone()&&System.nanoTime()<end){assertNull(m.take(8));Thread.sleep(1);}
            var e=assertThrows(ExecutionException.class,()->f.get(1,TimeUnit.SECONDS));
            assertTrue(e.getCause() instanceof IOException);
        }finally{worker.shutdownNow();}
    }
    @Test public void queuedCancellationDoesNotLeakToNextRun()throws Exception{
        var m=new FrameCheckpointMailbox();
        var worker=Executors.newSingleThreadExecutor();
        try {
            var f=worker.submit(()->m.request(7));
            long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(1);
            while(!f.isDone()&&System.nanoTime()<end){m.cancelPending();Thread.sleep(1);}
            assertThrows(ExecutionException.class,()->f.get(1,TimeUnit.SECONDS));
            var next=worker.submit(()->m.request(8));
            var r=take(m,8);
            r.complete(new EmulatorSessionOwner.FrameCapture(8,80,CheckpointStore.Capture.unsupported(1,"test")),null);
            assertEquals(8,next.get(1,TimeUnit.SECONDS).run);
        }finally{worker.shutdownNow();}
    }
}
