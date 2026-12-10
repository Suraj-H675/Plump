package dev.plump.emulator;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.os.Process;
import android.system.Os;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

final class PinnedCheckpointIdentity {
    static final int CAP_SIZE = 1;
    static final int CAP_SERIALIZE = 2;
    static final int CAP_UNSERIALIZE = 4;
    static final int CAP_API_VERSION = 8;
    static final int REQUIRED_CAPABILITIES = CAP_SIZE | CAP_SERIALIZE | CAP_UNSERIALIZE | CAP_API_VERSION;
    static final String MGBA_REVISION = "d58ea8a86f30598fbf3958585de3d33028535072";
    // Source/build provenance only. Android installs the Gradle-stripped ELF, not this input file.
    static final String MGBA_UNSTRIPPED_INPUT_SHA256 = "1e3b8e0df2ba0d1fe0afae691fdae4e10c97180dd688e4e66b682819e7abbfb2";
    // Pin each packaged variant independently. If future stripping differs, packaging regression fails closed.
    static final String MGBA_DEBUG_PACKAGED_SHA256 = "f5875696c8157adfc2409df0a0859761e42ddf76033a286fca74196e0e838814";
    static final String MGBA_RELEASE_PACKAGED_SHA256 = "f5875696c8157adfc2409df0a0859761e42ddf76033a286fca74196e0e838814";
    static final String MELONDS_FRONTEND_REVISION = "f394adbacb5722ee97c1b37c8064da9a25818310";
    static final String MELONDS_CORE_REVISION = "16f127dbb587a73371827ce79689c5d237c4b59b";
    static final String MELONDS_UNSTRIPPED_INPUT_SHA256 = "cb98ff868f469a2c6c0637446f0ab4f0b221154ddad949a26250ad4938fb0990";
    static final String MELONDS_DEBUG_PACKAGED_SHA256 = "cb98ff868f469a2c6c0637446f0ab4f0b221154ddad949a26250ad4938fb0990";
    static final String MELONDS_RELEASE_PACKAGED_SHA256 = "cb98ff868f469a2c6c0637446f0ab4f0b221154ddad949a26250ad4938fb0990";

    private PinnedCheckpointIdentity() { }

    static CheckpointStore.Identity gba(Context context, String romSha256, int apiVersion) throws IOException {
        return mgba(context, SessionReceiptStore.Console.GBA, romSha256, apiVersion);
    }

    static CheckpointStore.Identity mgba(Context context, SessionReceiptStore.Console cartridge,
                                        String romSha256, int apiVersion) throws IOException {
        if (cartridge == null || !cartridge.isGameBoyFamily())
            throw new IOException("Unsupported mGBA cartridge identity");
        return create(context, cartridge.storageName(), romSha256, "mgba-libretro", MGBA_REVISION,
                "none", "libmgba_libretro.so", apiVersion);
    }

    static CheckpointStore.Identity ds(Context context, String romSha256, int apiVersion) throws IOException {
        return create(context, "ds", romSha256, "melonds-libretro-ds", MELONDS_CORE_REVISION,
                MELONDS_FRONTEND_REVISION, "libmelondsds_libretro.so", apiVersion);
    }

