package dev.plump.emulator;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** One request, one frame-thread producer, one transition-owner consumer.
 * Only an unclaimed request may be canceled. An executing serializer must
 * finish before the transition owner can retire the core. */
final class FrameCheckpointMailbox {
    private final AtomicReference<Request> pending=new AtomicReference<>();
    static final class Request {
        final long run;
        private final AtomicInteger state=new AtomicInteger(); // 0 queued, 1 claimed, 2 done
        private final CountDownLatch done=new CountDownLatch(1);
        private EmulatorSessionOwner.FrameCapture result;
        private IOException failure;
        Request(long run){this.run=run;}
        boolean claim(){return state.compareAndSet(0,1);}
        void complete(EmulatorSessionOwner.FrameCapture value,IOException error) {
            if(!state.compareAndSet(1,2))throw new IllegalStateException("Unclaimed frame completion");
            result=value;failure=error;done.countDown();
        }
        void cancel(String reason) {
            if(state.compareAndSet(0,2)) {
                failure=new IOException(reason);done.countDown();
            }
        }
    }
    EmulatorSessionOwner.FrameCapture request(long run) throws IOException {
        return request(run,()->true);
    }
    EmulatorSessionOwner.FrameCapture request(long run,BooleanSupplier running) throws IOException {
        Request request=new Request(run);
        if(!pending.compareAndSet(null,request))throw new IOException("Frame checkpoint already pending");
        boolean interrupted=false;
        try {
            if(!running.getAsBoolean())request.cancel("Gameplay already stopped");
            try {
                if(!request.done.await(2000,TimeUnit.MILLISECONDS))
                    request.cancel("Frame checkpoint boundary timed out");
            } catch(InterruptedException e) {
                interrupted=true;request.cancel("Frame checkpoint canceled");
            }
            // If already claimed, do not abandon a live serializer. The same
            // transition owner remains responsible until its native call returns.
            while(true)try {request.done.await();break;}
            catch(InterruptedException e){interrupted=true;}
            if(request.failure!=null)throw request.failure;
            if(request.result==null)throw new IOException("Missing frame capture");
            return request.result;
        } finally {
            pending.compareAndSet(request,null);
            if(interrupted)Thread.currentThread().interrupt();
        }
    }
    Request take(long run) {
        Request r=pending.get();
        if(r==null || !r.claim())return null;
        if(r.run!=run) {
            r.complete(null,new IOException("Stale frame checkpoint run"));
            return null;
        }
        return r;
    }
    void cancelPending() {
        Request r=pending.get();
        if(r!=null)r.cancel("Frame checkpoint canceled before capture");
    }
}
