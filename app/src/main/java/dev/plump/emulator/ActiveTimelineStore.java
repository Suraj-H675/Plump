package dev.plump.emulator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** Durable per-game selector for canonical or branch-native save history. */
final class ActiveTimelineStore {
    private static final String MAGIC = "PLUMP_ACTIVE_TIMELINE";
    private static final int VERSION = 1;
    private static final int MAX_RECORD_BYTES = 4096;
    private static final String NONE = "-";
    private static final String[] KEYS = {
            "format", "status", "transaction_id", "console", "rom_sha256", "core_id",
            "core_revision", "core_frontend_revision", "core_binary_sha256", "abi", "libretro_api",
            "timeline", "branch_id", "source_checkpoint_id", "native_generation", "native_sha256",
            "coherent_checkpoint_id", "coherent_native_generation", "coherent_native_sha256"
    };

    enum State { PREPARED, COMMITTED, AMBIGUOUS }
    enum Timeline { CANONICAL, BRANCH }
    enum Classification {
        CANONICAL, BRANCH_NATIVE_ONLY, POTENTIAL_EXACT_STATE, ROM_UNAVAILABLE,
        MISSING_POINTER, CORRUPT_POINTER, AMBIGUOUS, INVALID_TARGET, RECOVERY_REQUIRED,
        CORE_BUILD_REVIEW_REQUIRED, ELIGIBLE_FOR_BOOTSTRAP
    }

    private enum Bootstrap { FORBID, INSPECT, PUBLISH }

    private static final String UNSUPPORTED_READER =
            "This core cannot use saves for this console. No history was loaded or changed.";

    private static final String CORE_BUILD_REVIEW =
            "This game's saved history records a different core build. Nothing was loaded or changed; " +
            "compatibility must be reviewed before this build can use it.";

    // Historical readers predate selectors. These identities are independent of the
    // current runtime and its packaging pins; updating a pin grants no legacy access.
    private static final String GBA_V1_BATTERY_READER =
            "10353b6c5eb8ace7a7ed1205173554b597b9b76738a2363b69e1de12c40991b6";
    private static final String GBA_V1_REVISION = "d58ea8a86f30598fbf3958585de3d33028535072";
    private static final String DS_V1_BATTERY_READER =
            "83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30";

    private static final class UnattributedBattery extends IOException {
        UnattributedBattery() {
            super("This native save could not be matched to this core build's canonical history. " +
                    "It was preserved; compatibility needs review.");
        }
    }

    enum FaultPoint {
        BEFORE_PREPARE, AFTER_PREPARE, BEFORE_COMMIT, AFTER_COMMIT,
        BEFORE_TEMP_WRITE, AFTER_TEMP_WRITE, BEFORE_FILE_FSYNC, AFTER_FILE_FSYNC,
        BEFORE_RENAME, AFTER_RENAME, BEFORE_DIRECTORY_FSYNC, AFTER_DIRECTORY_FSYNC,
        AFTER_READBACK
    }

    interface FaultInjector { void at(FaultPoint point) throws IOException; }
    interface DirectorySync { void sync(Path directory) throws IOException; }

    static final FaultInjector NO_FAULTS = point -> { };

    static final class Resolution {
        final Classification classification;
        final Timeline timeline;
        final HistoricalBranchStore.Branch branch;
        final byte[] nativeSave;
        final long nativeGeneration;
        final String nativeSha256;
        final String detail;

        private Resolution(Classification classification, Timeline timeline,
                           HistoricalBranchStore.Branch branch, byte[] nativeSave,
                           long nativeGeneration, String nativeSha256, String detail) {
            this.classification = classification;
            this.timeline = timeline;
            this.branch = branch;
            this.nativeSave = nativeSave == null ? null : nativeSave.clone();
            this.nativeGeneration = nativeGeneration;
            this.nativeSha256 = nativeSha256;
            this.detail = detail;
        }

        boolean mayLoad() {
            return classification == Classification.CANONICAL ||
                    classification == Classification.BRANCH_NATIVE_ONLY ||
                    classification == Classification.POTENTIAL_EXACT_STATE;
        }

        boolean potentialExactStateAvailable() { return classification == Classification.POTENTIAL_EXACT_STATE; }
    }

    static final class SelectionResult {
        final boolean committed;
        final Timeline timeline;
        final String branchId;
        final long nativeGeneration;
        final String nativeSha256;
        final String detail;

        private SelectionResult(boolean committed, Timeline timeline, String branchId,
                                long nativeGeneration, String nativeSha256, String detail) {
            this.committed = committed;
            this.timeline = timeline;
            this.branchId = branchId;
            this.nativeGeneration = nativeGeneration;
            this.nativeSha256 = nativeSha256;
            this.detail = detail;
        }
    }

    private static final class Entry {
        final long generation;
        final State state;
        final String transactionId;
        final CheckpointStore.Identity identity;
        final Timeline timeline;
        final String branchId;
        final String sourceCheckpointId;
        final long nativeGeneration;
        final String nativeSha256;
        final String coherentCheckpointId;
        final long coherentNativeGeneration;
        final String coherentNativeSha256;

        Entry(long generation, State state, String transactionId, CheckpointStore.Identity identity,
              Timeline timeline, String branchId, String sourceCheckpointId,
              long nativeGeneration, String nativeSha256, String coherentCheckpointId,
              long coherentNativeGeneration, String coherentNativeSha256) {
            this.generation = generation;
            this.state = state;
            this.transactionId = transactionId;
            this.identity = identity;
            this.timeline = timeline;
            this.branchId = branchId;
            this.sourceCheckpointId = sourceCheckpointId;
            this.nativeGeneration = nativeGeneration;
            this.nativeSha256 = nativeSha256;
            this.coherentCheckpointId = coherentCheckpointId;
            this.coherentNativeGeneration = coherentNativeGeneration;
            this.coherentNativeSha256 = coherentNativeSha256;
        }

        Entry with(long nextGeneration, State nextState, long nextNativeGeneration,
                   String nextNativeSha256, String nextTransactionId) {
            return new Entry(nextGeneration, nextState, nextTransactionId, identity, timeline,
                    branchId, sourceCheckpointId, nextNativeGeneration, nextNativeSha256,
                    coherentCheckpointId, coherentNativeGeneration, coherentNativeSha256);
        }
    }

    private static final class Slot {
        final int index;
        final Entry entry;
        Slot(int index, Entry entry) { this.index = index; this.entry = entry; }
    }

    private static final class Read {
        final Entry latest;
        final boolean absent;
        final Classification failure;
        final String detail;
        Read(Entry latest, boolean absent, Classification failure, String detail) {
            this.latest = latest;
            this.absent = absent;
            this.failure = failure;
            this.detail = detail;
        }
    }

    static final class PendingSelection {
        final String transactionId;
        final CheckpointStore.Identity identity;
        final Timeline timeline;
        final String branchId;
        final String sourceCheckpointId;
        final long nativeGeneration;
        final String nativeSha256;
        final String coherentCheckpointId;
        final long coherentNativeGeneration;
        final String coherentNativeSha256;
        private final GameSaveStore targetStore;

        private PendingSelection(Entry entry, GameSaveStore targetStore) {
            transactionId = entry.transactionId;
            identity = entry.identity;
            timeline = entry.timeline;
            branchId = entry.branchId;
            sourceCheckpointId = entry.sourceCheckpointId;
            nativeGeneration = entry.nativeGeneration;
            nativeSha256 = entry.nativeSha256;
            coherentCheckpointId = entry.coherentCheckpointId;
            coherentNativeGeneration = entry.coherentNativeGeneration;
            coherentNativeSha256 = entry.coherentNativeSha256;
            this.targetStore = targetStore;
        }

        private Entry entry() {
            return new Entry(1, State.PREPARED, transactionId, identity, timeline, branchId,
                    sourceCheckpointId, nativeGeneration, nativeSha256, coherentCheckpointId,
                    coherentNativeGeneration, coherentNativeSha256);
        }
    }

    static final class PromotionSelection {
        final Timeline timeline;
        final String branchId;
        final String sourceCheckpointId;
        final long selectorGeneration;
        final String selectorTransactionId;
        final long nativeGeneration;
        final String nativeSha256;

        PromotionSelection(Entry entry) {
            timeline = entry.timeline;
            branchId = entry.branchId;
            sourceCheckpointId = entry.sourceCheckpointId;
            selectorGeneration = entry.generation;
            selectorTransactionId = entry.transactionId;
            nativeGeneration = entry.nativeGeneration;
            nativeSha256 = entry.nativeSha256;
        }
    }

    private final Path directory;
    private final DirectorySync directorySync;
    private final FaultInjector faults;
    private final NativeSavePromotionStore promotions;
    private CheckpointStore.Identity recoveryIdentity;
    // This store belongs to one live game host. A read refusal retains its original selector
    // and exact journal object until the owner explicitly retries that same game.
    private record ReadRetry(Entry entry, GameSaveStore target, boolean attemptedPublication) {}
    private ReadRetry readRetry;

