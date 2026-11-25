package dev.plump.emulator;

import android.content.Context;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * Disposable E4B/E4C-only, non-authoritative evidence. App-private and capped at
 * 64 KiB; journal failures never change native save results. Logcat is not an
 * adequate receipt on devices that suppress application log tags.
 */
final class E4JourneyEvidence {
    static final long MAX_BYTES = 64 * 1024;
    private E4JourneyEvidence() { }

    static synchronized void record(Context context, String event) {
        if (!BuildConfig.E4B_JOURNEY || context == null ||
                !(BuildConfig.E4M_RUNTIME ? E4MAdmission.PACKAGE.equals(context.getPackageName()) : BuildConfig.E4L_GENERAL ? E4LFixtureCatalog.PACKAGE.equals(context.getPackageName()) :
                        BuildConfig.E4K_COORDINATED ?
                        E4SdBridge.E4K_PACKAGE.equals(context.getPackageName()) :
                        BuildConfig.E4J_SPARSE ?
                        E4SdBridge.E4J_PACKAGE.equals(context.getPackageName()) :
                        BuildConfig.E4H_PROVISIONING ?
                        E4SdBridge.E4H_PACKAGE.equals(context.getPackageName()) :
                        BuildConfig.E4G_INJECTION_CANDIDATE ?
                        E4SdBridge.E4G_PACKAGE.equals(context.getPackageName()) :
                        BuildConfig.E4E_CLEAN_FINALIZE ?
                        E4SdBridge.E4E_PACKAGE.equals(context.getPackageName()) :
                        BuildConfig.E4D_PORTABLE ?
                        E4SdBridge.E4D_EXPORT_PACKAGE.equals(context.getPackageName()) ||
                        E4SdBridge.E4D_RECOVER_PACKAGE.equals(context.getPackageName()) :
                        BuildConfig.E4C_HISTORY ?
                        E4SdBridge.E4C_PACKAGE.equals(context.getPackageName()) :
                        E4SdBridge.E4B_PACKAGE.equals(context.getPackageName())) ||
                event == null || event.length() > 350 || event.indexOf('\n') != -1 ||
                event.indexOf('\r') != -1) return;
        try {
            Path path = context.getFilesDir().toPath().resolve(BuildConfig.E4M_RUNTIME ? "e4m-runtime-evidence.log" : BuildConfig.E4L_GENERAL ? "e4l-general-evidence.log" : BuildConfig.E4K_COORDINATED ?
                    "e4k-coordinated-evidence.log" : BuildConfig.E4J_SPARSE ?
                    "e4j-sparse-evidence.log" : BuildConfig.E4H_PROVISIONING ?
                    "e4h-provisioning-evidence.log" : BuildConfig.E4G_INJECTION_CANDIDATE ?
                    "e4g-injection-evidence.log" : BuildConfig.E4E_CLEAN_FINALIZE ?
                    "e4e-clean-finalize-evidence.log" : BuildConfig.E4D_PORTABLE ?
                    "e4d-portable-evidence.log" : BuildConfig.E4C_HISTORY ?
                    "e4c-history-evidence.log" : "e4b-journey-evidence.log");
            if (Files.isSymbolicLink(path)) return;
            long existing = Files.exists(path) ? Files.size(path) : 0;
            byte[] line = (android.os.SystemClock.elapsedRealtime() + " " + event + "\n")
                    .getBytes(StandardCharsets.UTF_8);
            if (existing + line.length > (BuildConfig.E4M_RUNTIME?512*1024:MAX_BYTES)) return;
            try (FileChannel out = FileChannel.open(path,
                    StandardOpenOption.WRITE, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                ByteBuffer buffer = ByteBuffer.wrap(line);
                while (buffer.hasRemaining()) out.write(buffer);
                if (event.startsWith("E4O_") || event.startsWith("E4N_") || event.startsWith("E4M_") || event.startsWith("E4L_") || event.startsWith("COMMITTED ") || event.startsWith("COLD_READBACK ") ||
                        event.startsWith("SAVE_AND_CLOSE ") || event.startsWith("RECOVERY_CHOICE ") ||
                        event.startsWith("PROVISION") || event.startsWith("SPARSE_COPY "))
                    out.force(true);
            }
        } catch (IOException | RuntimeException failure) {
            Log.w("PlumpE4B", "Optional local test evidence unavailable", failure);
        }
    }
}
