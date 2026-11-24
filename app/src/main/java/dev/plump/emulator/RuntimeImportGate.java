package dev.plump.emulator;

import java.io.IOException;

/** A canceled provider read may be detached from gameplay, but native
 * inspection must finish before the previous core may resume. */
final class RuntimeImportGate {
    private boolean inspecting;
    private volatile boolean canceled;
    synchronized void beginInspection()throws IOException {
        if(canceled)throw new IOException("ROM import canceled");
        inspecting=true;
    }
    synchronized boolean cancel() {
        canceled=true;
        return !inspecting;
    }
    boolean isCanceled(){return canceled;}
}