    static final class SaveReadRefused extends IOException {
        SaveReadRefused() {
            super("Save not written. Could not verify the existing cartridge save; neither copy was overwritten.");
        }
    }

    static final class SavePublicationUnresolved extends IOException {
        SavePublicationUnresolved(Throwable cause) {
            super("Save completion could not be verified. The game is held for recovery.",cause);
        }
    }

    ActiveTimelineStore(Path directory, DirectorySync directorySync) {
        this(directory, directorySync, NO_FAULTS, null);
    }

    ActiveTimelineStore(Path directory, DirectorySync directorySync, FaultInjector faults) {
        this(directory, directorySync, faults, null);
    }

    ActiveTimelineStore(Path directory, DirectorySync directorySync, FaultInjector faults,
                        NativeSavePromotionStore.FaultInjector promotionFaults) {
        if (directory == null || directorySync == null || faults == null)
            throw new IllegalArgumentException("Timeline storage dependencies are required");
        this.directory = directory.toAbsolutePath().normalize();
        this.directorySync = directorySync;
        this.faults = faults;
        this.promotions = promotionFaults == null ? new NativeSavePromotionStore(
                this.directory.resolve("native-save-promotions"), this, directorySync) :
                new NativeSavePromotionStore(this.directory.resolve("native-save-promotions"), this,
                        directorySync, promotionFaults);
    }

    NativeSavePromotionStore promotions() { return promotions; }

    /** Resolve before any ROM is passed to a native load/restore function. */
    synchronized Resolution resolveCold(boolean romAvailable, CheckpointStore.Identity identity,
                                        GameSaveStore canonical, HistoricalBranchStore branches) {
        return resolveCold(romAvailable, identity, canonical, branches, null);
    }

    synchronized Resolution resolveCold(boolean romAvailable, CheckpointStore.Identity identity,
                                        GameSaveStore canonical, HistoricalBranchStore branches,
                                        CheckpointStore checkpoints) {
        return resolveCold(romAvailable, identity, canonical, branches, checkpoints, null);
    }

    synchronized Resolution resolveCold(boolean romAvailable, CheckpointStore.Identity identity,
                                        GameSaveStore canonical, HistoricalBranchStore branches,
                                        CheckpointStore checkpoints, SessionReceiptStore receipts) {
        return resolve(romAvailable, identity, canonical, branches, checkpoints, receipts, Bootstrap.PUBLISH);
    }

    /** Side-effect-free preview of the same cartridge rules as resolveCold. A positive
     * preview is not a reservation: only resolveCold may select or return the actual save. */
    synchronized String dsReplacementBlocker(CheckpointStore.Identity identity, GameSaveStore canonical,
            HistoricalBranchStore branches, CheckpointStore checkpoints, SessionReceiptStore receipts) {
        if (identity == null || !dsCartridge(identity)) return "Incoming DS cartridge identity unavailable";
        return replacementBlocker(identity, canonical, branches, checkpoints, receipts);
    }

    synchronized String mgbaReplacementBlocker(CheckpointStore.Identity identity, GameSaveStore canonical,
            HistoricalBranchStore branches, CheckpointStore checkpoints, SessionReceiptStore receipts) {
        if (identity == null || !mgbaCartridge(identity)) return "Incoming Game Boy-family cartridge identity unavailable";
        return replacementBlocker(identity, canonical, branches, checkpoints, receipts);
    }

    private String replacementBlocker(CheckpointStore.Identity identity, GameSaveStore canonical,
            HistoricalBranchStore branches, CheckpointStore checkpoints, SessionReceiptStore receipts) {
        Resolution result = resolve(true, identity, canonical, branches, checkpoints, receipts, Bootstrap.INSPECT);
        return result.mayLoad() || result.classification == Classification.ELIGIBLE_FOR_BOOTSTRAP
                ? null : result.detail;
    }

    /** Read current authority without publishing a selector. Used on recovery, return
     * and readback paths: none of those operations constitutes a first game launch. */
    synchronized Resolution resolveExisting(CheckpointStore.Identity identity, GameSaveStore canonical,
                                            HistoricalBranchStore branches) {
        return resolve(true, identity, canonical, branches, null, null, Bootstrap.FORBID);
    }

    private Resolution resolve(boolean romAvailable, CheckpointStore.Identity identity, GameSaveStore canonical,
                               HistoricalBranchStore branches, CheckpointStore checkpoints, SessionReceiptStore receipts,
                               Bootstrap bootstrap) {
        if (!romAvailable || identity == null)
            return unresolved(Classification.ROM_UNAVAILABLE, "ROM must be reselected; saved timeline is preserved");
        if (canonical == null || branches == null)
            return unresolved(Classification.INVALID_TARGET, "Timeline storage is unavailable");

        Read read = read(identity);
        if (read.failure != null)
            return unresolved(read.failure, read.failure == Classification.CORE_BUILD_REVIEW_REQUIRED
                    ? read.detail : "Active timeline metadata is unreadable; choose a preserved history explicitly");
        try { promotions.assertUnblocked(identity); }
        catch (IOException pending) {
            return unresolved(Classification.RECOVERY_REQUIRED,
                    "Native-save promotion is pending or corrupt; explicit recovery is required");
        }
        if (read.absent) {
            if (bootstrap == Bootstrap.FORBID)
                return unresolved(Classification.MISSING_POINTER, "No committed timeline is selected");
            HistoricalBranchStore.Evidence evidence = branches.scanPublishedEvidence(identity);
            if (evidence == HistoricalBranchStore.Evidence.MATCHING_ROM)
                return unresolved(Classification.MISSING_POINTER,
                        "Published branch history exists without an active selector; choose a history explicitly");
            if (evidence == HistoricalBranchStore.Evidence.UNKNOWN)
                return unresolved(Classification.MISSING_POINTER,
                        "Branch metadata could not be scanned safely; choose a preserved history explicitly");
            // Only cold startup may enroll a genuinely pre-selector battery.
            // Every explicit recovery and fallback goes through the stricter owner check.
            try {
                GameSaveStore.Recovery first = readCanonical(identity, canonical, branches, checkpoints, receipts);
                if (bootstrap == Bootstrap.INSPECT)
                    return unresolved(Classification.ELIGIBLE_FOR_BOOTSTRAP, null);
                SelectionResult initial = select(canonicalEntry(identity, first), canonical);
                if (initial.committed) return resolveExisting(identity, canonical, branches);
            } catch (UnattributedBattery unbound) {
                return unresolved(Classification.CORE_BUILD_REVIEW_REQUIRED, unbound.getMessage());
            } catch (IOException ignored) { }
            return unresolved(Classification.MISSING_POINTER,
                    "Legacy native history could not be selected safely; choose a preserved history explicitly");
        }

        Entry entry = read.latest;
        if (entry.state != State.COMMITTED)
            return unresolved(Classification.AMBIGUOUS,
                    "A timeline transaction was interrupted; canonical and branch histories are preserved");
        try {
            if (entry.timeline == Timeline.CANONICAL) {
                requireCanonicalFields(entry);
                GameSaveStore.Recovery nativeSave = requireNative(canonical, identity, entry.nativeGeneration,
                        entry.nativeSha256);
                return new Resolution(Classification.CANONICAL, Timeline.CANONICAL, null,
                        nativeSave.bytes, nativeSave.generation, entry.nativeSha256, null);
            }

            if (entry.branchId == null || !entry.sourceCheckpointId.matches(uuidPattern()))
                throw new IOException("Branch selector identity is incomplete");
            HistoricalBranchStore.Branch branch = branches.open(entry.branchId, identity);
            if (!entry.sourceCheckpointId.equals(branch.checkpointId))
                throw new IOException("Branch source checkpoint does not match active selector");
            GameSaveStore.Recovery nativeSave = requireNative(branch.saves, identity,
                    entry.nativeGeneration, entry.nativeSha256);
            boolean exact = entry.coherentCheckpointId.equals(branch.checkpointId) &&
                    entry.coherentNativeGeneration > 0 &&
                    entry.nativeGeneration == entry.coherentNativeGeneration &&
                    entry.nativeSha256.equals(entry.coherentNativeSha256) &&
                    nativeSave.bytes.length == branch.nativeLength() &&
                    branch.matchesSourceNative(nativeSave.bytes) &&
                    branch.machineLength() > 0;
            if (exact)
                return new Resolution(Classification.POTENTIAL_EXACT_STATE, Timeline.BRANCH, branch,
                        nativeSave.bytes, nativeSave.generation, entry.nativeSha256, null);
            return new Resolution(Classification.BRANCH_NATIVE_ONLY, Timeline.BRANCH, branch,
                    nativeSave.bytes, nativeSave.generation, entry.nativeSha256,
                    "Latest branch native save is valid; no matching machine checkpoint is current");
        } catch (IOException | RuntimeException invalid) {
            return unresolved(Classification.INVALID_TARGET,
                    "Selected native history failed identity or checksum validation; both histories are preserved");
        }
    }