    private static CheckpointStore.Identity create(Context context, String console, String romSha256,
                                                    String coreId, String revision, String frontendRevision,
                                                    String binaryName, int apiVersion) throws IOException {
        if (context == null) throw new IOException("Checkpoint context is unavailable");
        ApplicationInfo application = context.getApplicationInfo();
        if (application == null || application.nativeLibraryDir == null)
            throw new IOException("Installed checkpoint core directory is unavailable");
        boolean debuggable = (application.flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        String expectedBinary = packagedDigestForVariant(coreId, debuggable);
        File binary = new File(application.nativeLibraryDir, binaryName);
        String actualBinary = verifyInstalledBinary(binary, expectedBinary, coreId);
        if ("production".equals(BuildConfig.FLAVOR)) ProductionSaveRoots.open(context);
        return new CheckpointStore.Identity(console, romSha256, coreId, revision,
                frontendRevision, actualBinary, producerAbi(Process.is64Bit(), Os.uname().machine, processMachine(),
                        Build.SUPPORTED_ABIS), apiVersion);
    }

    // Both production APKs are built and byte-verified for ARM64 only. Preserve the
    // historical native identity; never equate a translated machine state with it.
    // Device capability order is a preference, not the ABI of a loaded library.
    static String producerAbi(boolean process64Bit, String kernelMachine, int processMachine, String[] supported)
            throws IOException {
        boolean supportsArm64 = false;
        if (supported != null) {
            for (String abi : supported) supportsArm64 |= "arm64-v8a".equals(abi);
        }
        if (process64Bit && supportsArm64) {
            if ("aarch64".equals(kernelMachine) && processMachine == EM_AARCH64) return "arm64-v8a";
            if ("x86_64".equals(kernelMachine) && processMachine == EM_X86_64) return "arm64-v8a.on-x86_64";
        }
        throw new IOException("Cannot verify the execution environment of the installed ARM64 core");
    }

    private static final int EM_AARCH64 = 183;
    private static final int EM_X86_64 = 62;

    static int processMachine() throws IOException {
        // Read only this process's executable, never any other app or process.
        try (FileInputStream input = new FileInputStream("/proc/self/exe")) {
            byte[] header = elfHeader(input);
            int type = unsigned16(header, 16);
            if (type != 2 && type != 3) throw new IOException("Unknown Android process executable format");
            return unsigned16(header, 18);
        }
    }

    private static int unsigned16(byte[] bytes, int offset) {
        return (bytes[offset] & 0xff) | ((bytes[offset + 1] & 0xff) << 8);
    }

    private static byte[] elfHeader(FileInputStream input) throws IOException {
        byte[] header = new byte[64];
        int seen = 0;
        while (seen < header.length) {
            int part = input.read(header, seen, header.length - seen);
            if (part < 0) break;
            seen += part;
        }
        if (seen != header.length || header[0] != 0x7f || header[1] != 'E'
                || header[2] != 'L' || header[3] != 'F' || header[4] != 2
                || header[5] != 1 || header[6] != 1)
            throw new IOException("Installed binary does not match a 64-bit little-endian ELF");
        return header;
    }

    static String packagedDigestForVariant(String coreId, boolean debuggable) throws IOException {
        if ("mgba-libretro".equals(coreId))
            return debuggable ? MGBA_DEBUG_PACKAGED_SHA256 : MGBA_RELEASE_PACKAGED_SHA256;
        if ("melonds-libretro-ds".equals(coreId))
            return debuggable ? MELONDS_DEBUG_PACKAGED_SHA256 : MELONDS_RELEASE_PACKAGED_SHA256;
        throw new IOException("No packaged checkpoint core pin for " + coreId);
    }

    static String verifyInstalledBinary(File binary, String expectedBinary, String coreId) throws IOException {
        String actualBinary = digestArm64SharedObject(binary);
        if (!expectedBinary.equals(actualBinary))
            throw new IOException("Installed " + coreId + " binary does not match the checkpoint pin");
        return actualBinary;
    }

    private static String digestArm64SharedObject(File file) throws IOException {
        if (!file.isFile()) throw new IOException("Installed checkpoint core binary is unavailable");
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            try (FileInputStream input = new FileInputStream(file)) {
                // Identify and hash the same open file. Build-time checks also verify
                // every native archive entry; these checks bind a save to its installed core.
                byte[] header = elfHeader(input);
                if (unsigned16(header, 16) != 3 || unsigned16(header, 18) != EM_AARCH64)
                    throw new IOException("Installed binary does not match an ARM64 shared object");
                digest.update(header);
                int count;
                while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            }
            StringBuilder out = new StringBuilder(64);
            for (byte value : digest.digest()) out.append(String.format(Locale.ROOT, "%02x", value & 255));
            return out.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
}
