package dev.plump.emulator;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class CartridgeImportTest {
    private static final byte[] ROM = new byte[4096];
    private static final RuntimeRomReader.Cartridge DS = RuntimeRomReader.Cartridge.DS;
    private final BlockingQueue<Runnable> events = new LinkedBlockingQueue<>();

    private Runnable nextEvent() throws InterruptedException {
        Runnable event = events.poll(5, TimeUnit.SECONDS);
        assertNotNull("Background read did not emit a completion", event);
        return event;
    }

    @Test public void readDoesNotBlockOwnerAndCompletionWaitsForResume() throws Exception {
        var load = new CartridgeImport(events::add);
        var ownerThread = Thread.currentThread();
        var providerThread = new AtomicReference<Thread>();
        var result = new AtomicReference<byte[]>();
        assertEquals(CartridgeImport.Started.YES, load.start(DS, () -> {
            providerThread.set(Thread.currentThread());
            return new ByteArrayInputStream(ROM);
        }, (bytes, warning) -> {
            assertSame(ownerThread, Thread.currentThread());
            assertNull(warning);
            assertTrue(result.compareAndSet(null, bytes));
        }));
        nextEvent().run();
        assertNotNull(providerThread.get());
        assertNotSame(ownerThread, providerThread.get());
        assertNull(result.get());
        load.resume();
        assertArrayEquals(ROM, result.get());
        load.resume(); // No duplicate callback.
    }

    @Test public void cancelCannotAccumulateWorkersBehindAStalledProvider() throws Exception {
        var first = new CartridgeImport(events::add);
        var second = new CartridgeImport(events::add);
        var entered = new CountDownLatch(1);
        var mayReturn = new CountDownLatch(1);
        var provider = new AtomicReference<Thread>();
        var closed = new AtomicBoolean();
        first.resume();
        second.resume();
        try {
            assertEquals(CartridgeImport.Started.YES, first.start(DS, () -> {
                provider.set(Thread.currentThread());
                entered.countDown();
                try {
                    if (!mayReturn.await(5, TimeUnit.SECONDS)) throw new IOException("test timeout");
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    throw new IOException(stop);
                }
                return new ByteArrayInputStream(ROM) {
                    @Override public void close() { closed.set(true); }
                };
            }, (b, warning) -> fail("abandoned read reached the UI")));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(first.cancel());
            assertEquals(CartridgeImport.Started.BUSY, second.start(DS,
                    () -> { throw new AssertionError("second provider was opened"); }, (b, w) -> fail()));
        } finally {
            mayReturn.countDown();
            if (provider.get() != null) provider.get().join(5000);
        }
        assertTrue(closed.get());
        assertTrue(events.isEmpty());
        assertEquals(CartridgeImport.Started.YES, second.start(DS,
                () -> new ByteArrayInputStream(ROM), (b, w) -> assertArrayEquals(ROM, b)));
        nextEvent().run();
    }

    @Test public void callbackQueuedBeforePauseOrCloseCannotReplaceGameAfterwards() throws Exception {
        for (boolean destroy : new boolean[]{false, true}) {
            var load = new CartridgeImport(events::add);
            load.resume();
            assertEquals(CartridgeImport.Started.YES, load.start(DS, () -> new ByteArrayInputStream(ROM),
                    (b, w) -> fail("stale result reached game loader")));
            Runnable stale = nextEvent();
            if (destroy) {
                load.close();
                assertEquals(CartridgeImport.Started.CLOSED, load.start(DS, () -> {
                    throw new AssertionError("closed owner opened a file");
                }, (b, w) -> fail()));
            } else {
                assertTrue(load.pause());
                load.resume();
                assertEquals(CartridgeImport.Started.YES, load.start(DS, () -> new ByteArrayInputStream(ROM),
                        (b, w) -> assertArrayEquals(ROM, b)));
            }
            stale.run();
            if (!destroy) nextEvent().run();
        }
    }

    @Test public void deniedDocumentDoesNotDeliverBytesOrLeakDetails() throws Exception {
        var load = new CartridgeImport(events::add);
        var warning = new AtomicReference<String>();
        load.resume();
        assertEquals(CartridgeImport.Started.YES, load.start(DS,
                () -> { throw new SecurityException("provider/private/location"); }, (b, w) -> {
                    assertNull(b);
                    warning.set(w);
                }));
        nextEvent().run();
        assertNotNull(warning.get());
        assertFalse(warning.get().contains("provider/private/location"));
    }
}
