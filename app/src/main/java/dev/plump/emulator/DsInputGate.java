package dev.plump.emulator;

/**
 * DS pause can run off the UI thread. Native input is cleared under this
 * monitor, but only the UI thread may release the views' pointer ownership.
 * No new input may reach the core between those two steps, even on a fast resume.
 */
final class DsInputGate {
    private volatile long stopped;
    private long cleared; // UI thread only

    // Called under the same monitor as the native reset, never while waiting on UI.
    synchronized long stop() { return ++stopped; }

    // UI admission and (under this monitor) the final native write both check this.
    boolean ready() { return cleared == stopped; }

    void resetOnUiThread(long ticket, Runnable releaseViews) {
        if (ticket != stopped || ticket == cleared) return;
        releaseViews.run();
        // A second stop during release leaves the gate closed for its own reset.
        cleared = ticket;
    }
}
