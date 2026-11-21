package dev.plump.emulator;

import android.content.Context;
import android.os.Build;
import android.os.StatFs;
import android.os.storage.StorageManager;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.zip.GZIPInputStream;

/**
 * E4-only bridge from normal DS host lifecycle to accepted E3 generations.
 * Not a production save provider. The exact package and core are checked before
 * any writable image is opened; every path stays under the new package UID.
 */
final class E4SdBridge {
    static final String E4A_PACKAGE = "dev.plump.emulator.e4slice";
    static final String E4B_PACKAGE = "dev.plump.emulator.e4journey";
    static boolean allowlistedPackage(String packageName, String expected, boolean e4b) {
        return expected != null && expected.equals(packageName) &&
                (e4b ? E4B_PACKAGE.equals(packageName) : E4A_PACKAGE.equals(packageName));
    }
    static final long IMAGE_BYTES = VirtualSdFat16Validator.IMAGE_BYTES;
    static final long FREE_FLOOR = (2L * 1024 + 768) * 1024 * 1024;
    private static final int MAX_IMAGES = 10; // 1,280 MiB total, including quarantines and seed.
    private static final String TAG = "PlumpE4A";
    private static final String CORE_REV = "16f127dbb587a73371827ce79689c5d237c4b59b";
    private static final String FRONTEND_REV = "f394adbacb5722ee97c1b37c8064da9a25818310";

    static final class Probe {
        final boolean supported;
        final boolean allocated;
        final long elapsedMs;
        final long freeAfter;
        Probe(boolean supported, boolean allocated, long elapsedMs, long freeAfter) {
            this.supported = supported;
            this.allocated = allocated;
            this.elapsedMs = elapsedMs;
            this.freeAfter = freeAfter;
        }
    }

    static final class Prepared {
        private boolean closeConsumed;
        final VirtualSdGenerationStore store;
        final VirtualSdGenerationStore.WorkingSession working;
        final VirtualSdGenerationStore.Generation previous;
        final long oldCounter;
        final int romId;
        final String romSha;
        final Probe probe;

        Prepared(VirtualSdGenerationStore store, VirtualSdGenerationStore.WorkingSession working,
                 VirtualSdGenerationStore.Generation previous, long oldCounter,
                 int romId, String romSha, Probe probe) {
            this.store = store;
            this.working = working;
            this.previous = previous;
            this.oldCounter = oldCounter;
            this.romId = romId;
            this.romSha = romSha;
            this.probe = probe;
        }

        VirtualSdGenerationStore.TransactionResult commitAfterNativeClose(long[] fields) throws IOException {
            if (closeConsumed) throw new IOException("RECOVERY_REQUIRED: duplicate native close or commit refused");
            closeConsumed = true;
            if (fields == null || fields.length != 22)
                throw new IOException("RECOVERY_REQUIRED: native close receipt unavailable");
            VirtualSdGenerationStore.CoreCloseReceipt receipt;
            try { receipt = NativeDs.e3Receipt(fields); }
            catch (IllegalArgumentException badReceipt) {
                throw new IOException("RECOVERY_REQUIRED: malformed native close receipt", badReceipt);
            }
            if (!receipt.permitsCommit(IMAGE_BYTES) || fields[7] <= 0 || fields[11] <= 0)
                throw new IOException("NOT_COMMITTED: native DLDI close or real write failed validation");
            E3DiagnosticFatRecord.Record after = E3DiagnosticFatRecord.read(working.imageFile, true, romId);
            if (!after.present || after.previous != oldCounter || after.counter != oldCounter + 1)
                throw new IOException("NOT_COMMITTED: actual game-written counter failed cold-record validation");
            VirtualSdGenerationStore.TransactionResult result = store.commitTransaction(working, receipt,
                    "none", UUID.randomUUID().toString(), VirtualSdGenerationStore.NO_CANCELLATION);
            if (result.outcome == VirtualSdGenerationStore.Outcome.COMMITTED && result.cleanupResolved &&
                    result.generation != null) {
                E3DiagnosticFatRecord.Record cold = E3DiagnosticFatRecord.read(
                        result.generation.imageFile, true, romId);
                if (cold.counter != oldCounter + 1)
                    throw new IOException("RECOVERY_REQUIRED: committed game record did not survive independent readback");
            }
            return result;
        }

