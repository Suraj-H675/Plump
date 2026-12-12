package dev.plump.emulator;

import java.util.concurrent.locks.LockSupport;

/** Both hosts clear their running flag before waiting for these loops to stop. */
final class GameplayThreads {
    private GameplayThreads() {}

    static boolean joinCore(Thread core) {
        if (core == null) return true;
        // Wake the frame timer without interrupting FileChannel I/O. The core may
        // be between publishing a cartridge record and committing its selector.
        LockSupport.unpark(core);
        return awaitStop(core);
    }

    static boolean joinAudio(Thread audio) {
        if (audio == null) return true;
        audio.interrupt();
        return awaitStop(audio);
    }

    private static boolean awaitStop(Thread thread) {
        try {
            thread.join(1800);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
        return !thread.isAlive();
    }
}