    /** Internal explicit choice. It publishes PREPARED, revalidates the native target, then COMMITTED. */
    synchronized SelectionResult selectCanonical(CheckpointStore.Identity identity,
                                                 GameSaveStore canonical) throws IOException {
        Entry target = canonicalTarget(identity, canonical);
        return select(target, canonical);
    }

    /** Explicit recovery choice; prior selector bytes are moved intact into durable evidence first. */
    synchronized SelectionResult recoverCanonical(CheckpointStore.Identity identity,
                                                  GameSaveStore canonical) throws IOException {
        Entry target = canonicalTarget(identity, canonical);
        return recoverSelection(target, canonical);
    }

    /** Explicit branch recovery choice; the branch's immutable pair and latest PLSV are revalidated. */
    synchronized SelectionResult recoverBranch(CheckpointStore.Identity identity,
                                                HistoricalBranchStore branches,
                                                HistoricalBranchStore.Branch branch) throws IOException {
        promotions.assertUnblocked(identity);
        HistoricalBranchStore.Branch verified = verifiedBranch(identity, branches, branch);
        Entry target = branchTarget(identity, verified);
        return recoverSelection(target, verified.saves);
    }

    synchronized PendingSelection prepareCanonical(CheckpointStore.Identity identity,
                                                    GameSaveStore canonical) throws IOException {
        return prepare(canonicalTarget(identity, canonical), canonical);
    }

    /** Internal explicit choice. The branch and its latest actual PLSV generation are re-read before commit. */
    synchronized SelectionResult selectBranch(CheckpointStore.Identity identity,
                                               HistoricalBranchStore branches,
                                               HistoricalBranchStore.Branch branch) throws IOException {
        promotions.assertUnblocked(identity);
        PendingSelection pending = prepareBranch(identity, branches, branch);
        return commit(pending);
    }

    synchronized PendingSelection prepareBranch(CheckpointStore.Identity identity,
                                                  HistoricalBranchStore branches,
                                                  HistoricalBranchStore.Branch branch) throws IOException {
        promotions.assertUnblocked(identity);
        HistoricalBranchStore.Branch verified = verifiedBranch(identity, branches, branch);
        Entry target = branchTarget(identity, verified);
        return prepare(target, verified.saves);
    }

    synchronized SelectionResult commit(PendingSelection pending) throws IOException {
        if (pending == null || pending.targetStore == null)
            throw new IOException("Prepared timeline selection is incomplete");
        promotions.assertUnblocked(pending.identity);
        Entry prepared = pending.entry();
        return commitPrepared(prepared, pending.targetStore);
    }

    /** Exact resume is a read-only eligibility check; never select an older save as canonical. */
    synchronized GameSaveStore.Recovery verifiedCanonical(CheckpointStore.Identity identity,
            GameSaveStore canonical) throws IOException {
        promotions.assertUnblocked(identity);
        Entry entry=requireCommitted(identity);
        requireTimeline(entry,null);
        requireCanonicalFields(entry);
        return requireNative(canonical,identity,entry.nativeGeneration,entry.nativeSha256);
    }

    synchronized boolean exactCanonicalEligible(CheckpointStore.Identity identity,
            GameSaveStore canonical,CheckpointStore.Pair pair) throws IOException {
        if(pair==null || !pair.record.coherent() || !identity.sameAs(pair.record.identity))
            throw new IOException("Checkpoint lacks a verified coherent capture boundary");
        GameSaveStore.Recovery durable=verifiedCanonical(identity,canonical);
        return durable.generation==pair.record.nativeGeneration && durable.bytes!=null &&
                pair.record.nativeSha256.equals(sha256(durable.bytes)) &&
                MessageDigest.isEqual(durable.bytes,pair.nativeSave);
    }

    /** Called before any core save write. It proves the committed selector still owns the target journal. */
    synchronized void assertWritable(CheckpointStore.Identity identity, String branchId,
                                     GameSaveStore target) throws IOException {
        verifiedActiveNative(identity, branchId, target);
    }

    synchronized void assertNoNativeSave(CheckpointStore.Identity identity, String branchId,
                                         GameSaveStore target) throws IOException {
        // A missing snapshot is never an explicit Retry, even when reached from its button.
        checkSaveAdmission(identity,target,false);
        promotions.assertUnblocked(identity);
        Entry current=requireCommitted(identity);
        requireTimeline(current,branchId);
        try {
            if (requireNative(target,identity,current.nativeGeneration,current.nativeSha256).generation != 0)
                throw new IOException("Native save is unavailable; previously saved progress was kept");
        } catch (GameSaveStore.SaveFailure refusal) {
            if (refusal.reason == GameSaveStore.FailureReason.SLOT_UNREADABLE) throw holdRead(current,target);
            throw refusal;
        }
    }

    // Callers hold this timeline's monitor while verifying the committed route and exact bytes.
    private GameSaveStore.Recovery verifiedActiveNative(CheckpointStore.Identity identity, String branchId,
                                                        GameSaveStore target) throws IOException {
        promotions.assertUnblocked(identity);
        Entry entry = requireCommitted(identity);
        requireTimeline(entry, branchId);
        return requireNative(target, identity, entry.nativeGeneration, entry.nativeSha256);
    }

    /** Only a verified committed selector and its exact durable bytes may
     * suppress an identical native save. Missing/corrupt evidence is not equal. */
    synchronized boolean matchesVerifiedNative(CheckpointStore.Identity identity,String branchId,
            GameSaveStore target,byte[] candidate) throws IOException {
        promotions.assertUnblocked(identity);
        Entry current=requireCommitted(identity);
        requireTimeline(current,branchId);
        return matchesVerifiedNative(current,target,candidate);
    }

    private static boolean matchesVerifiedNative(Entry current,GameSaveStore target,byte[] candidate) throws IOException {
        GameSaveStore.Recovery durable=requireNative(target,current.identity,current.nativeGeneration,current.nativeSha256);
        return current.nativeGeneration>0 && durable.bytes!=null && candidate!=null &&
                MessageDigest.isEqual(durable.bytes,candidate) &&
                target.hasValidHistoryReceipt(current.identity.romSha256);
    }

    enum NativeFlushResult { VERIFIED, RETRYABLE_UNPUBLISHED, UNRESOLVED }

    /** The session owns this journal and immutable snapshot until the flush returns.
     * Idle ticks and pauses must not rotate away the last distinct recovery copy. */
    void flushNativeIfChanged(CheckpointStore.Identity identity, String branchId,
                              GameSaveStore target, byte[] snapshot) throws IOException {
        flushNativeIfChanged(identity, branchId, target, snapshot, false);
    }

    void flushNativeIfChanged(CheckpointStore.Identity identity, String branchId,
                              GameSaveStore target, byte[] snapshot, boolean explicitRetry) throws IOException {
        flushNativeIfChanged(identity, branchId, target, snapshot, () -> {}, false, explicitRetry);
    }

    NativeFlushResult flushCanonicalNativeForWorker(CheckpointStore.Identity identity, GameSaveStore target,
                                   byte[] snapshot, Runnable beforeWrite) throws IOException {
        return flushNativeIfChanged(identity, null, target, snapshot, beforeWrite, true, false);
    }

    synchronized boolean needsManualSaveReadRetry(CheckpointStore.Identity identity, GameSaveStore target) {
        return readRetry != null && !readRetry.attemptedPublication &&
                readRetry.target == target && readRetry.entry.identity.sameAs(identity);
    }

    synchronized void checkSaveAdmission(CheckpointStore.Identity identity, GameSaveStore target,
                                         boolean explicitRetry) throws IOException {
        if (readRetry == null) return;
        if (readRetry.attemptedPublication) throw new SavePublicationUnresolved(null);
        if (!explicitRetry || readRetry.target != target || !readRetry.entry.identity.sameAs(identity))
            throw new SaveReadRefused();
    }

    private synchronized SaveReadRefused holdRead(Entry entry, GameSaveStore target) {
        if (readRetry == null) readRetry = new ReadRetry(entry,target,false);
        return new SaveReadRefused();
    }

    private synchronized void finishReadAttempt(ReadRetry attempt, ReadRetry next) {
        if (attempt != null && readRetry == attempt) readRetry = next;
    }

