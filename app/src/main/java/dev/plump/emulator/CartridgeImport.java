package dev.plump.emulator;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Reads one document off the UI thread; only a current, resumed owner may apply it. */
final class CartridgeImport {
    enum Started { YES, BUSY, CLOSED }

    interface Result {
        void ready(byte[] bytes, String warning);
    }

    // A provider can stop responding inside open(), read() or close(). Cancel
    // discards its result but must not free the worker slot until it returns.
    private static final AtomicBoolean READING = new AtomicBoolean();
    private final Executor ui;
    private Request active;
    private boolean foreground;
    private boolean closed;

    private static final class Request {
        final AtomicBoolean abandoned = new AtomicBoolean();
        final Result callback;
        byte[] bytes;
        String warning;
        boolean ready;

        Request(Result callback) { this.callback = callback; }
    }

    CartridgeImport(Executor ui) { this.ui = ui; }

    // All coordinator methods other than read() run on the UI dispatcher.
    Started start(RuntimeRomReader.Cartridge kind, RuntimeRomReader.Document document, Result result) {
        if (closed) return Started.CLOSED;
        if (active != null || !READING.compareAndSet(false, true)) return Started.BUSY;
        try {
            Request request = new Request(result);
            active = request;
            AtomicBoolean abandoned = request.abandoned;
            var target = new WeakReference<>(this);
            new Thread(() -> read(kind, document, abandoned, target), "Plump-cartridge-reader").start();
            return Started.YES;
        } catch (RuntimeException | OutOfMemoryError failed) {
            active = null;
            READING.set(false);
            return Started.BUSY;
        }
    }

    private static void read(RuntimeRomReader.Cartridge kind, RuntimeRomReader.Document document,
                             AtomicBoolean abandoned, WeakReference<CartridgeImport> target) {
        byte[] bytes = null;
        String warning = null;
        try {
            bytes = RuntimeRomReader.readSelected(kind, document, abandoned::get);
        } catch (IOException failure) {
            warning = failure.getMessage();
        } catch (RuntimeException failure) {
            warning = "The document provider could not supply this cartridge.";
        } finally {
            READING.set(false);
        }
        CartridgeImport owner = target.get();
        if (owner == null || abandoned.get()) return;
        byte[] loaded = bytes;
        String message = warning;
        try {
            owner.ui.execute(() -> owner.complete(abandoned, loaded, message));
        } catch (RejectedExecutionException ignored) {
            // The UI dispatcher has stopped; do not invoke a stale Activity directly.
        }
    }

    private void complete(AtomicBoolean token, byte[] bytes, String warning) {
        Request request = active;
        if (request == null || request.abandoned != token || token.get()) return;
        request.bytes = bytes;
        request.warning = warning;
        request.ready = true;
        deliver();
    }

    private void deliver() {
        Request request = active;
        if (!foreground || request == null || !request.ready) return;
        active = null;
        request.callback.ready(request.bytes, request.warning);
    }

    void resume() {
        foreground = true;
        deliver();
    }

    boolean pause() {
        foreground = false;
        return cancel();
    }

    boolean cancel() {
        Request request = active;
        if (request == null) return false;
        request.abandoned.set(true);
        active = null;
        return true;
    }

    void close() {
        closed = true;
        pause();
    }
}