        void abortUnloaded() throws IOException {
            if (!working.isTerminal()) working.close();
        }
    }

    private final Context app;
    private final Path root;
    private final StorageManager storage;
    private Probe probe;

    E4SdBridge(Context context) throws IOException {
        app = context.getApplicationContext();
        if (!BuildConfig.E4_SLICE || !allowlistedPackage(app.getPackageName(),
                BuildConfig.E4_EXPECTED_PACKAGE, BuildConfig.E4B_JOURNEY) ||
                !BuildConfig.E4_CORE_SHA256.matches("[0-9a-f]{64}") ||
                !BuildConfig.E4_BASELINE_SHA256.matches("[0-9a-f]{64}"))
            throw new IOException("E4A storage is restricted to the disposable CC0 test package");
        File data = app.getDataDir().getCanonicalFile();
        File files = app.getFilesDir().getCanonicalFile();
        if (!files.toPath().startsWith(data.toPath()))
            throw new IOException("E4A app-private root is outside its own package");
        root = files.toPath().resolve("e4-only");
        storage = app.getSystemService(StorageManager.class);
        if (storage == null) throw new IOException("Android file-allocation service unavailable");
        File core = new File(app.getApplicationInfo().nativeLibraryDir, "libmelondsds_libretro.so");
        if (!BuildConfig.E4_CORE_SHA256.equals(sha256(core.toPath())))
            throw new IOException("The installed E4A native core is not the accepted E3F binary");
        Files.createDirectories(root);
    }