    private NativeFlushResult flushNativeIfChanged(CheckpointStore.Identity identity, String branchId,
                              GameSaveStore target, byte[] snapshot, Runnable beforeWrite,
                              boolean forWorker, boolean explicitRetry) throws IOException {
        final Entry current;
        final ReadRetry retry;
        final ReadRetry attempt;
        synchronized (this) {
            checkSaveAdmission(identity,target,explicitRetry);
            retry = readRetry;
            promotions.assertUnblocked(identity);
            current=requireCommitted(identity);
            requireTimeline(current,branchId);
            if (retry != null && (retry.entry.generation != current.generation || !sameSelection(retry.entry,current)))
                throw new IOException("The prior save binding changed; an ordinary retry was refused");
            try {
                if (matchesVerifiedNative(current,target,snapshot)) {
                    finishReadAttempt(retry,null);
                    return NativeFlushResult.VERIFIED;
                }
            } catch (GameSaveStore.SaveFailure refusal) {
                if (refusal.reason == GameSaveStore.FailureReason.SLOT_UNREADABLE) throw holdRead(current,target);
                throw refusal;
            }
            // Spend the unreadable-slot permission before handing control to the writer.
            // Disk ambiguity marking is only best effort; the exact live host stays fenced.
            attempt=retry==null ? null : new ReadRetry(retry.entry,retry.target,true);
            if (attempt != null) readRetry=attempt;
        }
        beforeWrite.run();
        try {
            if (retry != null)
                target.writeBound(identity.romSha256,snapshot,current.nativeGeneration,current.nativeSha256);
            else target.write(identity.romSha256, snapshot);
        } catch (GameSaveStore.SaveFailure refusal) {
            if (refusal.isUnpublishedSlotReadFailure()) {
                finishReadAttempt(attempt,retry);
                throw holdRead(current,target);
            }
            if (refusal.isUnpublishedBindingChange()) {
                finishReadAttempt(attempt,retry);
                throw refusal;
            }
            NativeFlushResult classified = recordNativeFlushFailure(identity, branchId, target, refusal);
            if (classified == NativeFlushResult.RETRYABLE_UNPUBLISHED) {
                finishReadAttempt(attempt,retry);
                if (forWorker) return classified;
            } else if (attempt != null) throw new SavePublicationUnresolved(refusal);
            throw refusal;
        } catch (IOException failure) {
            recordNativeFlushFailure(identity, branchId, target, failure);
            if (attempt != null) throw new SavePublicationUnresolved(failure);
            throw failure;
        } catch (RuntimeException | OutOfMemoryError failure) {
            if (attempt != null) throw new SavePublicationUnresolved(failure);
            throw failure;
        }
        try {
            SelectionResult pointer = recordDurableSave(identity, branchId, target, snapshot);
            if (!pointer.committed || pointer.nativeGeneration <= 0 ||
                    !sha256(snapshot).equals(pointer.nativeSha256))
                throw new IOException("Active timeline native generation failed post-write verification");
        } catch (IOException failure) {
            // A read problem here is post-write. It cannot restore the pre-write Retry permission.
            recordNativeFlushFailure(identity, branchId, target, failure);
            if (attempt != null) throw new SavePublicationUnresolved(failure);
            throw failure;
        } catch (RuntimeException | OutOfMemoryError failure) {
            if (attempt != null) throw new SavePublicationUnresolved(failure);
            throw failure;
        }
        finishReadAttempt(attempt,null);
        return NativeFlushResult.VERIFIED;
    }

    /** Keep a still-verified selector retryable only when neither a journal
     * publication nor its own temp cleanup is in doubt. */
    synchronized NativeFlushResult recordNativeFlushFailure(CheckpointStore.Identity identity, String branchId,
            GameSaveStore target, IOException failure) {
        if (failure instanceof GameSaveStore.SaveFailure save && save.isUnpublishedSpaceFailure()) {
            try {
                assertWritable(identity, branchId, target);
                return NativeFlushResult.RETRYABLE_UNPUBLISHED;
            } catch (IOException | RuntimeException unverified) {
                // The previous binding must still be exact; do not guess recovery.
            }
        }
        markAmbiguous(identity);
        return NativeFlushResult.UNRESOLVED;
    }

    /** Called after every durable PLSV write; publishes and verifies the new selector generation. */
    synchronized SelectionResult recordDurableSave(CheckpointStore.Identity identity, String branchId,
                                                   GameSaveStore target, byte[] written) throws IOException {
        promotions.assertUnblocked(identity);
        Entry current = requireCommitted(identity);
        requireTimeline(current, branchId);
        GameSaveStore.Recovery latest = verifiedTarget(target, identity);
        if (latest.bytes == null || written == null || !MessageDigest.isEqual(latest.bytes, written) ||
                latest.generation != current.nativeGeneration + 1)
            throw new IOException("Durable native generation does not match the active timeline transaction");
        String transaction = UUID.randomUUID().toString();
        Entry prepared = current.with(1, State.PREPARED, latest.generation,
                sha256(latest.bytes), transaction);
        return select(prepared, target);
    }

    synchronized PromotionSelection promotionSelection(CheckpointStore.Identity identity) throws IOException {
        if (identity == null) throw new IOException("Promotion selector identity is unavailable");
        Read read = read(identity);
        if (read.failure != null || read.latest == null || read.latest.state != State.COMMITTED)
            throw new IOException("Promotion requires a committed active selector");
        return new PromotionSelection(read.latest);
    }

    /**
     * The sole selector path allowed through a pending promotion gate. The promotion store
     * revalidates the durable intent, branch, target PLSV generation and transaction scope.
     */
    synchronized SelectionResult selectCanonicalForPromotion(CheckpointStore.Identity identity,
                                                              GameSaveStore canonical,
                                                              String selectorTransactionId,
                                                              String promotionTransactionId,
                                                              String branchId) throws IOException {
        promotions.authorizeSelectorCommit(identity, canonical, promotionTransactionId, branchId);
        GameSaveStore.Recovery nativeSave = requireNative(canonical, identity,
                verifiedTarget(canonical, identity).generation,
                verifiedTarget(canonical, identity).bytes == null ? NONE :
                        sha256(verifiedTarget(canonical, identity).bytes));
        Entry target = new Entry(1, State.PREPARED, selectorTransactionId, identity,
                Timeline.CANONICAL, NONE, NONE, nativeSave.generation,
                nativeSave.bytes == null ? NONE : sha256(nativeSave.bytes), NONE, 0, NONE);
        Read current = readRaw(identity);
        if (current.failure == null && current.latest != null && current.latest.state == State.COMMITTED &&
                current.latest.timeline == Timeline.CANONICAL &&
                current.latest.transactionId.equals(selectorTransactionId) &&
                sameSelection(current.latest, target))
            return new SelectionResult(true, Timeline.CANONICAL, null,
                    nativeSave.generation, target.nativeSha256, null);
        if (current.failure == null && current.latest != null && current.latest.state == State.PREPARED &&
                current.latest.transactionId.equals(selectorTransactionId) &&
                sameSelection(current.latest, target))
            return commitPrepared(current.latest, canonical);
        if (current.failure != null || (current.latest != null && current.latest.state == State.AMBIGUOUS))
            return recoverSelection(target, canonical);
        if (current.latest != null && current.latest.state == State.PREPARED)
            return recoverSelection(target, canonical);
        PendingSelection pending = prepare(target, canonical);
        return commitPrepared(pending.entry(), canonical);
    }

    /** Ambiguity is durable when possible; a hard kill already leaves PREPARED as a fail-closed marker. */
    synchronized void markAmbiguous(CheckpointStore.Identity identity) {
        if (identity == null) return;
        try {
            Read read = readRaw(identity);
            if (read.latest == null) return;
            Entry ambiguous = next(read.latest, State.AMBIGUOUS);
            writeNext(ambiguous);
        } catch (IOException ignored) { }
    }

    private SelectionResult select(Entry requested, GameSaveStore target) throws IOException {
        PendingSelection pending = prepare(requested, target);
        return commitPrepared(pending.entry(), target);
    }

    private Entry canonicalTarget(CheckpointStore.Identity identity, GameSaveStore canonical) throws IOException {
        return canonicalEntry(identity, inspectCanonicalRecovery(identity, canonical));
    }

    private Entry canonicalEntry(CheckpointStore.Identity identity, GameSaveStore.Recovery nativeSave) {
        return new Entry(1, State.PREPARED, UUID.randomUUID().toString(), identity,
                Timeline.CANONICAL, NONE, NONE, nativeSave.generation,
                nativeSave.generation == 0 ? NONE : sha256(nativeSave.bytes), NONE, 0, NONE);
    }

    /** Read-only preflight for hosts that verify native bytes before committing recovery. */
    synchronized GameSaveStore.Recovery inspectCanonicalRecovery(CheckpointStore.Identity identity,
            GameSaveStore canonical) throws IOException {
        return readCanonical(identity, canonical, null, null, null);
    }

