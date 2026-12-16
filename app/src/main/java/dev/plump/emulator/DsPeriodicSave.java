package dev.plump.emulator;

import java.io.IOException;
import java.util.concurrent.ThreadFactory;

/** Single frame-thread producer. The transition owner joins the producer
 * before drain. A writer never touches JNI or queues another snapshot. */
final class DsPeriodicSave {
    private final ThreadFactory workers;
    private Thread writer;
    private volatile boolean unresolved;
    private volatile boolean retryAtStop;
    // Accessed by a single writer; its successor observes termination first.
    private boolean writeAttempted;
    private boolean timedOut;
    private boolean finished = true;
    private Runnable afterCompletion;

    DsPeriodicSave() {
        this(job -> new Thread(job, "Plump-DS-save"));
    }
    DsPeriodicSave(ThreadFactory workers) {
        this.workers = workers;
    }

    boolean needsAttention() { return unresolved || retryAtStop; }
    boolean publicationUncertain() { return unresolved; }

    boolean capture(CheckpointStore.Identity identity, String gameId, GameSaveStore canonical,
                    ActiveTimelineStore timelines, Runnable onFailure) {
        // Observe termination before rechecking the worker's final latch.
        if ((writer != null && writer.isAlive()) || needsAttention()) return false;
        final byte[] snapshot;
        try {
            if (identity == null || !"ds".equals(identity.console) ||
                    !identity.romSha256.equals(gameId) || canonical == null || timelines == null)
                throw new IOException("Missing DS save owner");
            int size = NativeDs.saveSize();
            if (size < 0 || size > 1024 * 1024) throw new IOException("Unsupported DS save size");
            // JNI returns a new independent array, never a live view of SRAM.
            snapshot = size == 0 ? null : NativeDs.snapshot();
            if (size > 0 && (snapshot == null || snapshot.length != size))
                throw new IOException("No complete DS save snapshot");
            Thread task = workers.newThread(() -> {
                boolean verified = false;
                boolean unpublishedRetry = false;
                writeAttempted = false;
                try {
                    if (snapshot == null) timelines.assertNoNativeSave(identity, null, canonical);
                    else {
                        ActiveTimelineStore.NativeFlushResult result = timelines.flushCanonicalNativeForWorker(
                                identity, canonical, snapshot, () -> writeAttempted = true);
                        unpublishedRetry = result == ActiveTimelineStore.NativeFlushResult.RETRYABLE_UNPUBLISHED;
                        if (!unpublishedRetry && (result != ActiveTimelineStore.NativeFlushResult.VERIFIED ||
                                !timelines.matchesVerifiedNative(identity, null, canonical, snapshot)))
                            throw new IOException("DS save readback failed");
                    }
                    verified = !unpublishedRetry;
                } catch (ActiveTimelineStore.SaveReadRefused unavailable) {
                    // No record was attempted; the timeline holds the exact binding for the manual retry.
                    unpublishedRetry = true;
                } catch (IOException | RuntimeException | OutOfMemoryError failure) {
                    // Preserve the exact recovery boundary in the finally block.
                } finally {
                    try {
                        if (!verified) {
                            if (writeAttempted && !unpublishedRetry) unresolved = true;
                            else retryAtStop = true;
                            onFailure.run();
                        }
                    } finally {
                        complete();
                    }
                }
            });
            if (task == null || task.getState() != Thread.State.NEW)
                throw new IOException("No fresh DS save worker");
            synchronized (this) { finished = false; }
            writer = task;
            task.start();
            return true;
        } catch (IOException | RuntimeException | OutOfMemoryError unavailable) {
            // Capture or startup failed before normal publication. No stale
            // snapshot retry: require a fresh verified save after quiescence.
            retryAtStop = true;
            onFailure.run();
            return false;
        }
    }

    boolean drain() {
        if (writer != null && !GameplayThreads.awaitStop(writer)) {
            synchronized (this) { timedOut = true; }
            return false;
        }
        synchronized (this) { timedOut = false; }
        if (unresolved) return false;
        writer = null;
        retryAtStop = false;
        return true;
    }

    // Only the retiring host registers, and only after a failed bounded join.
    // Completion is a signal to try close again, never permission to unload.
    boolean afterTimedOutDrain(Runnable retry) {
        synchronized (this) {
            if (!timedOut || unresolved || afterCompletion != null) return false;
            timedOut = false;
            if (!finished) {
                afterCompletion = retry;
                return true;
            }
        }
        retry.run();
        return true;
    }

    private void complete() {
        Runnable notify;
        synchronized (this) {
            finished = true;
            notify = afterCompletion;
            afterCompletion = null;
        }
        if (notify != null) notify.run();
    }
}
