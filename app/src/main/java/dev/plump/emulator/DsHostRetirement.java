package dev.plump.emulator;

import java.util.concurrent.Executor;

/** Main-thread coordinator for ordinary DS activities only. A replacement
 * cannot attach until the old owner has actually published CLOSED. */
final class DsHostRetirement implements RuntimeHostHandoff.Client<Void> {
    private final RuntimeHostHandoff<Void> queue;
    private final EmulatorSessionOwner sessions;
    private final DsPeriodicSave saves;
    private final Executor main;
    private final Runnable attach, waitNotice, blockedNotice;
    private EmulatorSessionOwner.HostToken retiring;
    private boolean destroyed, busy;

    DsHostRetirement(RuntimeHostHandoff<Void> queue, EmulatorSessionOwner sessions,
                     DsPeriodicSave saves, Executor main, Runnable attach,
                     Runnable waitNotice, Runnable blockedNotice) {
        this.queue = queue;
        this.sessions = sessions;
        this.saves = saves;
        this.main = main;
        this.attach = attach;
        this.waitNotice = waitNotice;
        this.blockedNotice = blockedNotice;
    }

    void request() { if (!destroyed) queue.request(this); }
    boolean owns() { return !destroyed && queue.owns(this); }
    // The foreground Activity can be superseded and later become visible again
    // after its replacement withdrew. An explicit Open may reclaim the wait slot.
    void retry() {
        if (!destroyed) {
            queue.request(this);
            queue.retry(this);
        }
    }
    @Override public void granted(Void ignored) {
        if (destroyed) queue.retired(this, true, null);
        else attach.run();
    }
    @Override public void waiting() { if (!destroyed) waitNotice.run(); }
    @Override public void blocked() { if (!destroyed) blockedNotice.run(); }

    void destroy(EmulatorSessionOwner.HostToken token) {
        if (destroyed) return;
        destroyed = true;
        queue.withdrawn(this);
        if (!queue.owns(this)) return;
        if (token == null) {
            queue.retired(this, true, null);
            return;
        }
        retiring = token;
        retryRetirement();
    }

    @Override public void retryRetirement() {
        if (!destroyed || busy || retiring == null || !queue.owns(this)) return;
        final var token = retiring;
        busy = true;
        try {
            new Thread(() -> {
                boolean clean = false;
                try {
                    clean = sessions.isCurrentHost(token) && sessions.closeHost(token);
                } finally {
                    boolean retired = clean;
                    main.execute(() -> completed(token, retired));
                }
            }, "Plump-DS-retire").start();
        } catch (RuntimeException | OutOfMemoryError failure) {
            busy = false;
            queue.retired(this, false, null);
        }
    }

    private void completed(EmulatorSessionOwner.HostToken token, boolean retired) {
        if (!queue.owns(this) || retiring != token || !busy) return;
        if (!retired && saves.afterTimedOutDrain(() -> main.execute(() -> {
            if (queue.owns(this) && retiring == token && busy) {
                busy = false;
                retryRetirement();
            }
        }))) return;
        busy = false;
        if (retired) retiring = null;
        queue.retired(this, retired, null);
    }
}