    private GameSaveStore.Recovery readCanonical(CheckpointStore.Identity identity, GameSaveStore canonical,
            HistoricalBranchStore coldBranches, CheckpointStore coldCheckpoints,
            SessionReceiptStore coldReceipts) throws IOException {
        if (identity == null || canonical == null)
            throw new IOException("Canonical selection identity is incomplete");
        promotions.assertUnblocked(identity);
        GameSaveStore.Recovery nativeSave = verifiedTarget(canonical, identity);
        boolean v1Reader = originalBatteryReader(identity);
        // A PLSV binds the ROM and bytes, not the core. A replacement build
        // needs a matching committed canonical selector, not a branch, a prepared
        // transaction, or a battery journal whose origin can only be guessed.
        RecoveryEvidence evidence = checkedRecoveryEvidence(identity);
        Entry owner = evidence.canonical;
        if (owner != null) {
            if (nativeSave.bytes == null || owner.nativeGeneration != nativeSave.generation ||
                    !owner.nativeSha256.equals(sha256(nativeSave.bytes)))
                throw new UnattributedBattery();
        } else {
            // A manual action is not provenance. Even the old reader must never
            // pass an unidentified battery (or substitute an empty one) to a host.
            if (coldBranches == null || coldCheckpoints == null || !evidence.noSelectorEvidence ||
                    (nativeSave.bytes != null && !v1Reader)) throw new UnattributedBattery();
            CartridgeHistoryEvidence.requireSettledBatteryJournal(
                    canonical.storageDirectory().toPath(), identity.romSha256);
            // A replacement build may enroll only a fresh namespace. A prior
            // lifecycle receipt proves an earlier run, never ownership of a save.
            if (!v1Reader) {
                if (coldReceipts == null) throw new UnattributedBattery();
                coldReceipts.requireNoHistoryForBootstrap(
                        SessionReceiptStore.Console.forStorage(identity.console), identity.romSha256);
            }
            promotions.requireNoHistoryForBootstrap(identity);
            coldBranches.requireNoHistoryForBootstrap(identity.romSha256);
            coldCheckpoints.requireNoHistoryForBootstrap(identity.romSha256);
            requireNoSelectorRemnants(identity);
        }
        return nativeSave;
    }