    synchronized Probe probeAllocation() throws IOException {
        if (probe != null) return probe;
        requireBudget(2L * 1024 * 1024);
        Path path = root.resolve("allocation-probe-" + UUID.randomUUID());
        Files.createFile(path);
        try {
            long start = android.os.SystemClock.elapsedRealtime();
            boolean supported = Build.VERSION.SDK_INT >= 27;
            boolean allocated = false;
            if (Build.VERSION.SDK_INT >= 27) {
                try (GuardedFd handle = new GuardedFd(path)) {
                    supported = storage.isAllocationSupported(handle.fd);
                    if (supported) {
                        storage.allocateBytes(handle.fd, 1024 * 1024);
                        handle.requireSameFileAndLength(1024 * 1024);
                        allocated = true;
                    }
                }
            }
            if (!allocated && Files.size(path) != 0)
                throw new IOException("Unsupported allocation unexpectedly resized probe");
            byte[] pattern = new byte[64 * 1024];
            for (int i = 0; i < pattern.length; i++) pattern[i] = (byte)(i * 17 + 9);
            MessageDigest digest = newDigest();
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                    path, StandardOpenOption.WRITE)) {
                channel.position(0);
                java.nio.ByteBuffer block = java.nio.ByteBuffer.wrap(pattern);
                for (int i = 0; i < 16; i++) {
                    block.clear();
                    while (block.hasRemaining()) channel.write(block);
                    digest.update(pattern);
                }
                channel.force(true);
            }
            if (Files.size(path) != 1024 * 1024 ||
                    !hex(digest.digest()).equals(sha256(path)))
                throw new IOException("E4A allocation probe failed byte-for-byte readback");
            requireBudget(0);
            probe = new Probe(supported, allocated,
                    android.os.SystemClock.elapsedRealtime() - start, freeBytes());
            Log.i(TAG, "E4A_ALLOC_PROBE api=" + Build.VERSION.SDK_INT +
                    " supported=" + supported + " allocated=" + allocated +
                    " byteIdentity=verified bytes=1048576 sha256=verified" +
                    " elapsedMs=" + probe.elapsedMs + " freeAfter=" + probe.freeAfter);
            E4JourneyEvidence.record(app, "ALLOCATION_PROBE api=" + Build.VERSION.SDK_INT +
                    " supported=" + supported + " allocated=" + allocated +
                    " bytes=1048576 copyHash=verified remaining=" + probe.freeAfter);
            return probe;
        } catch (RuntimeException failure) {
            throw new IOException("E4A platform allocation probe failed", failure);
        } finally {
            Files.deleteIfExists(path); // Only our own fresh probe, never any image or history.
            syncDirectory(root);
        }
    }

    synchronized Prepared prepare(String romSha) throws IOException {
        int romId;
        if (E3DiagnosticFatRecord.ROM_SHA256.equals(romSha)) romId = E3DiagnosticFatRecord.ROM_ID;
        else if (E3DiagnosticFatRecord.BETA_ROM_SHA256.equals(romSha)) romId = E3DiagnosticFatRecord.BETA_ROM_ID;
        else throw new IOException("E4A refuses every ROM except the two pinned CC0 fixtures");
        Probe proved = probeAllocation(); // Mandatory before the first full-size allocation.
        Path seed = ensureSeed();
        CheckpointStore.Identity identity = new CheckpointStore.Identity("ds", romSha,
                "melondsds-libretro", CORE_REV, FRONTEND_REV, BuildConfig.E4_CORE_SHA256,
                Build.SUPPORTED_ABIS[0], 1);
        Path canonical = root.resolve("rom-" + romSha).resolve("canonical");
        Files.createDirectories(canonical);
        StorageCapacity capacity = StorageCapacity.withAllocationPreflight(
                path -> usableAfterFloor(path), path -> allocatableAfterFloor(path));
        VirtualSdGenerationStore.ImageAllocation allocator = (dest, length) -> {
            if (!proved.allocated) return false;
            if (Build.VERSION.SDK_INT < 27)
                throw new IOException("E4A cannot use file allocation on Android API below 27");
            if (length != IMAGE_BYTES || !dest.normalize().startsWith(root) ||
                    !dest.endsWith(VirtualSdGenerationStore.IMAGE_RELATIVE))
                throw new IOException("E4A allocation refused a non-new image destination");
            // Admission already counted this prospective image *before*
            // CREATE_NEW. The zero-length file now exists, so counting it
            // again as another prospective image would reject valid writes
            // precisely at the limit and leave a quarantined empty file.
            requireBudget(0);
            if (freeBytes() < FREE_FLOOR + length)
                throw new IOException("E4A stopped: full-image allocation would cross the phone's safety floor");
            try (GuardedFd handle = new GuardedFd(dest)) {
                if (Build.VERSION.SDK_INT < 27 || !storage.isAllocationSupported(handle.fd))
                    throw new IOException("E4A allocation support disappeared for the working image");
                storage.allocateBytes(handle.fd, length);
                handle.requireSameFileAndLength(length);
            }
            Log.i(TAG, "E4A_NEW_IMAGE_ALLOCATED bytes=" + length + " fdIdentity=verified");
            return true;
        };
        VirtualSdGenerationStore store = new VirtualSdGenerationStore(canonical,
                identity, "canonical", IMAGE_BYTES, E4SdBridge::syncDirectory,
                new VirtualSdFat16Validator(), point -> { }, capacity, allocator);
        VirtualSdGenerationStore.Generation head = store.currentForWrite();
        if (head == null) {
            requireBudget(IMAGE_BYTES);
            VirtualSdGenerationStore.TransactionResult result = store.initializeTransaction(seed,
                    "none", "none", UUID.randomUUID().toString(), VirtualSdGenerationStore.NO_CANCELLATION);
            if (result.outcome != VirtualSdGenerationStore.Outcome.COMMITTED ||
                    !result.cleanupResolved || result.generation == null)
                throw new IOException("E4A baseline " + result.outcome + " (cleanup=" +
                        result.cleanupResolved + ")", result.failure);
            head = result.generation;
        }
        if (head.sequence > 3 && !BuildConfig.E4B_JOURNEY)
            throw new IOException("E4A per-game generation cap reached; preserve existing saves");
        E3DiagnosticFatRecord.Record old = E3DiagnosticFatRecord.read(head.imageFile,
                head.sequence > 1, romId);
        requireBudget(IMAGE_BYTES);
        VirtualSdGenerationStore.WorkingSession working = store.openSession();
        Log.i(TAG, "E4A_COLD_HEAD rom=" + (romId == E3DiagnosticFatRecord.ROM_ID ? "ALPHA" : "BETA") +
                " seq=" + head.sequence + " counter=" + old.counter +
                " workingSha=verified priorSha=" + head.imageSha256);
        E4JourneyEvidence.record(app, "COLD_READBACK game=" +
                (romId == E3DiagnosticFatRecord.ROM_ID ? "ALPHA" : "BETA") +
                " seq=" + head.sequence + " counter=" + old.counter +
                " sha256=" + head.imageSha256);
        return new Prepared(store, working, head, old.counter, romId, romSha, proved);
    }

    private Path ensureSeed() throws IOException {
        Path seed = root.resolve("seed.img");
        if (Files.exists(seed, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(seed) || Files.size(seed) != IMAGE_BYTES ||
                    !BuildConfig.E4_BASELINE_SHA256.equals(sha256(seed)))
                throw new IOException("Existing E4A seed differs from its pinned identity");
            return seed;
        }
        requireBudget(IMAGE_BYTES);
        Path candidate = root.resolve("seed-" + UUID.randomUUID() + ".tmp");
        boolean published = false;
        try {
            try (InputStream input = new GZIPInputStream(app.getAssets().open("e4-fat16-baseline.e4seed"));
                 OutputStream output = Files.newOutputStream(candidate, StandardOpenOption.CREATE_NEW,
                         StandardOpenOption.WRITE)) {
                byte[] bytes = new byte[64 * 1024];
                long copied = 0;
                for (int n; (n = input.read(bytes)) != -1;) {
                    copied += n;
                    if (copied > IMAGE_BYTES) throw new IOException("E4A seed asset exceeds 128 MiB");
                    output.write(bytes, 0, n);
                }
                if (copied != IMAGE_BYTES) throw new IOException("E4A seed asset incomplete");
            }
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                    candidate, StandardOpenOption.WRITE)) { channel.force(true); }
            new VirtualSdFat16Validator().validate(candidate);
            if (!BuildConfig.E4_BASELINE_SHA256.equals(sha256(candidate)))
                throw new IOException("E4A seed hash mismatch");
            Files.move(candidate, seed, StandardCopyOption.ATOMIC_MOVE);
            published = true;
            syncDirectory(root);
            return seed;
        } finally {
            if (!published) Files.deleteIfExists(candidate);
        }
    }

    private void requireBudget(long newBytes) throws IOException {
        if (newBytes < 0 || freeBytes() < FREE_FLOOR + newBytes)
            throw new IOException("E4A stopped: 2 GiB preservation plus 768 MiB headroom would be crossed");
        int images = 0;
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>)paths::iterator) {
                if (Files.isSymbolicLink(path)) throw new IOException("E4A rejected a symlink in its sandbox");
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                        (path.getFileName().toString().equals("dldi_sd_card.bin") ||
                         path.getFileName().toString().equals("seed.img") ||
                         path.getFileName().toString().startsWith("seed-"))) images++;
            }
        }
        if (!permitsImageCount(images, newBytes >= IMAGE_BYTES))
            throw new IOException("E4A bounded image-count cap reached; no historical files were removed");
    }

    /** Prospective admission counts the image once; allocation sees its empty inode already. */
    static boolean permitsImageCount(int existingImages, boolean addingNewImage) {
        return existingImages >= 0 && existingImages <= MAX_IMAGES - (addingNewImage ? 1 : 0);
    }

    private long freeBytes() { return new StatFs(root.toString()).getAvailableBytes(); }
    private long usableAfterFloor(Path path) {
        return Math.max(0L, new StatFs(path.toString()).getAvailableBytes() - FREE_FLOOR);
    }
    private long allocatableAfterFloor(Path path) throws IOException {
        return Math.max(0L, storage.getAllocatableBytes(
                storage.getUuidForPath(path.toFile())) - FREE_FLOOR);
    }

    private static final class GuardedFd implements AutoCloseable {
        final FileDescriptor fd;
        final Path path;
        final StructStat initial;
        GuardedFd(Path path) throws IOException {
            this.path = path;
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) ||
                    Files.size(path) != 0) throw new IOException("Allocation target is not a new empty regular file");
            FileDescriptor opened = null;
            try {
                opened = Os.open(path.toString(), OsConstants.O_RDWR | OsConstants.O_NOFOLLOW, 0);
                initial = Os.fstat(opened);
                requireIdentity(initial, Os.stat(path.toString()));
                if (!OsConstants.S_ISREG(initial.st_mode) || initial.st_size != 0)
                    throw new IOException("Allocation descriptor does not reference an empty regular file");
                fd = opened;
            } catch (ErrnoException error) {
                if (opened != null) try { Os.close(opened); } catch (ErrnoException ignored) { }
                throw new IOException("E4A descriptor identity check failed", error);
            } catch (IOException | RuntimeException failure) {
                if (opened != null) try { Os.close(opened); } catch (ErrnoException ignored) { }
                throw failure;
            }
        }
        void requireSameFileAndLength(long exactBytes) throws IOException {
            try {
                StructStat after = Os.fstat(fd);
                requireIdentity(initial, after);
                requireIdentity(after, Os.stat(path.toString()));
                if (after.st_size != exactBytes || Files.size(path) != exactBytes)
                    throw new IOException("E4A allocation size changed unexpectedly");
                Os.fsync(fd);
            } catch (ErrnoException error) {
                throw new IOException("E4A allocated descriptor verification failed", error);
            }
        }
        @Override public void close() throws IOException {
            try { Os.close(fd); }
            catch (ErrnoException error) { throw new IOException("E4A descriptor close failed", error); }
        }
        private static void requireIdentity(StructStat first, StructStat second) throws IOException {
            if (first.st_dev != second.st_dev || first.st_ino != second.st_ino)
                throw new IOException("E4A descriptor and target pathname differ");
        }
    }

    static void syncDirectory(Path directory) throws IOException {
        FileDescriptor fd = null;
        IOException failure = null;
        try {
            fd = Os.open(directory.toAbsolutePath().toString(), OsConstants.O_RDONLY |
                    OsConstants.O_NOFOLLOW, 0);
            if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
                throw new IOException("E4A durability target is not a directory");
            Os.fsync(fd);
        } catch (ErrnoException error) { failure = new IOException("E4A directory fsync failed", error); }
        finally {
            if (fd != null) try { Os.close(fd); }
            catch (ErrnoException error) {
                IOException closed = new IOException("E4A directory close failed", error);
                if (failure == null) failure = closed;
                else failure.addSuppressed(closed);
            }
        }
        if (failure != null) throw failure;
    }

    static String sha256(Path path) throws IOException {
        MessageDigest digest = newDigest();
        byte[] bytes = new byte[64 * 1024];
        try (InputStream input = Files.newInputStream(path)) {
            for (int n; (n = input.read(bytes)) != -1;) digest.update(bytes, 0, n);
        }
        return hex(digest.digest());
    }
    private static MessageDigest newDigest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(64);
        for (byte b : bytes) value.append(String.format(Locale.ROOT, "%02x", b & 255));
        return value.toString();
    }
}
