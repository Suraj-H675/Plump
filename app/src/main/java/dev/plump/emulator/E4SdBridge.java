package dev.plump.emulator;

import android.content.Context;
import android.net.Uri;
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
import java.util.ArrayList;
import java.util.List;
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
    static final String E4C_PACKAGE = "dev.plump.emulator.e4history";
    static final String E4D_EXPORT_PACKAGE = "dev.plump.emulator.e4export";
    static final String E4D_RECOVER_PACKAGE = "dev.plump.emulator.e4recover";
    static final String E4E_PACKAGE = "dev.plump.emulator.e4clean";
    static final String E4G_PACKAGE = "dev.plump.emulator.e4injection";
    static final String E4H_PACKAGE = "dev.plump.emulator.e4provision";
    static final String E4J_PACKAGE = "dev.plump.emulator.e4sparse";
    static final String E4K_PACKAGE = "dev.plump.emulator.e4coord";
    static boolean allowlistedPackage(String packageName, String expected, boolean e4b) {
        return allowlistedPackage(packageName, expected, e4b, false);
    }
    static boolean allowlistedPackage(String packageName, String expected, boolean e4b, boolean e4c) {
        return allowlistedPackage(packageName, expected, e4b, e4c, false);
    }
    static boolean allowlistedPackage(String packageName, String expected,
                                      boolean e4b, boolean e4c, boolean e4d) {
        return allowlistedPackage(packageName, expected, e4b, e4c, e4d, false);
    }
    static boolean allowlistedPackage(String packageName, String expected,
                                      boolean e4b, boolean e4c, boolean e4d, boolean e4e) {
        return allowlistedPackage(packageName, expected, e4b, e4c, e4d, e4e, false);
    }
    static boolean allowlistedPackage(String packageName, String expected,
                                      boolean e4b, boolean e4c, boolean e4d,
                                      boolean e4e, boolean e4g) {
        return allowlistedPackage(packageName, expected, e4b, e4c, e4d, e4e, e4g, false);
    }
    static boolean allowlistedPackage(String packageName, String expected,
                                      boolean e4b, boolean e4c, boolean e4d,
                                      boolean e4e, boolean e4g, boolean e4h) {
        return allowlistedPackage(packageName,expected,e4b,e4c,e4d,e4e,e4g,e4h,false);
    }
    static boolean allowlistedPackage(String packageName, String expected,
                                      boolean e4b, boolean e4c, boolean e4d,
                                      boolean e4e, boolean e4g, boolean e4h, boolean e4j) {
        return allowlistedPackage(packageName,expected,e4b,e4c,e4d,e4e,e4g,e4h,e4j,false);
    }
    static boolean allowlistedPackage(String packageName, String expected,
                                      boolean e4b, boolean e4c, boolean e4d,
                                      boolean e4e, boolean e4g, boolean e4h, boolean e4j, boolean e4k) {
        return expected != null && expected.equals(packageName) &&
                (e4k ? (e4j && e4h && e4g && e4e && e4b && e4c && e4d && E4K_PACKAGE.equals(packageName)) :
                        e4j ? (e4h && e4g && e4e && e4b && e4c && e4d && E4J_PACKAGE.equals(packageName)) :
                        e4h ? (e4g && e4e && e4b && e4c && e4d && E4H_PACKAGE.equals(packageName)) :
                        e4g ? (e4e && e4b && e4c && e4d && E4G_PACKAGE.equals(packageName)) :
                        e4e ? (e4b && e4c && e4d && E4E_PACKAGE.equals(packageName)) :
                        e4d ? (e4b && e4c && (E4D_EXPORT_PACKAGE.equals(packageName) ||
                        E4D_RECOVER_PACKAGE.equals(packageName))) :
                        e4c ? E4C_PACKAGE.equals(packageName) :
                        e4b ? E4B_PACKAGE.equals(packageName) : E4A_PACKAGE.equals(packageName));
    }
    static boolean allowlistedRuntime(String packageName) {
        if (BuildConfig.E4L_GENERAL)
            return (BuildConfig.E4M_RUNTIME ? E4MAdmission.PACKAGE.equals(packageName) && E4MAdmission.PACKAGE.equals(BuildConfig.E4_EXPECTED_PACKAGE) && BuildConfig.E4K_COORDINATED : E4LFixtureCatalog.allowlisted(packageName,BuildConfig.E4_EXPECTED_PACKAGE,
                    BuildConfig.E4L_GENERAL,BuildConfig.E4K_COORDINATED)) &&
                    BuildConfig.E4B_JOURNEY && BuildConfig.E4C_HISTORY && BuildConfig.E4D_PORTABLE &&
                    BuildConfig.E4E_CLEAN_FINALIZE && BuildConfig.E4G_INJECTION_CANDIDATE &&
                    BuildConfig.E4H_PROVISIONING && BuildConfig.E4J_SPARSE;
        return allowlistedPackage(packageName,BuildConfig.E4_EXPECTED_PACKAGE,BuildConfig.E4B_JOURNEY,
                BuildConfig.E4C_HISTORY,BuildConfig.E4D_PORTABLE,BuildConfig.E4E_CLEAN_FINALIZE,
                BuildConfig.E4G_INJECTION_CANDIDATE,BuildConfig.E4H_PROVISIONING,
                BuildConfig.E4J_SPARSE,BuildConfig.E4K_COORDINATED);
    }
    static final long IMAGE_BYTES = VirtualSdFat16Validator.IMAGE_BYTES;
    static final long FREE_FLOOR = (2L * 1024 + 768) * 1024 * 1024;
    private static final int MAX_IMAGES = 10; // 1,280 MiB total, including quarantines and seed.
    // Experimental admission ceiling only, NOT a retention or expiry policy.
    static final long E4K_BYTE_BUDGET = 2L * 1024 * 1024 * 1024;
    static final long E4K_METADATA_RESERVE = 4L * 1024 * 1024;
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
        static final class Finalized {
            final VirtualSdGenerationStore.Outcome outcome;
            final VirtualSdGenerationStore.Generation generation;
            final boolean cleanupResolved;
            final IOException failure;
            final boolean normalizedInjectedRomTimestamp;
            Finalized(VirtualSdGenerationStore.Outcome outcome,
                      VirtualSdGenerationStore.Generation generation,
                      boolean cleanupResolved, IOException failure,
                      boolean normalizedInjectedRomTimestamp) {
                this.outcome = outcome;
                this.generation = generation;
                this.cleanupResolved = cleanupResolved;
                this.failure = failure;
                this.normalizedInjectedRomTimestamp = normalizedInjectedRomTimestamp;
            }
        }
        final VirtualSdGenerationStore store;
        final VirtualSdGenerationStore.WorkingSession working;
        final VirtualSdGenerationStore.Generation previous;
        final long oldCounter;
        final int romId;
        final String romSha;
        final String branchId;
        final Probe probe;
        final StorageOwnership ownership;
        final E4HProvisioning.RomProof generalProof;
        final NativeClosePublication<long[]> closePublication=new NativeClosePublication<>();

        Prepared(VirtualSdGenerationStore store, VirtualSdGenerationStore.WorkingSession working,
                 VirtualSdGenerationStore.Generation previous, long oldCounter,
                 int romId, String romSha, String branchId, Probe probe, StorageOwnership ownership, E4HProvisioning.RomProof generalProof) {
            this.store = store;
            this.working = working;
            this.previous = previous;
            this.oldCounter = oldCounter;
            this.romId = romId;
            this.romSha = romSha;
            this.branchId = branchId;
            this.probe = probe;
            this.ownership = ownership;
            this.generalProof = generalProof;
        }

        long[] captureNativeClose(StorageOwnership.Operation<long[]> close) throws IOException {
            return closePublication.capture(close);
        }

        Finalized finishAfterNativeClose() throws IOException {
            return closePublication.publish(ownership,this::finishOwned);
        }

        boolean canRetryPublication() { return closePublication.canRetry(); }

        private Finalized finishOwned(long[] fields) throws IOException {
            if (closeConsumed) throw new IOException("RECOVERY_REQUIRED: duplicate native close or commit refused");
            closeConsumed = true;
            if (fields == null || fields.length != 22)
                throw new IOException("RECOVERY_REQUIRED: native close receipt unavailable");
            if (generalProof != null) {
                E4LNativeStorage.Closed closed = E4LNativeStorage.verifyClosed(previous.imageFile,
                        working.imageFile,generalProof,fields);
                VirtualSdGenerationStore.TransactionResult result =
                        E4LNativeStorage.publish(store,working,previous,generalProof,closed);
                return result==null ? new Finalized(VirtualSdGenerationStore.Outcome.UNCHANGED,
                        previous,true,null,false) : new Finalized(result.outcome,result.generation,
                        result.cleanupResolved,result.failure,false);
            }
            VirtualSdGenerationStore.CoreCloseReceipt receipt;
            try { receipt = NativeDs.e3Receipt(fields); }
            catch (IllegalArgumentException badReceipt) {
                throw new IOException("RECOVERY_REQUIRED: malformed native close receipt", badReceipt);
            }
            boolean noWrites = verifiedNoWriteReceipt(receipt, fields, IMAGE_BYTES);
            requireE4gNoUnclassifiedInjection(BuildConfig.E4G_INJECTION_CANDIDATE,
                    noWrites, fields[7]);
            if (BuildConfig.E4E_CLEAN_FINALIZE && noWrites) {
                // Source and working images are SHA-checked by retireVerifiedUnchanged;
                // the real guest file record must ALSO match the last verified native save.
                E3DiagnosticFatRecord.Record unchanged = readFixtureRecord(
                        working.imageFile, previous.sequence > 1, romId);
                if (unchanged.counter != oldCounter ||
                        unchanged.present != (previous.sequence > 1))
                    throw new IOException("RECOVERY_REQUIRED: no-write guest record differs from native save");
                boolean normalizedTimestamp = false;
                if (fields[7] != 0) {
                    // Only the previously accepted E4E core is allowed to
                    // normalize its exactly proven timestamp-only exception.
                    // E4G rejects all unclassified internal disk writes above.
                    // melonDS may write FAT timestamps for its injected CC0
                    // homebrew .NDS file even with 0 guest DLDI calls. Verify
                    // *every* byte before restoring only those transient fields.
                    normalizedTimestamp = E4InjectedRomTimestamp.normalizeOnlyInjectedRomTimes(
                            previous.imageFile, working.imageFile, previous.imageBytes);
                }
                VirtualSdGenerationStore.Generation verified =
                        store.retireVerifiedUnchanged(working, receipt);
                if (!verified.id.equals(previous.id) ||
                        !verified.imageSha256.equals(previous.imageSha256) ||
                        verified.sequence != previous.sequence)
                    throw new IOException("RECOVERY_REQUIRED: unchanged close returned different HEAD authority");
                return new Finalized(VirtualSdGenerationStore.Outcome.UNCHANGED,
                        verified, true, null, normalizedTimestamp);
            }
            // A contradictory receipt (write calls but no sectors, or vice versa)
            // cannot be dismissed as unchanged or published as a new save.
            if (fields[7] <= 0 || fields[11] <= 0)
                throw new IOException("NOT_COMMITTED: native DLDI write counters conflict");
            if (romId == 0)
                throw new IOException("NOT_COMMITTED: no-write fixture unexpectedly performed guest writes");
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
            return new Finalized(result.outcome, result.generation,
                    result.cleanupResolved, result.failure, false);
        }

        void abortUnloaded() throws IOException {
            if (ownership == null) { if (!working.isTerminal()) working.close(); }
            else ownership.run(VirtualSdGenerationStore.NO_CANCELLATION, () -> {
                if (!working.isTerminal()) working.close(); return null;
            });
        }
    }

    /**
     * E4G does not equate zero guest DLDI calls with a clean image. A freshly
     * initialized FAT contains no injected homebrew ROM; its first native
     * boot may change many internal sectors before the game ever writes.
     * That is an unresolved *provisioning* operation, never an unchanged
     * close or a native game save. Leave the working image recoverable and
     * the previous durable HEAD untouched until a pre-publication protocol
     * has been independently verified.
     */
    static void requireE4gNoUnclassifiedInjection(boolean e4g, boolean noGuestWrites,
                                                  long sectorsWritten) throws IOException {
        if (e4g && noGuestWrites && sectorsWritten > 0)
            throw new IOException("NOT_COMMITTED: E4G initial homebrew ROM injection is " +
                    "unverified provisioning, not an unchanged session or a guest save");
    }

    /** Pure host-testable predicate: zero guest writes is necessary, not sufficient. */
    static boolean verifiedNoWriteReceipt(VirtualSdGenerationStore.CoreCloseReceipt receipt,
                                          long[] fields, long expectedImageBytes) throws IOException {
        if (fields == null || fields.length != 22 || receipt == null ||
                !receipt.permitsCommit(expectedImageBytes))
            throw new IOException("NOT_COMMITTED: native DLDI close or real write failed validation");
        if (fields[11] == 0) {
            if (fields[4] != 0 || (fields[7] == 0 && receipt.dirty) ||
                    (fields[7] > 0 && (!receipt.dirty ||
                            !receipt.flushAttempted || !receipt.flushSucceeded)))
                throw new IOException("RECOVERY_REQUIRED: zero-write native status is dirty or erroneous");
            return true;
        }
        if (fields[7] == 0)
            throw new IOException("NOT_COMMITTED: contradictory native DLDI write counters");
        return false;
    }

    private final Context app;
    private final Path root;
    private final StorageManager storage;
    private final StorageOwnership ownership;
    private Probe probe;

    E4SdBridge(Context context) throws IOException {
        app = context.getApplicationContext();
        if (!BuildConfig.E4_SLICE || !allowlistedRuntime(app.getPackageName()) ||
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
            throw new IOException("The installed DS core does not match this package's frozen SHA-256");
        ownership=BuildConfig.E4K_COORDINATED ? new StorageOwnership(files.toPath(),
                E4K_BYTE_BUDGET,FREE_FLOOR,
                p -> new StatFs(p.toString()).getAvailableBytes(),
                p -> storage.getAllocatableBytes(storage.getUuidForPath(p.toFile())),
                p -> {
                    try { return Math.multiplyExact(Os.lstat(p.toString()).st_blocks,512L); }
                    catch(ErrnoException | ArithmeticException error) { throw new IOException("Allocated block query failed",error); }
                }) : null;
        coordinated(() -> { Files.createDirectories(root); return null; });
    }

    StorageOwnership ownership() { return ownership; }
    private <T> T coordinated(StorageOwnership.Operation<T> operation) throws IOException {
        return ownership == null ? operation.run() :
                ownership.run(VirtualSdGenerationStore.NO_CANCELLATION,operation);
    }

    synchronized Probe probeAllocation() throws IOException {
        return coordinated(this::probeAllocationOwned);
    }

    private Probe probeAllocationOwned() throws IOException {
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
        return prepare(romSha, "canonical");
    }

    synchronized Prepared prepare(String romSha, String branchId) throws IOException {
        return prepare(romSha, branchId, null, null, VirtualSdGenerationStore.NO_CANCELLATION);
    }

    synchronized Prepared prepare(String romSha, String branchId, byte[] rom,
            E4HProvisioning.NativeProvision provisioner,
            VirtualSdGenerationStore.TransactionControl control) throws IOException {
        return prepare(romSha,branchId,rom,provisioner,control,null);
    }
    synchronized Prepared prepare(String romSha,String branchId,byte[] rom,
            E4HProvisioning.NativeProvision provisioner,VirtualSdGenerationStore.TransactionControl control,
            E4MAdmission admission) throws IOException {
        return ownership == null ? prepareOwned(romSha,branchId,rom,provisioner,control,admission) :
                ownership.run(control,() -> prepareOwned(romSha,branchId,rom,provisioner,control,admission));
    }

    private Prepared prepareOwned(String romSha, String branchId, byte[] rom,
            E4HProvisioning.NativeProvision provisioner,
            VirtualSdGenerationStore.TransactionControl control,E4MAdmission admission) throws IOException {
        E4HProvisioning.RomProof generalProof = null;
        int romId;
        if(BuildConfig.E4M_RUNTIME) {
            if(admission==null || !admission.sd() || !romSha.equals(admission.sha) || !"canonical".equals(branchId))
                throw new IOException("Runtime SD admission missing or mismatched");
            admission.requireRom(rom);
            E4MAdmission.requireRoute(root.getParent(),romSha,true);
            // Reject insufficient capacity before creating a seed or branch.
            int images=E4MAdmission.prospectiveSdImages(root,romSha);
            ownership.require(images*IMAGE_BYTES+E4K_METADATA_RESERVE);
            requireImageSlots(images);
            generalProof=admission.proof;
            romId=-1;
        } else if (BuildConfig.E4L_GENERAL) {
            E4LFixtureCatalog.Entry entry=E4LFixtureCatalog.bySha(romSha);
            if (entry==null || !entry.sd() || !"canonical".equals(branchId))
                throw new IOException("E4L requires a pinned SD candidate and canonical branch");
            entry.proof.requireRom(rom);
            if (E4LNativeStorage.inspect(rom)!=entry.mode)
                throw new IOException("E4L candidate mode mismatch");
            generalProof=entry.proof;
            romId=-1;
        } else if (E3DiagnosticFatRecord.ROM_SHA256.equals(romSha)) romId = E3DiagnosticFatRecord.ROM_ID;
        else if (E3DiagnosticFatRecord.BETA_ROM_SHA256.equals(romSha)) romId = E3DiagnosticFatRecord.BETA_ROM_ID;
        else if (BuildConfig.E4H_PROVISIONING && E4HProvisioning.INPUT_SHA.equals(romSha)) romId = 0;
        else throw new IOException("E4A refuses every ROM except the two pinned CC0 fixtures");
        Probe proved = probeAllocation(); // Mandatory before the first full-size allocation.
        Path seed = ensureSeed();
        Path canonical = branchRoot(romSha, branchId);
        if (!"canonical".equals(branchId) && !Files.isDirectory(canonical, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("E4C branch must be explicitly created or restored before gameplay");
        Files.createDirectories(canonical);
        VirtualSdGenerationStore store = newStore(romSha, branchId, proved);
        VirtualSdGenerationStore.Generation head = store.currentForWrite();
        if (head == null) {
            if (!"canonical".equals(branchId))
                throw new IOException("An empty historical branch may never fall back to the canonical seed");
            requireBudget(IMAGE_BYTES);
            if (ownership!=null) {
                ownership.require(2*IMAGE_BYTES+E4K_METADATA_RESERVE);
                requireImageSlots(2);
            }
            if (BuildConfig.E4H_PROVISIONING) {
                if (provisioner == null) throw new IOException("E4H requires detached native provisioning");
                head = generalProof!=null ? E4HProvisioning.initializeVerified(store,root,seed,generalProof,rom,
                        provisioner,this::requireBudget,imageAllocator(proved),E4SdBridge::syncDirectory,
                        control,event -> E4JourneyEvidence.record(app,event)) :
                        E4HProvisioning.initialize(store, root, seed, romSha, rom,
                        provisioner, this::requireBudget, imageAllocator(proved),
                        E4SdBridge::syncDirectory, control,
                        event -> E4JourneyEvidence.record(app, event));
            } else {
            VirtualSdGenerationStore.TransactionResult result = store.initializeTransaction(seed,
                    "none", "none", UUID.randomUUID().toString(), VirtualSdGenerationStore.NO_CANCELLATION);
            if (result.outcome != VirtualSdGenerationStore.Outcome.COMMITTED ||
                    !result.cleanupResolved || result.generation == null)
                throw new IOException("E4A baseline " + result.outcome + " (cleanup=" +
                        result.cleanupResolved + ")", result.failure);
            head = result.generation;
            }
        }
        if (head.sequence > 3 && !BuildConfig.E4B_JOURNEY)
            throw new IOException("E4A per-game generation cap reached; preserve existing saves");
        if (generalProof!=null) E4HProvisioning.verifyResidentRom(head.imageFile,generalProof);
        E3DiagnosticFatRecord.Record old = generalProof==null ?
                readFixtureRecord(head.imageFile,head.sequence > 1,romId) : null;
        requireBudget(IMAGE_BYTES);
        VirtualSdGenerationStore.WorkingSession working = BuildConfig.E4K_COORDINATED ?
                store.openSession(control) : store.openSession();
        if(generalProof!=null) {
            E4JourneyEvidence.record(app,"E4L_COLD_HEAD rom="+romSha+" seq="+head.sequence+" sha256="+head.imageSha256);
            return new Prepared(store,working,head,-1,romId,romSha,branchId,proved,ownership,generalProof);
        }
        Log.i(TAG, "E4A_COLD_HEAD rom=" + (romId == E3DiagnosticFatRecord.ROM_ID ? "ALPHA" : "BETA") +
                " seq=" + head.sequence + " counter=" + old.counter +
                " workingSha=verified priorSha=" + head.imageSha256);
        E4JourneyEvidence.record(app, "COLD_READBACK game=" +
                (romId == 0 ? "INPUT" : romId == E3DiagnosticFatRecord.ROM_ID ? "ALPHA" : "BETA") +
                " branch=" + branchId + " seq=" + head.sequence + " counter=" + old.counter +
                " sha256=" + head.imageSha256);
        return new Prepared(store, working, head, old.counter, romId, romSha, branchId, proved,ownership,null);
    }

    private static E3DiagnosticFatRecord.Record readFixtureRecord(Path image, boolean required,
                                                                   int romId) throws IOException {
        if (romId != 0) return E3DiagnosticFatRecord.read(image, required, romId);
        if (!BuildConfig.E4H_PROVISIONING || required)
            throw new IOException("No-write fixture has no game-save record");
        new VirtualSdFat16Validator().validate(image);
        return new E3DiagnosticFatRecord.Record(0, 0, false);
    }

    private VirtualSdGenerationStore newStore(String romSha, String branchId, Probe proved)
            throws IOException {
        CheckpointStore.Identity identity = identity(romSha);
        Path canonical = branchRoot(romSha, branchId);
        StorageCapacity capacity = StorageCapacity.withAllocationPreflight(
                path -> usableAfterFloor(path), path -> allocatableAfterFloor(path));
        return new VirtualSdGenerationStore(canonical,
                identity, branchId, IMAGE_BYTES, E4SdBridge::syncDirectory,
                new VirtualSdFat16Validator(), point -> { }, capacity, imageAllocator(proved),
                BuildConfig.E4J_SPARSE ? this::recordSparseCopy : null,
                BuildConfig.E4J_SPARSE ? this::requireBudget : null,ownership);
    }

    private void recordSparseCopy(Path source, Path target, boolean writable, boolean preallocated,
                                  long bytes, long written, long copyMs, long verifyMs) throws IOException {
        try {
            long allocated = Math.multiplyExact(Os.stat(target.toString()).st_blocks,512L);
            long sourceAllocated = Math.multiplyExact(Os.stat(source.toString()).st_blocks,512L);
            // The sparse optimization is never permission to expose a hole-backed
            // writable working file. Fall back to dense writes or refuse.
            if (writable && allocated < bytes)
                throw new IOException("E4J working image lacks full allocation");
            requireBudget(0);
            E4JourneyEvidence.record(app,"SPARSE_COPY writable="+writable+" preallocated="+preallocated+
                    " logical="+bytes+" written="+written+" allocated="+allocated+
                    " sourceAllocated="+sourceAllocated+" copyMs="+copyMs+" verifyMs="+verifyMs+
                    " free="+freeBytes());
        } catch (ErrnoException | ArithmeticException error) {
            throw new IOException("E4J allocation measurement failed",error);
        }
    }

    private VirtualSdGenerationStore.ImageAllocation imageAllocator(Probe proved) {
        return (dest, length) -> {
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
    }

    private CheckpointStore.Identity identity(String romSha) throws IOException {
        if(BuildConfig.E4M_RUNTIME) {
            if(romSha==null || !romSha.matches("[0-9a-f]{64}"))throw new IOException("Invalid runtime ROM identity");
        } else if (BuildConfig.E4L_GENERAL) {
            E4LFixtureCatalog.Entry entry=E4LFixtureCatalog.bySha(romSha);
            if(entry==null || !entry.sd()) throw new IOException("Unknown E4L SD ROM identity");
        } else if (!E3DiagnosticFatRecord.ROM_SHA256.equals(romSha) &&
                !E3DiagnosticFatRecord.BETA_ROM_SHA256.equals(romSha) &&
                !(BuildConfig.E4H_PROVISIONING && E4HProvisioning.INPUT_SHA.equals(romSha)))
            throw new IOException("Unknown CC0 ROM identity");
        return new CheckpointStore.Identity("ds", romSha,
                "melondsds-libretro", CORE_REV, FRONTEND_REV, BuildConfig.E4_CORE_SHA256,
                Build.SUPPORTED_ABIS[0], 1);
    }

    private Path branchRoot(String romSha, String branchId) throws IOException {
        identity(romSha);
        if ("canonical".equals(branchId)) return root.resolve("rom-" + romSha).resolve("canonical");
        try {
            if (branchId == null || !UUID.fromString(branchId).toString().equals(branchId))
                throw new IOException("Invalid DS virtual-SD branch selector");
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid DS virtual-SD branch UUID", invalid);
        }
        if (!BuildConfig.E4C_HISTORY) throw new IOException("Historical DLDI branches are disabled");
        return root.resolve("rom-" + romSha).resolve("branches").resolve("branch-" + branchId);
    }

    private VirtualSdBackupStore backups(String romSha) throws IOException {
        identity(romSha);
        return new VirtualSdBackupStore(root.resolve("rom-" + romSha).resolve("exports"),
                E4SdBridge::syncDirectory,
                new VirtualSdFat16Validator(), IMAGE_BYTES, VirtualSdBackupStore.NO_FAULT,ownership);
    }

    /** Called only after an E4D owner-finalized close and verified private export. */
    synchronized VirtualSdPortableBackup.Export exportToSelectedDocument(
            String romSha, String backupId, Uri selected) throws IOException {
        return coordinated(() -> exportToSelectedDocumentOwned(romSha,backupId,selected));
    }
    private VirtualSdPortableBackup.Export exportToSelectedDocumentOwned(
            String romSha,String backupId,Uri selected) throws IOException {
        if (!BuildConfig.E4D_PORTABLE) throw new IOException("Portable SAF export is test-gated");
        requireContentUri(selected);
        VirtualSdBackupStore archive = backups(romSha);
        VirtualSdBackupStore.Snapshot source = archive.verify(
                archive.rootDirectory().resolve("backup-" + canonicalUuid(backupId)), identity(romSha));
        requireBudget(IMAGE_BYTES);
        if (ownership!=null) ownership.require(2*VirtualSdPortableBackup.MAX_ZIP+IMAGE_BYTES+E4K_METADATA_RESERVE);
        if (freeBytes() < FREE_FLOOR + IMAGE_BYTES)
            throw new IOException("SAF verification would cross the phone's storage safety floor");
        OutputStream output;
        try { output = app.getContentResolver().openOutputStream(selected, "wt"); }
        catch (SecurityException denied) { throw new IOException("Selected SAF provider denied write access", denied); }
        if (output == null) throw new IOException("Selected SAF document is not writable");
        VirtualSdPortableBackup.Export result = VirtualSdPortableBackup.export(output,
                () -> app.getContentResolver().openInputStream(selected),
                archive, source, identity(romSha),
                root.resolve("portable-verification"), VirtualSdPortableBackup.NO_FAULT);
        E4JourneyEvidence.record(app, "SAF_EXPORT_PROVIDER_READBACK status=" + result.status +
                " backup=" + result.verified.snapshot.id + " zipBytes=" +
                result.verified.archiveBytes + " zipSha256=" + result.verified.archiveSha256 +
                " imageSha256=" + result.verified.snapshot.imageSha256);
        return result;
    }

    /** The SAF URI is an untrusted stream; no existing branch is writable during import. */
    synchronized String importSelectedDocumentAsNewBranch(String romSha, Uri selected) throws IOException {
        return coordinated(() -> importSelectedDocumentOwned(romSha,selected));
    }
    private String importSelectedDocumentOwned(String romSha,Uri selected) throws IOException {
        if (!BuildConfig.E4D_PORTABLE) throw new IOException("Portable SAF import is test-gated");
        requireContentUri(selected);
        identity(romSha);
        requireBudget(IMAGE_BYTES);
        if (ownership!=null) ownership.require(VirtualSdPortableBackup.MAX_ZIP+2*IMAGE_BYTES+E4K_METADATA_RESERVE);
        if (ownership!=null) requireImageSlots(2);
        if (freeBytes() < FREE_FLOOR + IMAGE_BYTES * 3)
            throw new IOException("Import staging and restored branch exceed safety floor");
        VirtualSdPortableBackup.Verified verified;
        try (InputStream source = app.getContentResolver().openInputStream(selected)) {
            if (source == null) throw new IOException("Selected SAF document has no readable content");
            verified = VirtualSdPortableBackup.receive(source, backups(romSha),
                    identity(romSha), root.resolve("portable-import"),
                    true, VirtualSdPortableBackup.NO_FAULT);
        } catch (SecurityException denied) {
            throw new IOException("Selected SAF provider revoked read access", denied);
        }
        E4JourneyEvidence.record(app, "SAF_IMPORT_VERIFIED backup=" + verified.snapshot.id +
                " zipSha256=" + verified.archiveSha256 + " imageSha256=" +
                verified.snapshot.imageSha256 + " sourceBranch=" +
                verified.snapshot.sourceBranchId + " sourceSeq=" +
                verified.snapshot.sourceSequence);
        String branch = restoreAsNewBranch(romSha, verified.snapshot.id);
        E4JourneyEvidence.record(app, "SAF_IMPORT_NEW_BRANCH branch=" + branch +
                " sourceBackup=" + verified.snapshot.id +
                " imageSha256=" + verified.snapshot.imageSha256);
        return branch;
    }

    private static void requireContentUri(Uri selected) throws IOException {
        if (selected == null || !"content".equals(selected.getScheme()) ||
                selected.getAuthority() == null)
            throw new IOException("A user-selected SAF content URI is required");
    }

    /** Fork only a verified canonical HEAD, never an emulator state or live writer. */
    synchronized String forkCanonical(String romSha) throws IOException {
        return coordinated(() -> forkCanonicalOwned(romSha));
    }
    private String forkCanonicalOwned(String romSha) throws IOException {
        if (!BuildConfig.E4C_HISTORY) throw new IOException("E4C-only branch operation");
        Probe proved = probeAllocation();
        Path canonical = branchRoot(romSha, "canonical");
        if (!Files.isDirectory(canonical, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Canonical save has not been initialized");
        VirtualSdGenerationStore.Generation parent = newStore(romSha, "canonical", proved).currentForWrite();
        if (parent == null) throw new IOException("Missing verified canonical generation");
        requireBudget(IMAGE_BYTES);
        String branch = UUID.randomUUID().toString();
        Path target = branchRoot(romSha, branch);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("New branch identity unexpectedly already exists");
        boolean branchDirectoryExisted = Files.isDirectory(target.getParent(), LinkOption.NOFOLLOW_LINKS);
        Files.createDirectories(target.getParent());
        if (!branchDirectoryExisted) syncDirectory(target.getParent().getParent());
        VirtualSdGenerationStore.TransactionResult created = newStore(romSha, branch, proved)
                .initializeTransaction(parent.imageFile, "canonical", parent.id,
                        UUID.randomUUID().toString(), VirtualSdGenerationStore.NO_CANCELLATION);
        if (created.outcome != VirtualSdGenerationStore.Outcome.COMMITTED ||
                !created.cleanupResolved || created.generation == null ||
                !parent.imageSha256.equals(created.generation.imageSha256))
            throw new IOException("Fork was not durably committed; branch requires recovery: " +
                    created.outcome + " cleanup=" + created.cleanupResolved, created.failure);
        E4JourneyEvidence.record(app, "FORK_BRANCH id=" + branch + " parent=canonical:" +
                parent.id + " parentSha256=" + parent.imageSha256);
        return branch;
    }

    synchronized VirtualSdBackupStore.Snapshot export(String romSha, String branch) throws IOException {
        return coordinated(() -> exportOwned(romSha,branch));
    }
    private VirtualSdBackupStore.Snapshot exportOwned(String romSha,String branch) throws IOException {
        if (!BuildConfig.E4C_HISTORY) throw new IOException("E4C-only export");
        requireBudget(IMAGE_BYTES);
        VirtualSdBackupStore.Snapshot verified = backups(romSha).export(
                newStore(romSha, branch, probeAllocation()), identity(romSha), branch);
        E4JourneyEvidence.record(app, "BACKUP_VERIFIED id=" + verified.id +
                " branch=" + branch + " sourceSeq=" + verified.sourceSequence +
                " sha256=" + verified.imageSha256);
        return verified;
    }

    synchronized List<String> branchIds(String romSha) throws IOException {
        Path parent = branchRoot(romSha, "canonical").getParent().resolve("branches");
        List<String> result = new ArrayList<>();
        if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) return result;
        if (Files.isSymbolicLink(parent) || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Untrusted branch directory");
        try (java.nio.file.DirectoryStream<Path> paths = Files.newDirectoryStream(parent)) {
            for (Path path : paths) {
                if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) ||
                        !path.getFileName().toString().startsWith("branch-"))
                    throw new IOException("Unrecognized branch directory; no automatic mutation");
                String id = path.getFileName().toString().substring(7);
                branchRoot(romSha, id); // Validates exact UUID and package gate.
                result.add(id);
            }
        }
        java.util.Collections.sort(result);
        return result;
    }

    synchronized List<String> backupIds(String romSha) throws IOException {
        if (!BuildConfig.E4C_HISTORY) throw new IOException("E4C-only backup enumeration");
        Path exports = root.resolve("rom-" + romSha).resolve("exports");
        List<String> result = new ArrayList<>();
        if (!Files.exists(exports, LinkOption.NOFOLLOW_LINKS)) return result;
        if (Files.isSymbolicLink(exports) || !Files.isDirectory(exports, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Untrusted export directory");
        try (java.nio.file.DirectoryStream<Path> entries = Files.newDirectoryStream(exports)) {
            for (Path entry : entries) {
                String name = entry.getFileName().toString();
                if (name.startsWith(".stage-")) continue; // Never report interrupted exports as complete.
                if (!name.startsWith("backup-") || Files.isSymbolicLink(entry))
                    throw new IOException("Unexpected backup entry requires manual review");
                backups(romSha).verify(entry, identity(romSha));
                result.add(name.substring(7));
            }
        }
        java.util.Collections.sort(result);
        return result;
    }

    synchronized String restoreAsNewBranch(String romSha, String backupId) throws IOException {
        return coordinated(() -> restoreAsNewBranchOwned(romSha,backupId));
    }
    private String restoreAsNewBranchOwned(String romSha,String backupId) throws IOException {
        if (!BuildConfig.E4C_HISTORY) throw new IOException("E4C-only restore");
        String uuid = canonicalUuid(backupId);
        Path source = root.resolve("rom-" + romSha).resolve("exports").resolve("backup-" + uuid);
        VirtualSdBackupStore archive = backups(romSha);
        VirtualSdBackupStore.Snapshot verified = archive.verify(source, identity(romSha));
        requireBudget(IMAGE_BYTES);
        String branch = UUID.randomUUID().toString();
        Path target = branchRoot(romSha, branch);
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Restore destination already exists");
        boolean branchDirectoryExisted = Files.isDirectory(target.getParent(), LinkOption.NOFOLLOW_LINKS);
        Files.createDirectories(target.getParent());
        if (!branchDirectoryExisted) syncDirectory(target.getParent().getParent());
        VirtualSdGenerationStore.Generation recovered = archive.restoreIntoNewBranch(source,
                identity(romSha), branch, newStore(romSha, branch, probeAllocation()));
        if (!recovered.imageSha256.equals(verified.imageSha256))
            throw new IOException("Restored native image digest differs from exported source");
        E4JourneyEvidence.record(app, "RESTORE_VERIFIED branch=" + branch +
                " backup=" + uuid + " sourceBranch=" + verified.sourceBranchId +
                " sourceGeneration=" + verified.sourceGenerationId +
                " sha256=" + recovered.imageSha256);
        return branch;
    }

    /** Device-only negative compatibility check. Does not create a destination or mutate a backup. */
    synchronized boolean rejectOtherRomBackup(String romSha, String backupId) throws IOException {
        if (!BuildConfig.E4C_HISTORY) throw new IOException("E4C-only compatibility test");
        String other = E3DiagnosticFatRecord.ROM_SHA256.equals(romSha) ?
                E3DiagnosticFatRecord.BETA_ROM_SHA256 : E3DiagnosticFatRecord.ROM_SHA256;
        try {
            backups(romSha).verify(root.resolve("rom-" + romSha).resolve("exports")
                    .resolve("backup-" + canonicalUuid(backupId)), identity(other));
        } catch (IOException rejected) {
            E4JourneyEvidence.record(app, "INCOMPATIBLE_RESTORE_REJECTED sourceRom=" + romSha +
                    " otherRom=" + other + " no-target-created");
            return true;
        }
        throw new IOException("Wrong-ROM backup was unexpectedly accepted");
    }

    synchronized VirtualSdRetentionPlanner.Plan retentionDryRun(String romSha) throws IOException {
        if (!BuildConfig.E4C_HISTORY) throw new IOException("E4C-only retention planner");
        return coordinated(() -> VirtualSdRetentionPlanner.inspect(branchRoot(romSha, "canonical").getParent()));
    }

    private static String canonicalUuid(String id) throws IOException {
        try {
            if (id == null || !UUID.fromString(id).toString().equals(id))
                throw new IOException("Invalid backup UUID");
            return id;
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid backup UUID", invalid);
        }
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
        if (ownership!=null) {
            StorageOwnership.Admission admission=ownership.require(Math.addExact(newBytes,E4K_METADATA_RESERVE));
            if (newBytes>0) E4JourneyEvidence.record(app,"E4K_ADMISSION allocated="+admission.allocated+
                    " prospective="+admission.prospective+" cap="+E4K_BYTE_BUDGET+
                    " free="+admission.filesystem+" allocatable="+admission.platform+" floor="+FREE_FLOOR);
        }
        if (newBytes < 0 || freeBytes() < FREE_FLOOR + newBytes)
            throw new IOException("E4A stopped: 2 GiB preservation plus 768 MiB headroom would be crossed");
        requireImageSlots(newBytes>=IMAGE_BYTES?1:0);
    }

    private void requireImageSlots(int additional) throws IOException {
        int images = 0;
        try (java.util.stream.Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>)paths::iterator) {
                if (Files.isSymbolicLink(path)) throw new IOException("E4A rejected a symlink in its sandbox");
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) &&
                        (path.getFileName().toString().equals("dldi_sd_card.bin") ||
                         (BuildConfig.E4J_SPARSE && path.getFileName().toString().startsWith("sparse-candidate-")) ||
                         path.getFileName().toString().equals("seed.img") ||
                         path.getFileName().toString().startsWith("seed-"))) images++;
            }
        }
        int cap=BuildConfig.E4H_PROVISIONING ? MAX_IMAGES : BuildConfig.E4C_HISTORY ? 16 : MAX_IMAGES;
        if (additional<0 || additional>cap || images>cap-additional)
            throw new IOException("E4A bounded image-count cap reached; no historical files were removed");
    }

    /** Prospective admission counts the image once; allocation sees its empty inode already. */
    static boolean permitsImageCount(int existingImages, boolean addingNewImage) {
        return permitsImageCount(existingImages, addingNewImage, MAX_IMAGES);
    }
    static boolean permitsImageCount(int existingImages, boolean addingNewImage, int cap) {
        return cap > 0 && existingImages >= 0 && existingImages <= cap - (addingNewImage ? 1 : 0);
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