    /** Completed recovery can leave archived selectors after removing its transaction
     * marker. Those records (and failed temporary publications) still disprove a virgin
     * namespace for this game. Never use them to authorize a canonical battery. */
    private void requireNoSelectorRemnants(CheckpointStore.Identity identity) throws IOException {
        CartridgeHistoryEvidence.requireNoSelectorEntry(directory, identity);
        Path archived = directory.resolve("recovery-evidence");
        if (Files.notExists(archived, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(archived, LinkOption.NOFOLLOW_LINKS)) throw new UnattributedBattery();
        try (DirectoryStream<Path> dirs = Files.newDirectoryStream(archived)) {
            int inspected = 0;
            for (Path transaction : dirs) {
                if (++inspected > 256 || !transaction.getFileName().toString().matches(uuidPattern()) ||
                        !Files.isDirectory(transaction, LinkOption.NOFOLLOW_LINKS)) throw new UnattributedBattery();
                List<Entry> records = new ArrayList<>();
                if (!readArchivedRecoveryRecords(transaction, records) || records.isEmpty()) throw new UnattributedBattery();
                for (Entry record : records)
                    if (identity.romSha256.equals(record.identity.romSha256)) throw new UnattributedBattery();
            }
        } catch (java.nio.file.DirectoryIteratorException failure) { throw failure.getCause(); }
    }

    private HistoricalBranchStore.Branch verifiedBranch(CheckpointStore.Identity identity, HistoricalBranchStore branches,
                               HistoricalBranchStore.Branch branch) throws IOException {
        if (identity == null || branches == null || branch == null || !identity.sameAs(branch.identity))
            throw new IOException("Branch selection identity does not match the pinned game/core");
        if (!knownSaveCore(identity)) throw new IOException(UNSUPPORTED_READER);
        return branches.open(branch.id, identity);
    }

    private Entry branchTarget(CheckpointStore.Identity identity, HistoricalBranchStore.Branch verified) throws IOException {
        GameSaveStore.Recovery nativeSave = verifiedTarget(verified.saves, identity);
        if (nativeSave.bytes == null || nativeSave.bytes.length != verified.nativeLength())
            throw new IOException("Branch native save geometry is invalid");
        boolean coherentSource = nativeSave.generation == 1 &&
                verified.matchesSourceNative(nativeSave.bytes);
        return new Entry(1, State.PREPARED, UUID.randomUUID().toString(), identity,
                Timeline.BRANCH, verified.id, verified.checkpointId, nativeSave.generation,
                sha256(nativeSave.bytes), coherentSource ? verified.checkpointId : NONE,
                coherentSource ? 1 : 0, coherentSource ? sha256(verified.nativeSave()) : NONE);
    }

    private SelectionResult recoverSelection(Entry requested, GameSaveStore target) throws IOException {
        Path marker = beginRecoveryEvidence(requested);
        recoveryIdentity = requested.identity;
        try {
            SelectionResult result = select(requested, target);
            Files.deleteIfExists(marker);
            directorySync.sync(directory);
            return result;
        } finally {
            recoveryIdentity = null;
        }
    }

    private Path beginRecoveryEvidence(Entry requested) throws IOException {
        CheckpointStore.Identity identity = requested.identity;
        ensureDirectory();
        Path marker = recoveryMarker(identity);
        Path evidenceRoot = directory.resolve("recovery-evidence");
        RecoveryEvidence checked = checkedRecoveryEvidence(identity);
        // Recovery can archive both selectors before normal prepare sees either one.
        if (requested.timeline == Timeline.BRANCH && checked.canonical != null)
            retainCanonicalWitness(checked.canonical);
        Path evidence = checked.directory;
        if (evidence == null) {
            Files.createDirectories(evidenceRoot);
            String transaction = UUID.randomUUID().toString();
            evidence = evidenceRoot.resolve(transaction);
            Files.createDirectory(evidence);
            directorySync.sync(evidenceRoot);
            byte[] markerBytes = encodeRecoveryMarker(transaction);
            Path temporary = directory.resolve(marker.getFileName() + ".tmp-" + UUID.randomUUID());
            try (FileChannel channel = FileChannel.open(temporary,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer data = ByteBuffer.wrap(markerBytes);
                while (data.hasRemaining()) channel.write(data);
                channel.force(true);
            }
            try { Files.move(temporary, marker, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException unsupported) {
                Files.deleteIfExists(temporary);
                throw new IOException("Timeline recovery marker requires atomic publication", unsupported);
            }
            directorySync.sync(directory);
        }

        for (int index = 0; index < 2; index++) {
            Path slot = slotPath(identity, index);
            if (!Files.exists(slot, LinkOption.NOFOLLOW_LINKS)) continue;
            Path preserved = evidence.resolve("slot" + index + "-" + UUID.randomUUID() + ".timeline.evidence");
            try { Files.move(slot, preserved, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException unsupported) {
                throw new IOException("Preserving selector evidence requires atomic rename", unsupported);
            }
            directorySync.sync(evidence);
            directorySync.sync(directory);
        }
        return marker;
    }

    private static boolean dsCartridge(CheckpointStore.Identity id) {
        return "ds".equals(id.console) && "melonds-libretro-ds".equals(id.coreId);
    }

    private static boolean gbaCartridge(CheckpointStore.Identity id) {
        return "gba".equals(id.console) && "mgba-libretro".equals(id.coreId);
    }

    private static boolean mgbaCartridge(CheckpointStore.Identity id) {
        return "mgba-libretro".equals(id.coreId)
                && SessionReceiptStore.Console.forStorage(id.console).isGameBoyFamily();
    }

    // A decodable identity is evidence, not permission. Only these reader/console
    // pairs implement the ownership checks for both selectors and native journals.
    private static boolean knownSaveCore(CheckpointStore.Identity id) {
        return id != null && (dsCartridge(id) || mgbaCartridge(id));
    }

    private static boolean originalBatteryReader(CheckpointStore.Identity id) {
        if (!"arm64-v8a".equals(id.abi) || id.libretroApi != 1) return false;
        if (gbaCartridge(id)) return GBA_V1_BATTERY_READER.equals(id.coreBinarySha256) &&
                GBA_V1_REVISION.equals(id.coreRevision) && "none".equals(id.coreFrontendRevision);
        return dsCartridge(id) && DS_V1_BATTERY_READER.equals(id.coreBinarySha256);
    }

    private static final class RecoveryEvidence {
        final Path directory;
        final Entry canonical;
        final boolean noSelectorEvidence;
        RecoveryEvidence(Path directory, Entry canonical, boolean noSelectorEvidence) {
            this.directory = directory;
            this.canonical = canonical;
            this.noSelectorEvidence = noSelectorEvidence;
        }
    }

    /** Keep only a committed, nonempty canonical binding; branches and newer selector
     * transaction numbers cannot attest to canonical battery contents. */
    private static Entry latestCanonical(Entry prior, Entry record) throws IOException {
        if (record == null || record.timeline != Timeline.CANONICAL || record.state != State.COMMITTED ||
                record.nativeGeneration <= 0) return prior;
        if (prior == null || record.nativeGeneration > prior.nativeGeneration) return record;
        if (record.nativeGeneration == prior.nativeGeneration && !record.nativeSha256.equals(prior.nativeSha256))
            throw new IOException("Conflicting canonical battery records; both histories were preserved");
        return prior;
    }

    private Path canonicalWitness(CheckpointStore.Identity id) {
        return directory.resolve(id.console + "-" + id.romSha256 + ".canonical-owner");
    }

    private Entry readCanonicalWitness(CheckpointStore.Identity id) throws IOException {
        Path path = canonicalWitness(id);
        if (Files.notExists(path, LinkOption.NOFOLLOW_LINKS)) return null;
        Entry record = readValidatedEntry(path);
        if (latestCanonical(null, record) == null || !id.sameAs(record.identity))
            throw new IOException("Canonical battery ownership is unresolved; saved histories were preserved");
        return record;
    }

    /** Both rolling selector slots are replaced by a branch transaction. Preserve the
     * last verified canonical record separately before switching, not on every save. */
    private void retainCanonicalWitness(Entry record) throws IOException {
        Entry prior = readCanonicalWitness(record.identity);
        if (prior != null && (prior.nativeGeneration > record.nativeGeneration ||
                (prior.nativeGeneration == record.nativeGeneration && !prior.nativeSha256.equals(record.nativeSha256))))
            throw new IOException("Canonical battery ownership conflicts; saved histories were preserved");
        writeRecord(canonicalWitness(record.identity), record);
    }

    /** Inspect the live selectors and, after a crash, this transaction's archived
     * selectors before touching either history. A recovery marker names no core. */
    private RecoveryEvidence checkedRecoveryEvidence(CheckpointStore.Identity identity) throws IOException {
        boolean unreadable = false;
        List<Entry> records = new ArrayList<>();
        Slot[] slots = readDecodedSlots(identity);
        for (int i = 0; i < slots.length; i++) {
            if (slots[i] != null) records.add(slots[i].entry);
            else if (!Files.notExists(slotPath(identity, i), LinkOption.NOFOLLOW_LINKS)) unreadable = true;
        }
        Path marker = recoveryMarker(identity);
        Path root = directory.resolve("recovery-evidence");
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Timeline recovery evidence directory is unsafe");
        Path evidence = null;
        if (!Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = readBoundedRecord(marker);
            if (bytes == null) throw new IOException("Timeline recovery marker is invalid");
            evidence = root.resolve(decodeRecoveryMarker(bytes));
            if (!Files.isDirectory(evidence, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Timeline recovery evidence is unavailable");
            if (!readArchivedRecoveryRecords(evidence, records)) unreadable = true;
        }
        Entry canonical = readCanonicalWitness(identity);
        for (Entry record : records) {
            if (!identity.sameAs(record.identity))
                throw new IOException("The recorded game or core identity differs; the saved timeline was preserved");
            canonical = latestCanonical(canonical, record);
        }
        // A torn selector still marks a post-selector history. Only an independent,
        // intact canonical binding can authorize recovery when ownership was lost.
        if (unreadable && canonical == null)
            throw new IOException("Damaged selector evidence cannot identify the canonical battery owner");
        if (evidence != null && records.isEmpty() && canonical == null)
            throw new IOException("Cannot verify which core owns the interrupted recovery");
        return new RecoveryEvidence(evidence, canonical, evidence == null && records.isEmpty() && !unreadable);
    }

    /** Return false if a present archived record could not be decoded. */
    private static boolean readArchivedRecoveryRecords(Path evidence, List<Entry> records) throws IOException {
        int inspected = 0;
        boolean allReadable = true;
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(evidence)) {
            for (Path path : entries) {
                // Normally two selectors are archived. Bound repeated interrupted attempts.
                if (++inspected > 64 || !path.getFileName().toString().matches(
                        "slot[01]-" + uuidPattern() + "\\.timeline\\.evidence"))
                    throw new IOException("Timeline recovery evidence requires review");
                Entry record = readValidatedEntry(path);
                if (record != null) records.add(record);
                else allReadable = false;
            }
        }
        return allReadable;
    }

    private Path recoveryMarker(CheckpointStore.Identity identity) {
        return directory.resolve(identity.console + "-" + identity.romSha256 + ".recovery");
    }

    private static byte[] encodeRecoveryMarker(String transaction) {
        String body = "PLUMP_TIMELINE_RECOVERY|1|" + transaction;
        return (body + "|" + sha256(body.getBytes(StandardCharsets.UTF_8)) + "\n")
                .getBytes(StandardCharsets.UTF_8);
    }

    private static String decodeRecoveryMarker(byte[] bytes) throws IOException {
        String text = new String(bytes, StandardCharsets.UTF_8);
        if (!text.endsWith("\n") || text.endsWith("\n\n")) throw new IOException("Recovery marker terminator is invalid");
        String[] fields = text.substring(0, text.length() - 1).split("\\|", -1);
        if (fields.length != 4 || !"PLUMP_TIMELINE_RECOVERY".equals(fields[0]) ||
                !"1".equals(fields[1]) || !fields[2].matches(uuidPattern()))
            throw new IOException("Recovery marker structure is invalid");
        String body = String.join("|", fields[0], fields[1], fields[2]);
        if (!sha256(body.getBytes(StandardCharsets.UTF_8)).equals(fields[3]))
            throw new IOException("Recovery marker checksum is invalid");
        return fields[2];
    }

    private PendingSelection prepare(Entry requested, GameSaveStore targetStore) throws IOException {
        if (targetStore == null) throw new IOException("Timeline target PLSV store is unavailable");
        Entry prepared = next(requested, State.PREPARED);
        hit(FaultPoint.BEFORE_PREPARE);
        writeNext(prepared);
        verifyWritten(prepared);
        hit(FaultPoint.AFTER_PREPARE);
        return new PendingSelection(prepared, targetStore);
    }

    private SelectionResult commitPrepared(Entry prepared, GameSaveStore target) throws IOException {
        try {
            Entry latest = readRaw(prepared.identity).latest;
            if (latest == null || !prepared.transactionId.equals(latest.transactionId) ||
                    latest.state != State.PREPARED)
                throw new IOException("Prepared active timeline transaction could not be reread");
            requireNative(target, prepared.identity, prepared.nativeGeneration, prepared.nativeSha256);
            hit(FaultPoint.BEFORE_COMMIT);
            Entry committed = next(prepared, State.COMMITTED);
            writeNext(committed);
            verifyWritten(committed);
            hit(FaultPoint.AFTER_COMMIT);
            Read result = read(prepared.identity);
            if (result.failure != null || result.latest == null || result.latest.state != State.COMMITTED ||
                    !sameSelection(result.latest, committed))
                throw new IOException("Committed active timeline pointer failed readback validation");
            requireNative(target, committed.identity, committed.nativeGeneration, committed.nativeSha256);
            return new SelectionResult(true, committed.timeline, committed.branchId,
                    committed.nativeGeneration, committed.nativeSha256, null);
        } catch (IOException | RuntimeException failure) {
            markAmbiguous(prepared.identity);
            if (failure instanceof IOException) throw (IOException) failure;
            throw new IOException("Active timeline selection failed closed", failure);
        }
    }


    private Entry requireCommitted(CheckpointStore.Identity identity) throws IOException {
        Read result = read(identity);
        if (result.failure != null || result.latest == null || result.latest.state != State.COMMITTED)
            throw new IOException("Active timeline is ambiguous; native writes are blocked");
        return result.latest;
    }

    private void requireTimeline(Entry entry, String branchId) throws IOException {
        if (branchId == null) {
            if (entry.timeline != Timeline.CANONICAL) throw new IOException("Canonical writer does not own active timeline");
        } else if (entry.timeline != Timeline.BRANCH || !branchId.equals(entry.branchId)) {
            throw new IOException("Historical branch writer does not own active timeline");
        }
    }

    private static void requireCanonicalFields(Entry entry) throws IOException {
        if (!NONE.equals(entry.branchId) || !NONE.equals(entry.sourceCheckpointId) ||
                !NONE.equals(entry.coherentCheckpointId) || entry.coherentNativeGeneration != 0 ||
                !NONE.equals(entry.coherentNativeSha256))
            throw new IOException("Canonical selector contains branch metadata");
    }

    private static GameSaveStore.Recovery verifiedTarget(GameSaveStore store,
                                                         CheckpointStore.Identity identity) throws IOException {
        // Explicit selections and recovery can reach the journal without a selector.
        if (!knownSaveCore(identity)) throw new IOException(UNSUPPORTED_READER);
        if (store.hasUnsafePaths(identity.romSha256))
            throw new IOException("Native PLSV target contains a symlink or non-regular path");
        GameSaveStore.Recovery result = store.load(identity.romSha256);
        if (result.status == GameSaveStore.Status.UNREADABLE)
            throw new GameSaveStore.SaveFailure(GameSaveStore.FailureReason.SLOT_UNREADABLE, result.warning);
        if (result.warning != null || result.status == GameSaveStore.Status.CORRUPT ||
                result.status == GameSaveStore.Status.KNOWN_MISSING)
            throw new IOException("Native PLSV target is corrupt, missing-known, or ambiguous");
        if (result.status == GameSaveStore.Status.AVAILABLE &&
                (result.bytes == null || result.bytes.length == 0 || result.generation <= 0))
            throw new IOException("Native PLSV target has invalid generation or payload");
        if (result.status == GameSaveStore.Status.UNKNOWN && (result.bytes != null || result.generation != 0))
            throw new IOException("Empty native PLSV target has inconsistent metadata");
        return result;
    }

    private static GameSaveStore.Recovery requireNative(GameSaveStore store,
                                                        CheckpointStore.Identity identity,
                                                        long expectedGeneration, String expectedSha) throws IOException {
        GameSaveStore.Recovery result = verifiedTarget(store, identity);
        String actualSha = result.bytes == null ? NONE : sha256(result.bytes);
        if (result.generation != expectedGeneration || !actualSha.equals(expectedSha))
            throw new IOException("Native PLSV generation or checksum differs from active timeline pointer");
        return result;
    }

    private Entry next(Entry source, State state) throws IOException {
        Read raw = readRaw(source.identity);
        if (raw.failure != null)
            throw new IOException("Corrupt-present active timeline metadata is preserved; refusing to overwrite it");
        if (!allowedTransition(raw.latest, source, state))
            throw new IOException("Active timeline is ambiguous; an explicit evidence-preserving recovery choice is required");
        long max = 0;
        if (raw.latest != null) max = raw.latest.generation;
        if (max == Long.MAX_VALUE) throw new IOException("Active timeline selector generation exhausted");
        return source.with(max + 1, state, source.nativeGeneration, source.nativeSha256,
                source.transactionId == null ? UUID.randomUUID().toString() : source.transactionId);
    }

    private void writeNext(Entry entry) throws IOException {
        ensureDirectory();
        Read current = readRaw(entry.identity);
        if (current.failure != null)
            throw new IOException("Corrupt-present active timeline metadata is preserved; refusing to overwrite it");
        if (!allowedTransition(current.latest, entry, entry.state))
            throw new IOException("Active timeline generation transition is invalid");
        Slot[] slots = readSlots(entry.identity);
        int targetIndex;
        List<Slot> valid = new ArrayList<>();
        for (Slot slot : slots) if (slot != null) valid.add(slot);
        if (valid.isEmpty()) targetIndex = 0;
        else if (valid.size() == 1) targetIndex = 1 - valid.get(0).index;
        else {
            Slot oldest = valid.get(0).entry.generation <= valid.get(1).entry.generation ? valid.get(0) : valid.get(1);
            targetIndex = oldest.index;
        }

        if (entry.timeline == Timeline.BRANCH &&
                entry.state == State.PREPARED && latestCanonical(null, current.latest) != null)
            retainCanonicalWitness(current.latest);
        writeRecord(slotPath(entry.identity, targetIndex), entry);
    }

    /** Same bounded selector encoding and durable replace protocol for either record. */
    private void writeRecord(Path target, Entry entry) throws IOException {
        rejectSymlink(target);
        Path temporary = directory.resolve(target.getFileName() + ".tmp-" + UUID.randomUUID());
        byte[] bytes = encode(entry);
        boolean moved = false;
        try {
            hit(FaultPoint.BEFORE_TEMP_WRITE);
            try (FileChannel channel = FileChannel.open(temporary,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer data = ByteBuffer.wrap(bytes);
                int split = Math.max(1, data.remaining() / 2);
                int oldLimit = data.limit();
                data.limit(split);
                while (data.hasRemaining()) channel.write(data);
                hit(FaultPoint.AFTER_TEMP_WRITE);
                data.limit(oldLimit);
                while (data.hasRemaining()) channel.write(data);
                hit(FaultPoint.BEFORE_FILE_FSYNC);
                channel.force(true);
                hit(FaultPoint.AFTER_FILE_FSYNC);
            }
            hit(FaultPoint.BEFORE_RENAME);
            try { Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException unsupported) {
                throw new IOException("Timeline selector requires atomic metadata rename", unsupported);
            }
            moved = true;
            hit(FaultPoint.AFTER_RENAME);
            hit(FaultPoint.BEFORE_DIRECTORY_FSYNC);
            directorySync.sync(directory);
            hit(FaultPoint.AFTER_DIRECTORY_FSYNC);
            Entry readback = decode(Files.readAllBytes(target), entry.identity);
            if (!sameRecord(entry, readback)) throw new IOException("Timeline selector readback differs from publication");
            hit(FaultPoint.AFTER_READBACK);
        } finally {
            if (!moved) Files.deleteIfExists(temporary);
        }
    }

    private void verifyWritten(Entry expected) throws IOException {
        Slot[] slots = readSlots(expected.identity);
        boolean found = false;
        for (Slot slot : slots) if (slot != null && sameRecord(expected, slot.entry)) found = true;
        if (!found) throw new IOException("Timeline generation was not found after durable readback");
    }

    private Read read(CheckpointStore.Identity identity) {
        Read raw = readRaw(identity);
        if (raw.failure != null) return raw;
        if (raw.latest != null && raw.latest.state != State.COMMITTED) return raw;
        return raw;
    }

    private Read readRaw(CheckpointStore.Identity identity) {
        if (!knownSaveCore(identity))
            return new Read(null, false, Classification.CORE_BUILD_REVIEW_REQUIRED, UNSUPPORTED_READER);
        try {
            if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS))
                return new Read(null, true, null, null);
            if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
                return new Read(null, false, Classification.CORRUPT_POINTER, "Timeline metadata directory is unsafe");
            Path marker = recoveryMarker(identity);
            if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(marker) || !Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS))
                    return new Read(null, false, Classification.CORRUPT_POINTER, "Timeline recovery marker is unsafe");
                if (recoveryIdentity == null || !recoveryIdentity.sameAs(identity))
                    return new Read(null, false, Classification.CORRUPT_POINTER, "Explicit timeline recovery is incomplete");
            }
            Slot[] slots = readDecodedSlots(identity);
            int present = 0;
            int invalid = 0;
            List<Slot> valid = new ArrayList<>();
            for (int i = 0; i < slots.length; i++) {
                Path path = slotPath(identity, i);
                if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) continue;
                present++;
                if (slots[i] == null) invalid++;
                else valid.add(slots[i]);
            }
            if (present == 0) return new Read(null, true, null, null);
            if (invalid != 0) return new Read(null, false, Classification.CORRUPT_POINTER,
                    "At least one present active timeline generation is unreadable");
            if (valid.isEmpty()) return new Read(null, false, Classification.CORRUPT_POINTER, "No valid selector generation");
            valid.sort(Comparator.comparingLong(slot -> slot.entry.generation));
            if (valid.size() == 2 && valid.get(0).entry.generation == valid.get(1).entry.generation)
                return new Read(null, false, Classification.CORRUPT_POINTER, "Duplicate active timeline generation");
            Entry latest = valid.get(valid.size() - 1).entry;
            for (Slot slot : valid) {
                if (!identity.sameAs(slot.entry.identity)) {
                    // Only an intact prepared+committed transaction merits this diagnosis.
                    // Foreign, torn, mixed or malformed records never become loadable.
                    if (valid.size() == 2 && isCompletedOtherBuild(identity, valid.get(0).entry, latest))
                        return new Read(null, false, Classification.CORE_BUILD_REVIEW_REQUIRED, CORE_BUILD_REVIEW);
                    return new Read(null, false, Classification.CORRUPT_POINTER,
                            "Timeline selector does not match the current game and core; saved histories were preserved");
                }
            }
            return new Read(latest, false, null, null);
        } catch (IOException | RuntimeException invalid) {
            return new Read(null, false, Classification.CORRUPT_POINTER, "Active timeline metadata could not be read");
        }
    }

