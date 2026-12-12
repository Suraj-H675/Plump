package dev.plump.emulator;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

public final class DsInputGateTest {
    @Test public void workerStopDuringDownCannotLeakInputToResumedGame() {
        DsInputGate gate = new DsInputGate();
        AtomicLong ticket = new AtomicLong();
        ButtonInputState buttons = new ButtonInputState(() -> {
            boolean accepted = gate.ready();
            if (ticket.get() == 0) {
                // Force a stop after admission but before the UI registers this finger.
                Thread worker = new Thread(() -> ticket.set(gate.stop()));
                worker.start();
                try {
                    worker.join(2000);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(ex);
                }
                assertFalse(worker.isAlive());
            }
            return accepted;
        });
        buttons.press(7);
        buttons.beginFrame();
        buttons.sample(7, 256);
        assertEquals(256, buttons.mask());
        synchronized (gate) {
            assertFalse(gate.ready()); // Final native write is forbidden.
        }
        gate.resetOnUiThread(ticket.get(), buttons::clear);
        assertTrue(gate.ready());
        buttons.press(3);
        buttons.beginFrame();
        buttons.sample(7, 256);
        buttons.sample(3, 1);
        assertEquals(1, buttons.mask());
    }

    @Test public void outdatedOrDuplicateResetCannotReleaseNewInput() {
        DsInputGate gate = new DsInputGate();
        long first = gate.stop();
        long second = gate.stop();
        gate.resetOnUiThread(first, () -> fail("stale reset"));
        assertFalse(gate.ready());
        gate.resetOnUiThread(second, () -> assertFalse(gate.ready()));
        assertTrue(gate.ready());
        gate.resetOnUiThread(second, () -> fail("second release"));
        assertTrue(gate.ready());
    }

    @Test public void nestedStopAndFailedReleaseBothLeaveInputClosed() {
        DsInputGate gate = new DsInputGate();
        long first = gate.stop();
        AtomicLong second = new AtomicLong();
        gate.resetOnUiThread(first, () -> second.set(gate.stop()));
        assertFalse(gate.ready());
        assertThrows(IllegalStateException.class, () ->
                gate.resetOnUiThread(second.get(), () -> { throw new IllegalStateException(); }));
        assertFalse(gate.ready());
        gate.resetOnUiThread(second.get(), () -> {});
        assertTrue(gate.ready());
    }
}
