package dev.plump.emulator;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.TimeUnit;

/** Standalone fork-only probe. Process exit is the explicit end of this orphaned lease. */
public final class LeaseReachabilityProbe {
    private static final class Observation {
        final WeakReference<PermanentFileLease> lease;
        final WeakReference<Object> control;
        Observation(WeakReference<PermanentFileLease> lease, WeakReference<Object> control) {
            this.lease=lease;
            this.control=control;
        }
    }

    private static Observation observeAbandonedLease(Path path, ReferenceQueue<Object> queue)
            throws Exception {
        PermanentFileLease lease=PermanentFileLease.acquire(path,true,false);
        lease.requireValid();
        // No strong reference to the lease escapes this helper.
        return new Observation(new WeakReference<>(lease,queue),
                new WeakReference<>(new Object(),queue));
    }

    public static void main(String[] args) throws Exception {
        Path path=Path.of(args[0]);
        if (args.length==2 && args[1].equals("remote-try-lock")) {
            // Probe from a DIFFERENT process, so this probe cannot close a descriptor
            // belonging to the owner's POSIX record lock.
            try (FileChannel c=FileChannel.open(path,StandardOpenOption.READ,StandardOpenOption.WRITE);
                 FileLock acquired=c.tryLock()) {
                if (acquired!=null) throw new AssertionError("Another process obtained the exclusive lock");
            }
            return;
        }
        ReferenceQueue<Object> queue=new ReferenceQueue<>();
        Observation observed=observeAbandonedLease(path,queue);
        boolean collectedControl=false, collectedLease=false;
        long start=System.nanoTime();
        while (!collectedControl && !collectedLease
                && System.nanoTime()-start<TimeUnit.SECONDS.toNanos(4)) {
            System.gc();
            var collected=queue.remove(40);
            do {
                if (collected==observed.control) collectedControl=true;
                if (collected==observed.lease) collectedLease=true;
                collected=queue.poll();
            } while (collected!=null);
        }
        if (!collectedControl && !collectedLease)
            throw new AssertionError("Inconclusive: no reference-queue GC witness");
        if (collectedLease || observed.lease.get()==null)
            throw new AssertionError("GC collected the lease despite the active registration");
        // After the positive GC witness, verify the lease is still enforced outside this JVM.
        Process child=new ProcessBuilder(
                Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",System.getProperty("java.class.path"),
                LeaseReachabilityProbe.class.getName(),path.toString(),"remote-try-lock")
                .inheritIO().start();
        try {
            if (!child.waitFor(8,TimeUnit.SECONDS) || child.exitValue()!=0)
                throw new AssertionError("Exclusive lock not established in another process");
        } finally { if (child.isAlive()) child.destroyForcibly(); }
        System.out.println("PASS: GC confirmed independently; retained descriptor still excludes another process");
    }
}