    private static boolean isCompletedOtherBuild(CheckpointStore.Identity current, Entry previous, Entry latest) {
        CheckpointStore.Identity recorded = latest.identity;
        return current.console.equals(recorded.console) &&
                current.coreId.equals(recorded.coreId) &&
                current.romSha256.equals(recorded.romSha256) && current.abi.equals(recorded.abi) &&
                current.libretroApi == recorded.libretroApi && !current.coreBinarySha256.equals(recorded.coreBinarySha256) &&
                latest.state == State.COMMITTED && previous.generation == latest.generation - 1 &&
                allowedTransition(previous, latest, State.COMMITTED);
    }

    /** Mutation and readback callers require the exact current identity, without diagnostic exceptions. */
    private Slot[] readSlots(CheckpointStore.Identity identity) throws IOException {
        Slot[] slots = readDecodedSlots(identity);
        for (Slot slot : slots) {
            if (slot != null && !identity.sameAs(slot.entry.identity))
                throw new IOException("Timeline selector belongs to another ROM/core/ABI");
        }
        return slots;
    }

    /** Fully decode bounded records; callers must check identity before using any entry. */
    private Slot[] readDecodedSlots(CheckpointStore.Identity identity) throws IOException {
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS) &&
                !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Timeline metadata directory is unsafe");
        Slot[] slots = new Slot[2];
        for (int index = 0; index < slots.length; index++) {
            Path path = slotPath(identity, index);
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) continue;
            Entry entry = readValidatedEntry(path);
            if (entry != null) slots[index] = new Slot(index, entry);
        }
        return slots;
    }

    private static Entry readValidatedEntry(Path path) throws IOException {
        byte[] bytes = readBoundedRecord(path);
        if (bytes == null) return null;
        try { return decode(bytes); }
        catch (IOException | IllegalArgumentException invalid) { return null; }
    }

    private static byte[] readBoundedRecord(Path path) throws IOException {
        rejectSymlink(path);
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
        try (FileChannel source = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            long size = source.size();
            if (size > MAX_RECORD_BYTES) return null;
            ByteBuffer record = ByteBuffer.allocate((int) size);
            while (record.hasRemaining()) {
                if (source.read(record) <= 0) throw new IOException("Timeline record changed during read");
            }
            if (source.size() != size) throw new IOException("Timeline record changed during read");
            return record.array();
        }
    }

    private void ensureDirectory() throws IOException {
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Active timeline metadata directory is not a private directory");
            return;
        }
        Path parent = directory.getParent();
        if (parent != null && Files.exists(parent, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(parent))
            throw new IOException("Active timeline metadata parent is a symlink");
        Files.createDirectories(directory);
        if (parent != null) directorySync.sync(parent);
    }

    private Path slotPath(CheckpointStore.Identity identity, int index) {
        return directory.resolve(identity.console + "-" + identity.romSha256 + "." + index + ".timeline");
    }

    private static void rejectSymlink(Path path) throws IOException {
        if (Files.isSymbolicLink(path)) throw new IOException("Active timeline path is a symlink");
    }

    private static byte[] encode(Entry entry) {
        String[] values = {
                Integer.toString(VERSION), entry.state.name(), entry.transactionId,
                entry.identity.console, entry.identity.romSha256, entry.identity.coreId,
                entry.identity.coreRevision, entry.identity.coreFrontendRevision,
                entry.identity.coreBinarySha256, entry.identity.abi,
                Integer.toString(entry.identity.libretroApi), entry.timeline.name(), entry.branchId,
                entry.sourceCheckpointId, Long.toString(entry.nativeGeneration), entry.nativeSha256,
                entry.coherentCheckpointId, Long.toString(entry.coherentNativeGeneration),
                entry.coherentNativeSha256
        };
        StringBuilder body = new StringBuilder(MAGIC).append('\n');
        for (int i = 0; i < KEYS.length; i++) body.append(KEYS[i]).append('=').append(values[i]).append('\n');
        body.append("selector_generation=").append(entry.generation).append('\n');
        String checksum = sha256(body.toString().getBytes(StandardCharsets.UTF_8));
        body.append("selector_sha256=").append(checksum).append('\n');
        return body.toString().getBytes(StandardCharsets.UTF_8);
    }

    private static Entry decode(byte[] bytes, CheckpointStore.Identity expected) throws IOException {
        Entry entry = decode(bytes);
        if (!expected.sameAs(entry.identity)) throw new IOException("Timeline selector belongs to another ROM/core/ABI");
        return entry;
    }

    private static Entry decode(byte[] bytes) throws IOException {
        if (bytes.length > MAX_RECORD_BYTES) throw new IOException("Timeline selector exceeds bound");
        String text = new String(bytes, StandardCharsets.UTF_8);
        String[] lines = text.split("\\n", -1);
        if (lines.length != KEYS.length + 4 || !MAGIC.equals(lines[0]) || !lines[lines.length - 1].isEmpty())
            throw new IOException("Timeline selector structure is invalid");
        StringBuilder body = new StringBuilder(lines[0]).append('\n');
        String[] values = new String[KEYS.length];
        for (int i = 0; i < KEYS.length; i++) {
            String prefix = KEYS[i] + '=';
            if (!lines[i + 1].startsWith(prefix) || lines[i + 1].indexOf('=', prefix.length()) >= 0)
                throw new IOException("Timeline selector field is invalid");
            values[i] = lines[i + 1].substring(prefix.length());
            body.append(lines[i + 1]).append('\n');
        }
        if (!lines[KEYS.length + 1].startsWith("selector_generation="))
            throw new IOException("Timeline selector generation is absent");
        long generation = parsePositive(lines[KEYS.length + 1].substring("selector_generation=".length()));
        body.append(lines[KEYS.length + 1]).append('\n');
        if (!lines[KEYS.length + 2].startsWith("selector_sha256=") ||
                !sha256(body.toString().getBytes(StandardCharsets.UTF_8)).equals(
                        lines[KEYS.length + 2].substring("selector_sha256=".length())))
            throw new IOException("Timeline selector checksum mismatch");
        if (!Integer.toString(VERSION).equals(values[0])) throw new IOException("Timeline selector version is unsupported");
        CheckpointStore.Identity actual;
        try {
            actual = new CheckpointStore.Identity(values[3], values[4], values[5], values[6], values[7],
                    values[8], values[9], Integer.parseInt(values[10]));
        } catch (RuntimeException invalid) { throw new IOException("Timeline selector identity is invalid", invalid); }
        State state;
        Timeline timeline;
        long nativeGeneration = parseNonNegative(values[14]);
        long coherentGeneration = parseNonNegative(values[17]);
        try {
            state = State.valueOf(values[1]);
            timeline = Timeline.valueOf(values[11]);
        } catch (IllegalArgumentException invalid) { throw new IOException("Timeline selector state is invalid", invalid); }
        if (!values[2].matches(uuidPattern()) || nativeGeneration == 0 != NONE.equals(values[15]) ||
                (nativeGeneration > 0 && !values[15].matches("[0-9a-f]{64}")) ||
                coherentGeneration == 0 != NONE.equals(values[18]) ||
                (coherentGeneration > 0 && !values[18].matches("[0-9a-f]{64}")))
            throw new IOException("Timeline selector generation/hash fields are invalid");
        if (timeline == Timeline.CANONICAL) {
            if (!NONE.equals(values[12]) || !NONE.equals(values[13]) || !NONE.equals(values[16]) ||
                    coherentGeneration != 0 || !NONE.equals(values[18]))
                throw new IOException("Canonical timeline contains branch-only metadata");
        } else if (!values[12].matches(uuidPattern()) || !values[13].matches(uuidPattern()) ||
                (coherentGeneration > 0 && !values[16].matches(uuidPattern())) ||
                (coherentGeneration == 0 && !NONE.equals(values[16]))) {
            throw new IOException("Branch timeline metadata is invalid");
        }
        return new Entry(generation, state, values[2], actual, timeline, values[12], values[13],
                nativeGeneration, values[15], values[16], coherentGeneration, values[18]);
    }

    private static boolean sameSelection(Entry a, Entry b) {
        return a.identity.sameAs(b.identity) && a.timeline == b.timeline &&
                a.branchId.equals(b.branchId) && a.sourceCheckpointId.equals(b.sourceCheckpointId) &&
                a.nativeGeneration == b.nativeGeneration && a.nativeSha256.equals(b.nativeSha256) &&
                a.coherentCheckpointId.equals(b.coherentCheckpointId) &&
                a.coherentNativeGeneration == b.coherentNativeGeneration &&
                a.coherentNativeSha256.equals(b.coherentNativeSha256) &&
                a.transactionId.equals(b.transactionId);
    }

    private static boolean allowedTransition(Entry current, Entry next, State targetState) {
        if (current == null) return targetState == State.PREPARED;
        if (targetState == State.PREPARED)
            return current.state == State.COMMITTED && !current.transactionId.equals(next.transactionId);
        if (targetState == State.COMMITTED)
            return current.state == State.PREPARED && current.transactionId.equals(next.transactionId) &&
                    sameSelection(current, next);
        return targetState == State.AMBIGUOUS && current.state != State.AMBIGUOUS &&
                current.transactionId.equals(next.transactionId) && sameSelection(current, next);
    }

    private static boolean sameRecord(Entry a, Entry b) {
        return a.generation == b.generation && a.state == b.state && sameSelection(a, b);
    }

    private static Resolution unresolved(Classification classification, String detail) {
        return new Resolution(classification, null, null, null, 0, NONE, detail);
    }

    private void hit(FaultPoint point) throws IOException { faults.at(point); }

    private static long parsePositive(String value) throws IOException {
        long parsed = parseNonNegative(value);
        if (parsed == 0) throw new IOException("Timeline generation must be positive");
        return parsed;
    }

    private static long parseNonNegative(String value) throws IOException {
        try {
            if (value == null || !value.matches("0|[1-9][0-9]{0,18}")) throw new NumberFormatException();
            return Long.parseLong(value);
        } catch (NumberFormatException invalid) { throw new IOException("Timeline generation is invalid", invalid); }
    }

    private static String uuidPattern() {
        return "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    }

    static String sha256(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder value = new StringBuilder(64);
            for (byte item : digest) value.append(String.format(Locale.ROOT, "%02x", item & 255));
            return value.toString();
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    private static void syncDirectory(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) { channel.force(true); }
    }
}
