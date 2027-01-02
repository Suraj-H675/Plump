package dev.plump.emulator;

import java.io.IOException;
import java.util.EnumMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/** Process-wide serialization boundary for the existing GBA and DS activity hosts. */
final class EmulatorSessionOwner {
    enum Console { GBA, DS }

    interface Host {
        boolean initializeCore();
        boolean stopAndSave();
        default StopResult stopAndSaveResult() {
            boolean stopped = stopAndSave();
            return StopResult.legacy(stopped);
        }
        default StopResult stopAndSaveResult(boolean explicitRetry) { return stopAndSaveResult(); }
        /**
         * Called only after frame/audio quiescence, immediately before native
         * unload. An experimental DLDI host closes and commits its disk here,
         * never on ordinary pause/resume. Default preserves legacy save hosts.
         */
        default StopResult finalizeStorageBeforeUnload() { return StopResult.legacy(true); }
        boolean startLoops(long runToken);
        void unloadGame();
        void shutdownCore();
        default CheckpointStore checkpointStore() { return null; }
        default CheckpointStore.Identity checkpointIdentity() { return null; }
        default ActiveTimelineStore activeTimelineStore() { return null; }
        default GameSaveStore canonicalGameSaveStore() { return null; }
        default CheckpointStore.Capture captureCheckpoint() {
            return CheckpointStore.Capture.unsupported(0, "Checkpoint serializer unavailable");
        }
        default HistoricalBranchStore historicalBranchStore() { return null; }
        default NativeSavePromotionStore.NativeSaveMode nativeSavePromotionMode() {
            return NativeSavePromotionStore.NativeSaveMode.UNKNOWN;
        }
        default void nativeSavePromotionCommitted() { }
        default RestoreDisposition restoreHistoricalBranch(HistoricalBranchStore.Branch branch) {
            return RestoreDisposition.FAILED;
        }
        default void checkpointFailed(String message) { }
        // Experimental DS only. The existing owner and storage lease remain
        // the exclusive execution and allocation boundaries.
        default boolean coherentCheckpointHost() { return false; }
        default boolean coherentCheckpointAvailable() { return false; }
        default StorageOwnership checkpointOwnership() { return null; }
        default long checkpointFrame() { return 0; }
        default boolean coherentAutoEnabled() { return false; }
        default boolean frameBoundaryAutomatic() { return false; }
        default FrameCapture captureAtFrameBoundary(long run) throws IOException {
            throw new IOException("Frame boundary capture unavailable");
        }
        default void checkpointProfile(String stage,long micros) {}

        default int coherentAutoLimit() { return 0; }
        // Production hosts never opt in. A disposable external archive gate may
        // authorize one replacement at the cap; never remove before publication.
        default boolean rollingRetentionEnabled(){return false;}
        default boolean admitRollingReplacement(CheckpointStore.Identity identity,int cap) throws IOException { return false; }
        default void retireAfterRollingReplacement(CheckpointStore.Record replacement,int cap) throws IOException {}
        default void retentionDeferred(String reason) {}

        default boolean checkpointNativeProgressChanged() { return false; }
        default boolean resumeAutomatic(java.util.function.BooleanSupplier resume) { return false; }
        default void automaticBoundaryCaptured(String reason,long frame,long ms) {}
        default void automaticPublicationFinished(String reason,long frame,long ms,boolean committed) {}

        default void automaticCheckpointResult(String reason, CheckpointStore.Record record, String failure, long ms) {}

        default boolean reopenCoherentTimeline(HistoricalBranchStore.Branch branch,
                byte[] nativeSave, byte[] machineState) { return false; }
        default void discardCoherentCore() { }

    }

    enum StopWarning { AUTOSAVE_UNRESOLVED, SAVE_MEMORY_UNAVAILABLE, SAVE_READ_UNAVAILABLE, SAVE_PUBLICATION_UNCERTAIN }

    static final class StopResult {
        static final StopResult AUTOSAVE_UNRESOLVED =
                new StopResult(null, false, false, StopWarning.AUTOSAVE_UNRESOLVED);
        static final StopResult SAVE_MEMORY_UNAVAILABLE =
                new StopResult(null, false, false, StopWarning.SAVE_MEMORY_UNAVAILABLE);
        static final StopResult SAVE_READ_UNAVAILABLE =
                new StopResult(null, false, false, StopWarning.SAVE_READ_UNAVAILABLE);
        static final StopResult SAVE_PUBLICATION_UNCERTAIN =
                new StopResult(null, false, false, StopWarning.SAVE_PUBLICATION_UNCERTAIN);

        final VirtualSdGenerationStore.Outcome outcome;
        final boolean quiesced;
        final boolean terminal;
        private final StopWarning warning;

        StopResult(VirtualSdGenerationStore.Outcome outcome, boolean quiesced, boolean terminal) {
            this(outcome, quiesced, terminal, null);
        }

        private StopResult(VirtualSdGenerationStore.Outcome outcome, boolean quiesced, boolean terminal,
                           StopWarning warning) {
            this.outcome = outcome;
            this.quiesced = quiesced;
            this.terminal = terminal;
            this.warning = warning;
        }

        static StopResult legacy(boolean stopped) {
            // The legacy boolean only says the host stopped cleanly. It carries
            // no generation identity or durable publication proof.
            return new StopResult(null, stopped, false);
        }

        boolean permitsRetirement() {
            return quiesced && (outcome == null ||
                    outcome != VirtualSdGenerationStore.Outcome.RECOVERY_REQUIRED);
        }
    }

    static final class PauseDetails {
        private final HostToken host;
        private boolean saved;
        private Session session;
        private long revision;
        private StopWarning warning;
        private boolean consumed;

        private PauseDetails(HostToken host) { this.host = host; }

        boolean saved() { return saved; }
        boolean hasStopWarning() { return warning != null; }
    }

    enum RestoreDisposition { RESTORED_PAUSED, CANONICAL_FALLBACK_PAUSED, FAILED }

    static final class RestoreResult {
        final RestoreDisposition disposition;
        final String branchId;
        final String error;
        private RestoreResult(RestoreDisposition disposition, String branchId, String error) {
            this.disposition = disposition;
            this.branchId = branchId;
            this.error = error;
        }
    }

    interface GameLoader {
        /** Read-only veto while the previous session still owns its core. Never a load permit. */
        default String replacementBlocker() { return null; }
        /** Loads a ROM and fully validates/restores its native save before returning null. */
        String loadAndRestore();
        /** Branch identity selected by a validated cold recovery gate, if any. */
        default String selectedBranchId() { return null; }
        /** Releases a partially loaded ROM after a failed load/restore. */
        void discardFailedLoad();
    }

    static final class HostToken {
        final Console console;
        final long value;

        private HostToken(Console console, long value) {
            this.console = console;
            this.value = value;
        }
    }

    /** Unforgeable, short-lived proof that the owner holds its transition lock for a paused branch. */
    static final class PromotionLease {
        private final EmulatorSessionOwner owner;
        private final long hostValue;
        private final long sessionId;
        private final Console console;
        private final String gameId;
        private final String branchId;
        private boolean active = true;

        private PromotionLease(EmulatorSessionOwner owner, HostToken host, Session session) {
            this.owner = owner;
            hostValue = host.value;
            sessionId = session.id;
            console = session.console;
            gameId = session.gameId;
            branchId = session.branchId;
        }

        boolean isValid(CheckpointStore.Identity identity, String expectedBranchId) {
            return owner.validPromotionLease(this, identity, expectedBranchId);
        }

        long sessionId() { return sessionId; }
        String branchId() { return branchId; }
    }

    static final class PromotionContext {
        final CheckpointStore.Identity identity;
        final NativeSavePromotionStore.NativeSaveMode mode;
        final GameSaveStore canonical;
        final HistoricalBranchStore branches;
        final ActiveTimelineStore timelines;

        PromotionContext(CheckpointStore.Identity identity,
                         NativeSavePromotionStore.NativeSaveMode mode,
                         GameSaveStore canonical, HistoricalBranchStore branches,
                         ActiveTimelineStore timelines) {
            this.identity = identity;
            this.mode = mode;
            this.canonical = canonical;
            this.branches = branches;
            this.timelines = timelines;
        }
    }

    interface PromotionAction<T> {
        T run(PromotionLease lease, PromotionContext context) throws IOException;
    }

    static final class OpenResult {
        final boolean opened;
        final String error;
        final SessionReceiptStore.ReadResult previousReceipt;
        final boolean awaitingPauseReceipt;

        private OpenResult(boolean opened, String error, SessionReceiptStore.ReadResult previousReceipt) {
            this(opened, error, previousReceipt, false);
        }

        private OpenResult(boolean opened, String error, SessionReceiptStore.ReadResult previousReceipt,
                           boolean awaitingPauseReceipt) {
            this.opened = opened;
            this.error = error;
            this.previousReceipt = previousReceipt;
            this.awaitingPauseReceipt = awaitingPauseReceipt;
        }
    }

    private enum Phase { PAUSED, RUNNING, QUIESCING, RECOVERY_REQUIRED }
    private enum FailureNotice { AUDIO, SAVE }

    private static final class Session {
        final long id;
        String captureSessionId=java.util.UUID.randomUUID().toString();
        final Console console;
        final SessionReceiptStore.Console storageConsole;
        final String gameId;
        Phase phase;
        long runToken;
        long transitionRevision;
        long lastAutoAttemptFrame, lastCheckpointFrame;
        String branchId;
        StopResult stopResult;
        StopResult finalizationResult;
        boolean gameUnloaded;
        boolean pauseUnresolved;
        boolean manualReadRetry;
        boolean savePublicationUncertain;
        boolean pausedReceiptUnresolved;
        FailureNotice pendingFailureNotice;

        // Caller holds the owner monitor. A later phase must not revive an old UI notice.
        void transitionTo(Phase next) {
            pendingFailureNotice = null;
            transitionRevision++;
            phase = next;
        }

        Session(Console console, SessionReceiptStore.Console storageConsole, String gameId, Phase phase) {
            this.id = IDS.incrementAndGet();
            this.console = console;
            this.storageConsole = storageConsole;
            this.gameId = gameId;
            this.phase = phase;
        }
    }

    private static final class HostEntry {
        final HostToken token;
        final Host host;
        boolean initialized;
        boolean initializationAttempted;
        boolean coreShutdown;
        boolean retired;
        boolean failedLoadCleanup;
        boolean failedShutdown;

        HostEntry(HostToken token, Host host) {
            this.token = token;
            this.host = host;
        }
    }

    private static final EmulatorSessionOwner PROCESS = new EmulatorSessionOwner();
    private static final AtomicLong IDS = new AtomicLong();

    static EmulatorSessionOwner process() { return PROCESS; }

    private final ReentrantLock transitions = new ReentrantLock(true);
    private final EnumMap<Console, HostEntry> hosts = new EnumMap<>(Console.class);
    private final EnumMap<Console, Session> sessions = new EnumMap<>(Console.class);
    private SessionReceiptStore receipts;
    private Console exclusiveConsole;
    private RtcEntry rtc;

    /** Separate type: no RTC token can enter a stock replacement or checkpoint operation. */
    static final class RtcToken {
        final long generation;
        final String core,rom;
        private RtcToken(long generation,String core,String rom) {
            this.generation=generation;this.core=core;this.rom=rom;
        }
    }

    /**
     * RTC-only port. The implementation must acquire the bound lease before native
     * admission and verify actual disk receipts/pairs, not report cached success.
     * This owner neither acquires storage nor initializes a core by itself.
     */
    interface RtcPort {
        RtcLifecycleReceipt.Receipt admitAndLoad(RtcToken token) throws IOException;
        void requireHeld(RtcToken token) throws IOException;
        void requireBound(RtcToken token,RtcLifecycleReceipt.Receipt expected) throws IOException;
        boolean currentInMemory(RtcToken token);
        RtcLifecycleReceipt.Receipt running(RtcToken token,RtcLifecycleReceipt.Receipt expected) throws IOException;
        void startLoops(RtcToken token,long runToken) throws IOException;
        RtcLifecycleReceipt.Receipt joinAndPublishPaused(RtcToken token,RtcLifecycleReceipt.Receipt expected) throws IOException;
        void unload(RtcToken token) throws IOException;
        void shutdown(RtcToken token) throws IOException;
        RtcLifecycleReceipt.Receipt closed(RtcToken token,RtcLifecycleReceipt.Receipt expected) throws IOException;
        void releaseAfterClosed(RtcToken token,RtcLifecycleReceipt.Receipt expected) throws IOException;
    }

    private enum RtcPhase { RESERVED, ADMITTING, PAUSED, STARTING, RUNNING, QUIESCING, RETIRING, RELEASING, FROZEN }
    private static final class RtcEntry {
        final RtcToken token;
        RtcPhase phase=RtcPhase.RESERVED;
        RtcPort port;
        RtcLifecycleReceipt.Receipt receipt;
        long run;
        boolean transitioning;
        RtcEntry(RtcToken token){this.token=token;}
    }

    /** An RTC reservation and all stock attachments use exactly the same process transition lock. */
    RtcToken reserveRtc(String core,String rom) throws IOException {
        RtcSavePair.identity(core);RtcSavePair.identity(rom);
        transitions.lock();
        try {
            synchronized(this) {
                if(rtc!=null || !hosts.isEmpty() || !sessions.isEmpty() || exclusiveConsole!=null)return null;
                long generation=IDS.incrementAndGet();
                if(generation<=0)throw new IOException("RTC owner generation exhausted");
                RtcToken token=new RtcToken(generation,core,rom);
                rtc=new RtcEntry(token);return token;
            }
        } finally {transitions.unlock();}
    }

    /** Only a never-activated reservation may be abandoned without native or disk callbacks. */
    boolean cancelRtcReservation(RtcToken token) {
        transitions.lock();
        try {
            synchronized(this) {
                if(rtc==null || rtc.token!=token || rtc.phase!=RtcPhase.RESERVED || rtc.transitioning)return false;
                rtc=null;return true;
            }
        } finally {transitions.unlock();}
    }

    private synchronized RtcEntry enterRtc(RtcToken token,RtcPhase... allowed) {
        if(rtc==null || rtc.token!=token || rtc.transitioning)return null;
        for(RtcPhase phase:allowed)if(rtc.phase==phase){rtc.transitioning=true;return rtc;}
        return null;
    }
    private synchronized void leaveRtc(RtcEntry entry){entry.transitioning=false;}
    private synchronized void freezeRtc(RtcEntry entry){if(rtc==entry)entry.phase=RtcPhase.FROZEN;}
    private synchronized void phaseRtc(RtcEntry entry,RtcPhase phase){
        if(rtc!=entry || entry.phase==RtcPhase.FROZEN)throw new IllegalStateException("RTC reservation no longer current");
        entry.phase=phase;
    }
    private static void requireTuple(RtcLifecycleReceipt.Receipt receipt)throws IOException {
        if(receipt==null || receipt.state()==null || receipt.generation()<=0 || receipt.pairGeneration()<=0 ||
                receipt.pairGeneration()>receipt.generation() ||
                receipt.generation()==1 && (receipt.state()!=RtcLifecycleReceipt.State.PAUSED || receipt.pairGeneration()!=1))
            throw new IOException("RTC receipt tuple is unavailable");
        RtcSavePair.identity(receipt.pairDigest());
        if(receipt.pairGeneration()==1) {
            if(!"-".equals(receipt.previousPairDigest()))throw new IOException("RTC initial pair history is invalid");
        } else RtcSavePair.identity(receipt.previousPairDigest());
    }
    private static boolean samePair(RtcLifecycleReceipt.Receipt a,RtcLifecycleReceipt.Receipt b){
        return a.pairGeneration()==b.pairGeneration() && a.pairDigest().equals(b.pairDigest()) &&
                a.previousPairDigest().equals(b.previousPairDigest());
    }
    private static void requireNext(RtcLifecycleReceipt.Receipt prior,RtcLifecycleReceipt.Receipt next,
                                    RtcLifecycleReceipt.State state,boolean advancePair)throws IOException {
        requireTuple(next);
        if(next.state()!=state || prior.generation()==Long.MAX_VALUE || next.generation()!=prior.generation()+1 ||
                (advancePair ? prior.pairGeneration()==Long.MAX_VALUE ||
                        next.pairGeneration()!=prior.pairGeneration()+1 || !next.previousPairDigest().equals(prior.pairDigest())
                        : !samePair(prior,next)))
            throw new IOException("RTC lifecycle receipt transition is not bound to the expected pair");
    }
    private static void requireRtcBound(RtcEntry entry)throws IOException {
        entry.port.requireHeld(entry.token);
        entry.port.requireBound(entry.token,entry.receipt);
    }

    boolean activateRtc(RtcToken token,RtcPort port) {
        if(port==null)return false;
        transitions.lock();
        RtcEntry entry=enterRtc(token,RtcPhase.RESERVED);
        try {
            if(entry==null)return false;
            phaseRtc(entry,RtcPhase.ADMITTING);entry.port=port;
            RtcLifecycleReceipt.Receipt admitted=port.admitAndLoad(token);
            requireTuple(admitted);
            if(admitted.state()!=RtcLifecycleReceipt.State.PAUSED && admitted.state()!=RtcLifecycleReceipt.State.CLOSED)
                throw new IOException("RTC admission has no verified paused or closed pair");
            entry.receipt=admitted;requireRtcBound(entry);
            phaseRtc(entry,RtcPhase.PAUSED);return true;
        } catch(IOException | RuntimeException | OutOfMemoryError failure) {
            if(entry!=null)freezeRtc(entry);return false;
        } finally {if(entry!=null)leaveRtc(entry);transitions.unlock();}
    }

    boolean resumeRtc(RtcToken token) {
        transitions.lock();
        RtcEntry entry=enterRtc(token,RtcPhase.PAUSED);
        try {
            if(entry==null)return false;
            phaseRtc(entry,RtcPhase.STARTING);requireRtcBound(entry);
            RtcLifecycleReceipt.Receipt next=entry.port.running(token,entry.receipt);
            requireNext(entry.receipt,next,RtcLifecycleReceipt.State.RUNNING,false);
            entry.receipt=next;requireRtcBound(entry);
            synchronized(this){
                entry.run=IDS.incrementAndGet();
                if(entry.run<=0)throw new IOException("RTC run generation exhausted");
            }
            phaseRtc(entry,RtcPhase.RUNNING); // durable before the run is exposed to either worker
            entry.port.startLoops(token,entry.run);
            synchronized(this){return rtc==entry && entry.phase==RtcPhase.RUNNING;}
        } catch(IOException | RuntimeException | OutOfMemoryError failure) {
            if(entry!=null)freezeRtc(entry);return false;
        } finally {if(entry!=null)leaveRtc(entry);transitions.unlock();}
    }

    /** Frame side: no transition lock (the owning transition may be joining this worker). */
    boolean isCurrentRtcRun(RtcToken token,long run) {
        final RtcEntry entry;
        synchronized(this) {
            entry=rtc;
            if(entry==null || entry.token!=token || entry.phase!=RtcPhase.RUNNING || entry.run!=run)return false;
        }
        boolean held;
        try {held=entry.port.currentInMemory(token);}
        catch(RuntimeException | OutOfMemoryError failure){held=false;}
        if(!held){noteRtcRunFailure(token,run);return false;}
        synchronized(this){return rtc==entry && entry.phase==RtcPhase.RUNNING && entry.run==run;}
    }

    synchronized boolean noteRtcRunFailure(RtcToken token,long run) {
        if(rtc==null || rtc.token!=token || rtc.phase!=RtcPhase.RUNNING || rtc.run!=run)return false;
        rtc.phase=RtcPhase.FROZEN;return true;
    }

    private void pauseRtcEntry(RtcEntry entry)throws IOException {
        if(entry.phase==RtcPhase.PAUSED){requireRtcBound(entry);return;}
        phaseRtc(entry,RtcPhase.QUIESCING); // prevent new worker dispatch before joining
        requireRtcBound(entry);
        RtcLifecycleReceipt.Receipt next=entry.port.joinAndPublishPaused(entry.token,entry.receipt);
        requireNext(entry.receipt,next,RtcLifecycleReceipt.State.PAUSED,true);
        entry.receipt=next;requireRtcBound(entry);
        phaseRtc(entry,RtcPhase.PAUSED);
    }

    boolean pauseRtc(RtcToken token) {
        transitions.lock();
        RtcEntry entry=enterRtc(token,RtcPhase.RUNNING,RtcPhase.PAUSED);
        try {
            if(entry==null)return false;
            pauseRtcEntry(entry);return true;
        } catch(IOException | RuntimeException | OutOfMemoryError failure) {
            if(entry!=null)freezeRtc(entry);return false;
        } finally {if(entry!=null)leaveRtc(entry);transitions.unlock();}
    }

    boolean closeRtc(RtcToken token) {
        transitions.lock();
        RtcEntry entry=enterRtc(token,RtcPhase.RUNNING,RtcPhase.PAUSED);
        try {
            if(entry==null)return false;
            pauseRtcEntry(entry);
            phaseRtc(entry,RtcPhase.RETIRING);requireRtcBound(entry);
            entry.port.unload(token);entry.port.requireHeld(token);
            entry.port.shutdown(token);requireRtcBound(entry);
            // A cold CLOSED receipt can be adopted and safely closed without a run.
            // It is already the durable exact pair boundary; do not republish it.
            if(entry.receipt.state()!=RtcLifecycleReceipt.State.CLOSED){
                RtcLifecycleReceipt.Receipt next=entry.port.closed(token,entry.receipt);
                requireNext(entry.receipt,next,RtcLifecycleReceipt.State.CLOSED,false);
                entry.receipt=next;requireRtcBound(entry);
            }
            phaseRtc(entry,RtcPhase.RELEASING);
            entry.port.releaseAfterClosed(token,entry.receipt);
            synchronized(this){
                if(rtc!=entry || entry.phase!=RtcPhase.RELEASING)throw new IOException("RTC release authority changed");
                rtc=null;return true;
            }
        } catch(IOException | RuntimeException | OutOfMemoryError failure) {
            if(entry!=null)freezeRtc(entry);return false;
        } finally {if(entry!=null)leaveRtc(entry);transitions.unlock();}
    }

    EmulatorSessionOwner() { }

    HostToken attach(Console console, Host host, SessionReceiptStore receiptStore) {
        if (console == null || host == null || receiptStore == null) throw new IllegalArgumentException();
        transitions.lock();
        try {
            synchronized (this) {
                if (rtc != null) throw new IllegalStateException("An RTC owner reservation remains active");
                HostEntry old = hosts.get(console);
                if (old != null) throw new IllegalStateException("Prior " + console + " host is unresolved");
                if (receipts == null || (hosts.isEmpty() && sessions.isEmpty())) receipts = receiptStore;
                HostToken token = new HostToken(console, IDS.incrementAndGet());
                hosts.put(console, new HostEntry(token, host));
                return token;
            }
        } finally {
            transitions.unlock();
        }
    }

    boolean initialize(HostToken token) {
        transitions.lock();
        try {
            HostEntry entry = currentHost(token);
            if (entry == null) return false;
            if (entry.failedShutdown || entry.failedLoadCleanup || entry.coreShutdown) return false;
            synchronized (this) { if (entry.initialized) return true; }
            boolean ready;
            synchronized (this) { entry.initializationAttempted = true; }
            try { ready = entry.host.initializeCore(); }
            catch (RuntimeException failure) { ready = false; }
            if (ready) synchronized (this) { entry.initialized = true; }
            return ready;
        } finally {
            transitions.unlock();
        }
    }

    boolean isCurrentHost(HostToken token) { return currentHost(token) != null; }

    boolean isCurrentRun(HostToken token, long runToken) {
        synchronized (this) {
            HostEntry host = token == null ? null : hosts.get(token.console);
            Session session = token == null ? null : sessions.get(token.console);
            return host != null && host.token.value == token.value && !host.retired &&
                    session != null && session.phase == Phase.RUNNING && session.runToken == runToken &&
                    exclusiveConsole == token.console;
        }
    }

    boolean takeAudioFailureNotice(HostToken token, long runToken) {
        return takeFailureNotice(token, runToken, FailureNotice.AUDIO);
    }

    boolean takeSaveFailureNotice(HostToken token, long runToken) {
        return takeFailureNotice(token, runToken, FailureNotice.SAVE);
    }

    /** Consumes only the owner-admitted warning still owed to this exact run. */
    private synchronized boolean takeFailureNotice(HostToken token, long runToken, FailureNotice kind) {
        Session session = sessionFor(token);
        if (session == null || session.pendingFailureNotice != kind || session.runToken != runToken ||
                session.phase != Phase.RECOVERY_REQUIRED || exclusiveConsole != session.console)
            return false;
        session.pendingFailureNotice = null;
        return true;
    }

    boolean hasLoadedGame(HostToken token) {
        synchronized (this) {
            HostEntry host = token == null ? null : hosts.get(token.console);
            return host != null && host.token.value == token.value && sessions.containsKey(token.console);
        }
    }

    StopResult lastStopResult(HostToken token) {
        synchronized (this) {
            if (token == null) return null;
            HostEntry host = hosts.get(token.console);
            Session session = sessions.get(token.console);
            return host != null && host.token.value == token.value && session != null
                    ? session.stopResult : null;
        }
    }

    SessionReceiptStore.ReadResult readReceipt(Console console, String gameId) {
        return readReceipt(toReceiptConsole(console), gameId);
    }

    private SessionReceiptStore.ReadResult readReceipt(SessionReceiptStore.Console console, String gameId) {
        SessionReceiptStore store;
        synchronized (this) { store = receipts; }
        return store == null
                ? new SessionReceiptStore.ReadResult(SessionReceiptStore.State.UNKNOWN, null, false)
                : store.read(console, gameId);
    }

    NativeSavePromotionStore.Proposal proposeNativeSavePromotion(HostToken token) throws IOException {
        return withPausedBranch(token, null, (lease, context) -> context.timelines.promotions()
                .propose(lease, context.identity, context.mode, context.canonical, context.branches));
    }

    NativeSavePromotionStore.Approval approveNativeSavePromotion(HostToken token,
            NativeSavePromotionStore.Proposal proposal, String explicitConfirmation) throws IOException {
        if (proposal == null) throw new IOException("Promotion proposal is unavailable");
        return withPausedBranch(token, proposal.branchId, (lease, context) -> context.timelines.promotions()
                .approve(lease, proposal, explicitConfirmation, context.identity, context.mode,
                        context.canonical, context.branches));
    }

    NativeSavePromotionStore.Result promoteNativeSaveBranch(HostToken token,
            NativeSavePromotionStore.Approval approval) throws IOException {
        if (approval == null) throw new IOException("Promotion approval is unavailable");
        NativeSavePromotionStore.Result completed = retryCommittedPromotion(token, approval);
        if (completed != null) return completed;
        return withPausedBranch(token, approval.branchId, (lease, context) -> {
            NativeSavePromotionStore.Result result = context.timelines.promotions().promote(
                    lease, approval, context.identity, context.mode, context.canonical, context.branches);
            if (result.classification == NativeSavePromotionStore.Classification.COMMITTED) {
                HostEntry entry = currentHost(token);
                Session session = sessionFor(token);
                if (entry == null || session == null || !approval.branchId.equals(session.branchId))
                    throw new IOException("Promotion committed after the owned branch session changed");
                try { entry.host.nativeSavePromotionCommitted(); }
                catch (RuntimeException failure) {
                    markRecovery(session, true);
                    throw new IOException("Promotion committed, but the paused host could not adopt canonical saves", failure);
                }
                synchronized (this) {
                    // The loaded core still contains the branch session's in-memory state.
                    // Retire this host without another save; a fresh cold-open must use canonical.
                    session.transitionTo(Phase.RECOVERY_REQUIRED);
                    entry.failedShutdown = true;
                    exclusiveConsole = token.console;
                }
            }
            return result;
        });
    }

    private NativeSavePromotionStore.Result retryCommittedPromotion(HostToken token,
            NativeSavePromotionStore.Approval approval) throws IOException {
        transitions.lock();
        try {
            HostEntry entry = currentHost(token);
            Session session = sessionFor(token);
            if (entry == null || session == null || !entry.failedShutdown ||
                    session.phase != Phase.RECOVERY_REQUIRED || !approval.branchId.equals(session.branchId))
                return null;
            ActiveTimelineStore timelines;
            GameSaveStore canonical;
            HistoricalBranchStore branches;
            CheckpointStore.Identity identity;
            try {
                timelines = entry.host.activeTimelineStore();
                canonical = entry.host.canonicalGameSaveStore();
                branches = entry.host.historicalBranchStore();
                identity = entry.host.checkpointIdentity();
            }
            catch (RuntimeException unavailable) { throw new IOException("Promotion selector is unavailable", unavailable); }
            if (timelines == null || canonical == null || branches == null || identity == null) return null;
            return timelines.promotions().retryCommitted(approval, identity, canonical, branches);
        } finally { transitions.unlock(); }
    }

    private <T> T withPausedBranch(HostToken token, String requiredBranch,
                                   PromotionAction<T> action) throws IOException {
        if (action == null) throw new IOException("Promotion action is unavailable");
        transitions.lock();
        PromotionLease lease = null;
        Session session = null;
        boolean reserved = false;
        try {
            HostEntry entry = currentHost(token);
            session = sessionFor(token);
            if (entry == null || session == null || !entry.initialized || entry.failedLoadCleanup ||
                    entry.failedShutdown)
                throw new IOException("A live owned game session is required for promotion");
            synchronized (this) {
                if (session.phase != Phase.PAUSED || exclusiveConsole != null || session.branchId == null)
                    throw new IOException("Promotion requires the exclusive paused historical branch");
                if (requiredBranch != null && !requiredBranch.equals(session.branchId))
                    throw new IOException("Promotion branch no longer matches the owned session");
                exclusiveConsole = token.console;
                reserved = true;
            }
            CheckpointStore.Identity identity;
            ActiveTimelineStore timelines;
            HistoricalBranchStore branches;
            GameSaveStore canonical;
            NativeSavePromotionStore.NativeSaveMode mode;
            try {
                identity = entry.host.checkpointIdentity();
                timelines = entry.host.activeTimelineStore();
                branches = entry.host.historicalBranchStore();
                canonical = entry.host.canonicalGameSaveStore();
                mode = entry.host.nativeSavePromotionMode();
            } catch (RuntimeException unavailable) {
                throw new IOException("Promotion host identity or storage is unavailable", unavailable);
            }
            if (identity == null || !identity.romSha256.equals(session.gameId) || timelines == null ||
                    branches == null || canonical == null || mode == null)
                throw new IOException("Promotion host identity or native storage is incomplete");
            String expectedConsole = session.storageConsole.storageName();
            if (!expectedConsole.equals(identity.console))
                throw new IOException("Promotion console does not match the owned game session");
            HistoricalBranchStore.Branch branch = branches.open(session.branchId, identity);
            ActiveTimelineStore.PromotionSelection selection = timelines.promotionSelection(identity);
            if (selection.timeline != ActiveTimelineStore.Timeline.BRANCH ||
                    !session.branchId.equals(selection.branchId) || !branch.id.equals(selection.branchId))
                throw new IOException("Durable selector no longer owns the paused branch");
            lease = new PromotionLease(this, token, session);
            return action.run(lease, new PromotionContext(identity, mode, canonical, branches, timelines));
        } catch (IOException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw new IOException("Native-save promotion failed closed", failure);
        } finally {
            if (lease != null) lease.active = false;
            synchronized (this) {
                // Release only this invocation's temporary paused reservation.
                // Rejection must not revoke an incumbent; committed recovery keeps its fence.
                if (reserved && currentHost(token) != null && sessionFor(token) == session &&
                        session.phase == Phase.PAUSED && exclusiveConsole == token.console)
                    exclusiveConsole = null;
            }
            transitions.unlock();
        }
    }

    private boolean validPromotionLease(PromotionLease lease, CheckpointStore.Identity identity,
                                       String expectedBranchId) {
        if (lease == null || identity == null || !transitions.isHeldByCurrentThread() ||
                lease.owner != this || !lease.active || lease.gameId == null ||
                !lease.gameId.equals(identity.romSha256) || !lease.branchId.equals(expectedBranchId)) return false;
        synchronized (this) {
            HostEntry host = hosts.get(lease.console);
            Session session = sessions.get(lease.console);
            return exclusiveConsole == lease.console && host != null && host.token.value == lease.hostValue &&
                    session != null && session.id == lease.sessionId && session.phase == Phase.PAUSED &&
                    lease.gameId.equals(session.gameId) && lease.branchId.equals(session.branchId);
        }
    }

    OpenResult open(HostToken token, String gameId, GameLoader loader) {
        return open(token, token == null ? null : toReceiptConsole(token.console), gameId, loader);
    }

    OpenResult open(HostToken token, SessionReceiptStore.Console storageConsole,
                    String gameId, GameLoader loader) {
        if (gameId == null || !gameId.matches("[0-9a-f]{64}") || loader == null)
            return new OpenResult(false, "Invalid ROM identity", null);
        if (token == null) return new OpenResult(false, "Core is unavailable", null);
        if (storageConsole == null || (token.console == Console.GBA) != storageConsole.isGameBoyFamily())
            return new OpenResult(false, "ROM console does not match the active native host", null);
        transitions.lock();
        try {
            HostEntry entry = currentHost(token);
            if (entry == null || !entry.initialized) return new OpenResult(false, "Core is unavailable", null);
            if (entry.failedLoadCleanup || entry.failedShutdown)
                return new OpenResult(false, "A native core transition remains unresolved", null);
            SessionReceiptStore.ReadResult prior = readReceipt(storageConsole, gameId);
            if (prior.conflictingGeneration)
                return new OpenResult(false, "Conflicting session receipts. Both copies were preserved.", prior);
            synchronized (this) {
                if (exclusiveConsole != null && exclusiveConsole != token.console)
                    return new OpenResult(false, "Another console has an unresolved session", prior);
            }
            Session old;
            synchronized (this) { old = sessions.get(token.console); }
            if (old != null) {
                // A CLOSED receipt can fail after successful native unload.
                // Retry that durable boundary without re-entering the retired game.
                if (!old.gameUnloaded) {
                    // Do not stop, flush, unload, or close a usable game for a known-bad replacement.
                    // The actual loader must still validate the incoming game after retirement.
                    String blocker;
                    try { blocker = loader.replacementBlocker(); }
                    catch (RuntimeException | OutOfMemoryError unavailable) {
                        return new OpenResult(false, "Incoming game could not be checked; current game kept", prior);
                    }
                    if (blocker != null) return new OpenResult(false, blocker, prior);
                    if (!stopAndPublishPaused(entry, old))
                        return new OpenResult(false, "Previous session did not stop, save and publish safely", prior);
                    if (!finalizeBeforeUnload(entry, old)) {
                        markRecovery(old, true);
                        return new OpenResult(false,
                                "Previous game's storage could not be committed or cleaned up; switch blocked", prior);
                    }
                    try {
                        entry.host.unloadGame();
                        old.gameUnloaded = true;
                    }
                    catch (RuntimeException failure) {
                        markRecovery(old, true);
                        return new OpenResult(false, "Previous core unload failed", prior);
                    }
                }
                try { publish(old, SessionReceiptStore.State.CLOSED); }
                catch (IOException publicationFailure) {
                    markRecovery(old, true);
                    return new OpenResult(false, "Previous session close receipt was not durable", prior);
                }
                synchronized (this) {
                    sessions.remove(token.console);
                    if (exclusiveConsole == token.console) exclusiveConsole = null;
                }
            }
            String failure;
            try { failure = loader.loadAndRestore(); }
            catch (OutOfMemoryError exhausted) { failure = "Insufficient memory during native load"; }
            catch (RuntimeException exception) {
                failure = exception.getMessage() == null
                        ? "ROM load or native-save restore failed unexpectedly"
                        : exception.getMessage();
            }
            if (failure != null) {
                try { loader.discardFailedLoad(); }
                catch (RuntimeException | OutOfMemoryError cleanupFailure) {
                    synchronized (this) {
                        entry.failedLoadCleanup = true;
                        exclusiveConsole = token.console;
                    }
                    return new OpenResult(false,
                            failure + "; failed native cleanup requires a fresh process", prior);
                }
                return new OpenResult(false, failure, prior);
            }
            Session session = new Session(token.console, storageConsole, gameId, Phase.PAUSED);
            session.branchId = loader.selectedBranchId();
            synchronized (this) { sessions.put(token.console, session); }
            try {
                publish(session, SessionReceiptStore.State.PAUSED);
            } catch (IOException publicationFailure) {
                markPauseFailure(session);
                return new OpenResult(false, "ROM loaded, but its session receipt could not be made durable",
                        prior, true);
            }
            return new OpenResult(true, null, prior);
        } finally {
            transitions.unlock();
        }
    }

    boolean resume(HostToken token) {
        transitions.lock();
        try {
            HostEntry entry = currentHost(token);
            Session session = sessionFor(token);
            if (entry == null || session == null) return false;
            if (entry.failedLoadCleanup || entry.failedShutdown) return false;
            synchronized (this) {
                if (session.phase == Phase.RUNNING) return true;
                if (session.phase != Phase.PAUSED || exclusiveConsole != null ||
                        session.finalizationResult != null) return false;
                if (session.stopResult != null && session.stopResult.terminal) return false;
            }
            var attempt = new SessionReceiptStore.PublishAttempt();
            try { publish(session, SessionReceiptStore.State.RUNNING, attempt); }
            catch (IOException failure) {
                if (attempt.mayHavePublished()) {
                    synchronized (this) { session.pausedReceiptUnresolved = true; }
                }
                return false;
            }
            long runToken = IDS.incrementAndGet();
            synchronized (this) {
                session.runToken = runToken;
                session.transitionTo(Phase.RUNNING);
                session.stopResult = null;
                exclusiveConsole = token.console;
            }
            boolean started;
            try { started = entry.host.startLoops(runToken); }
            catch (RuntimeException failure) { started = false; }
            if (!started) markRecovery(session, true);
            return started;
        } finally {
            transitions.unlock();
        }
    }

    boolean pause(HostToken token) { return pause(token,"pause"); }

    boolean pause(HostToken token,String reason) { return pauseInternal(token,reason,true); }

    /** UI hint only. A retry must still pass the entire pause transaction. */
    synchronized boolean needsPauseRetry(HostToken token) {
        Session current = sessionFor(token);
        return current != null && (current.phase == Phase.RECOVERY_REQUIRED && !current.savePublicationUncertain &&
                (current.pauseUnresolved || current.manualReadRetry) ||
                current.phase == Phase.PAUSED && current.pausedReceiptUnresolved);
    }

    private synchronized void markPauseFailure(Session session) {
        markRecovery(session, true);
        session.pauseUnresolved = true;
    }

    PauseDetails pauseWithDetails(HostToken token, String reason) {
        PauseDetails details = new PauseDetails(token);
        details.saved = pauseInternal(token, reason, true, details);
        return details;
    }

    /** Reports one failed owned transition, not a queued save or audio notice. */
    synchronized StopWarning takePauseWarning(PauseDetails details) {
        if (details == null || details.consumed || details.warning == null) return null;
        details.consumed = true;
        Session current = sessionFor(details.host);
        if (current == null || current != details.session || current.transitionRevision != details.revision
                || current.phase != Phase.RECOVERY_REQUIRED || exclusiveConsole != current.console
                || !current.pauseUnresolved)
            return null;
        return details.warning;
    }

    private boolean pauseInternal(HostToken token,String reason,boolean captureAuto) {
        return pauseInternal(token, reason, captureAuto, null);
    }

    PauseDetails pauseFromButton(HostToken token) {
        PauseDetails details=new PauseDetails(token);
        details.saved=pauseInternal(token,"pause",true,details,true);
        return details;
    }

    private boolean pauseInternal(HostToken token, String reason, boolean captureAuto, PauseDetails details) {
        return pauseInternal(token,reason,captureAuto,details,false);
    }

    private boolean pauseInternal(HostToken token, String reason, boolean captureAuto, PauseDetails details,
                                  boolean fromButton) {
        transitions.lock();
        try {
            HostEntry entry = currentHost(token);
            Session session = sessionFor(token);
            if (entry == null) return false;
            if (entry.failedLoadCleanup || entry.failedShutdown) return false;
            if (session == null) return true;
            final boolean receiptOnly;
            final boolean explicitRetry;
            synchronized (this) {
                if (session.finalizationResult!=null) return true;
                receiptOnly = session.phase == Phase.PAUSED;
                explicitRetry = fromButton && session.phase == Phase.RECOVERY_REQUIRED &&
                        !session.savePublicationUncertain && (session.pauseUnresolved || session.manualReadRetry);
                if (receiptOnly) {
                    if (!session.pausedReceiptUnresolved) return true;
                } else {
                    if (exclusiveConsole != null && exclusiveConsole != token.console) return false;
                    session.pauseUnresolved = false;
                    session.transitionTo(Phase.QUIESCING);
                    exclusiveConsole = token.console;
                }
            }
            if (receiptOnly) {
                // Resume never started a core. Reconcile only its uncertain disk receipt.
                // In particular, do not take the active slot from another console.
                try { return publish(session, SessionReceiptStore.State.PAUSED); }
                catch (IOException failure) { return false; }
            }
            StopResult stopped = stopSession(entry, session, explicitRetry);
            if (stopped == null || !stopped.permitsRetirement() ||
                    (stopped.outcome != null &&
                            stopped.outcome != VirtualSdGenerationStore.Outcome.COMMITTED)) {
                synchronized (this) {
                    markPauseFailure(session);
                    if (details != null && stopped != null && stopped.warning != null) {
                        details.session = session;
                        details.revision = session.transitionRevision;
                        details.warning = stopped.warning;
                    }
                }
                return false;
            }
            try { publish(session, SessionReceiptStore.State.PAUSED); }
            catch (IOException failure) {
                markPauseFailure(session);
                return false;
            }
            synchronized (this) {
                session.transitionTo(Phase.PAUSED);
            }
            if(captureAuto)maybeCreateAutoCheckpoint(entry, session,reason);
            synchronized (this) { if (exclusiveConsole == token.console) exclusiveConsole = null; }
            return true;
        } finally {
            transitions.unlock();
        }
    }

    boolean closeHost(HostToken token) {
        transitions.lock();
        try {
            HostEntry entry = currentHost(token);
            if (entry == null) return false;
            if (entry.failedLoadCleanup || entry.failedShutdown) return false;
            Session session = sessionFor(token);
            final boolean ownsActiveSlot;
            synchronized (this) {
                ownsActiveSlot = exclusiveConsole == null || exclusiveConsole == token.console;
                if (session != null) {
                    if (!ownsActiveSlot) {
                        if (session.phase != Phase.PAUSED) return false;
                    } else {
                        session.transitionTo(Phase.QUIESCING);
                        exclusiveConsole = token.console;
                    }
                }
            }
            if (session != null) {
                boolean reusedTerminalStop = session.stopResult != null && session.stopResult.terminal;
                StopResult stopped = stopSession(entry, session);
                if (stopped == null || !stopped.permitsRetirement()) {
                    markRecovery(session, ownsActiveSlot);
                    return false;
                }
                if (ownsActiveSlot && !reusedTerminalStop)
                    maybeCreateAutoCheckpoint(entry, session,"retire");
                if (!session.gameUnloaded) {
                    if (!finalizeBeforeUnload(entry, session)) {
                        markRecovery(session, ownsActiveSlot);
                        return false;
                    }
                    try { entry.host.unloadGame(); session.gameUnloaded = true; }
                    catch (RuntimeException failure) { markRecovery(session, ownsActiveSlot); return false; }
                }
            }
            if (entry.initializationAttempted && !entry.coreShutdown) {
                try { entry.host.shutdownCore(); }
                catch (RuntimeException failure) {
                    synchronized (this) {
                        entry.failedShutdown = true;
                        if (ownsActiveSlot) exclusiveConsole = token.console;
                        if (session != null) session.transitionTo(Phase.RECOVERY_REQUIRED);
                    }
                    return false;
                }
                synchronized (this) {
                    entry.coreShutdown = true;
                    entry.initialized = false;
                }
            }
            return publishClosedAndRetire(entry, session, ownsActiveSlot);
        } finally {
            transitions.unlock();
        }
    }

    /** Only a Game Boy host which completed native retirement may expose this retry. */
    synchronized HostToken pendingGameBoyCloseReceipt() {
        HostEntry entry = hosts.get(Console.GBA);
        Session session = sessions.get(Console.GBA);
        return entry != null && session != null && session.phase == Phase.RECOVERY_REQUIRED &&
                session.gameUnloaded && entry.coreShutdown && !entry.failedShutdown && !entry.failedLoadCleanup
                ? entry.token : null;
    }

    boolean retryGameBoyCloseReceipt(HostToken token) {
        if (token == null || token.console != Console.GBA) return false;
        transitions.lock();
        try {
            final HostEntry entry;
            final Session session;
            final boolean ownedSlot;
            synchronized (this) {
                if (pendingGameBoyCloseReceipt() != token ||
                        (exclusiveConsole != null && exclusiveConsole != Console.GBA)) return false;
                entry = hosts.get(Console.GBA);
                session = sessions.get(Console.GBA);
                ownedSlot = exclusiveConsole == Console.GBA;
            }
            // This worker is not allowed to reenter any native or save transition.
            return publishClosedAndRetire(entry, session, ownedSlot);
        } finally {
            transitions.unlock();
        }
    }

    private boolean publishClosedAndRetire(HostEntry entry, Session session, boolean ownsActiveSlot) {
        if (session != null) {
            try { publish(session, SessionReceiptStore.State.CLOSED); }
            catch (IOException failure) { markRecovery(session, ownsActiveSlot); return false; }
        }
        synchronized (this) {
            Console console = entry.token.console;
            if (session != null) {
                sessions.remove(console);
                if (exclusiveConsole == console) exclusiveConsole = null;
            }
            entry.retired = true;
            hosts.remove(console);
        }
        return true;
    }

    boolean noteSaveFailure(HostToken token, long runToken) {
        return noteSaveFailure(token,runToken,false);
    }

    boolean noteSaveFailure(HostToken token, long runToken, boolean manualReadRetry) {
        return noteRunFailure(token, runToken, FailureNotice.SAVE, manualReadRetry);
    }

    boolean noteAudioFailure(HostToken token, long runToken) {
        return noteRunFailure(token, runToken, FailureNotice.AUDIO, false);
    }

    private boolean noteRunFailure(HostToken token, long runToken, FailureNotice kind, boolean manualReadRetry) {
        synchronized (this) {
            HostEntry host = token == null ? null : hosts.get(token.console);
            Session session = token == null ? null : sessions.get(token.console);
            if (host == null || host.token.value != token.value || session == null ||
                    session.phase != Phase.RUNNING || session.runToken != runToken) return false;
            session.transitionTo(Phase.RECOVERY_REQUIRED);
            session.pendingFailureNotice = kind;
            if (manualReadRetry) session.manualReadRetry = true;
            exclusiveConsole = token.console;
            return true;
        }
    }

    CheckpointStore.Record createManualCheckpoint(HostToken token) throws IOException {
        return createManualCheckpoint(token,VirtualSdGenerationStore.NO_CANCELLATION);
    }

    CheckpointStore.Record createManualCheckpoint(HostToken token,
            VirtualSdGenerationStore.TransactionControl control) throws IOException {
        transitions.lock();
        try {
            HostEntry entry = currentHost(token);
            Session session = sessionFor(token);
            if (entry == null || session == null || !entry.initialized)
                throw new IOException("No current loaded session for checkpoint capture");
            synchronized (this) {
                if (session.phase != Phase.PAUSED || exclusiveConsole != null)
                    throw new IOException("Checkpoint capture requires the exclusive paused session");
                if (session.branchId != null)
                    throw new IOException("Historical branches cannot publish canonical-tagged checkpoints");
                exclusiveConsole = token.console;
            }
            try {
                if(entry.host.coherentCheckpointHost())
                    {
                        CheckpointStore.Record record=createCoherentCheckpoint(entry,session,control,CheckpointStore.Kind.MANUAL);
                        session.lastCheckpointFrame=record.captureFrame;
                        return record;
                    }
                return createCheckpoint(entry, session, CheckpointStore.Kind.MANUAL);
            }
            finally {
                synchronized (this) { if (exclusiveConsole == token.console) exclusiveConsole = null; }
            }
        } finally {
            transitions.unlock();
        }
    }

    static final class FrameCapture {
        final long run,frame;
        final CheckpointStore.Capture capture;
        FrameCapture(long run,long frame,CheckpointStore.Capture capture) {
            this.run=run;this.frame=frame;this.capture=capture;
        }
    }

    private static long microsSince(long start){return (System.nanoTime()-start)/1000;}

    /** The accepted journal/selector transaction, using the immutable native
     * bytes from the exact captured frame rather than rereading a live core.
     * Called only under the coordinated lease and the owner's transition lock.
     * Failure after a possible write must block normal execution and recovery. */
    private static GameSaveStore.Recovery commitCapturedCanonical(Host host,
            CheckpointStore.Identity identity,byte[] bytes) throws IOException {
        var timelines=host.activeTimelineStore();
        var canonical=host.canonicalGameSaveStore();
        long begin=System.nanoTime();
        timelines.assertWritable(identity,null,canonical);
        boolean same=timelines.matchesVerifiedNative(identity,null,canonical,bytes);
        host.checkpointProfile("native-verify",microsSince(begin));
        if(!same) {
            host.checkpointOwnership().require(8L*1024*1024);
            try {
                begin=System.nanoTime();
                canonical.write(identity.romSha256,bytes);
                host.checkpointProfile("native-journal",microsSince(begin));
                begin=System.nanoTime();
                var result=timelines.recordDurableSave(identity,null,canonical,bytes);
                if(!result.committed || result.nativeGeneration<=0 ||
                        !ActiveTimelineStore.sha256(bytes).equals(result.nativeSha256))
                    throw new IOException("Captured native journal publication unresolved");
                host.checkpointProfile("native-selector",microsSince(begin));
            }catch(IOException | RuntimeException | OutOfMemoryError e) {
                timelines.markAmbiguous(identity);
                throw e;
            }
        }
        var verified=timelines.verifiedCanonical(identity,canonical);
        if(verified.generation<=0 || !java.security.MessageDigest.isEqual(verified.bytes,bytes))
            throw new IOException("Captured native bytes not durable");
        return verified;
    }

    /** No pause receipt or thread teardown: the session remains RUNNING.
     * Native progress is committed from the owned capture before the machine
     * pair can be published. The old native authority remains valid until the
     * same existing journal/selector transaction completes. */
    private boolean frameBoundaryCheckpoint(HostToken token,Session session,Host host,long run,String reason) {
        long start=System.nanoTime();
        var storage=host.checkpointOwnership();
        var control=VirtualSdGenerationStore.NO_CANCELLATION;
        CheckpointStore.Record record=null;
        String failure=null;
        final boolean[] nativeUnresolved={false};
        try {
            record=storage.run(control,()->{
                long stage=System.nanoTime();
                var identity=coherentIdentity(host,session);
                boolean rolling=admitCoherent(host,identity,CheckpointStore.Kind.AUTO,true);
                host.checkpointProfile("admission",microsSince(stage));
                var boundary=host.captureAtFrameBoundary(run);
                if(boundary.run!=run || !isCurrentRun(token,run) || boundary.frame<=0 ||
                        boundary.frame<=session.lastAutoAttemptFrame ||
                        boundary.capture==null || !boundary.capture.supported ||
                        boundary.capture.libretroApi!=identity.libretroApi)
                    throw new IOException("Frame capture unavailable, duplicate or stale");
                session.lastAutoAttemptFrame=boundary.frame;
                host.automaticBoundaryCaptured(reason,boundary.frame,microsSince(start)/1000);
                stage=System.nanoTime();
                DsCheckpointPair.verify(identity,boundary.capture.machineState,boundary.capture.nativeSave);
                host.checkpointProfile("pair-validation",microsSince(stage));
                // No later live save may interleave while this lease and the
                // transition lock are held. A newer guest write stays in RAM.
                nativeUnresolved[0]=true;
                var durable=commitCapturedCanonical(host,identity,boundary.capture.nativeSave);
                nativeUnresolved[0]=false;
                var captured=new CoherentCapture(identity,boundary.capture,session,boundary.frame,durable.generation);
                stage=System.nanoTime();
                CheckpointStore.Record replacement;
                try {
                    replacement=publishCoherentOwned(host,session,captured,control,CheckpointStore.Kind.AUTO);
                }finally{host.checkpointProfile("publication",microsSince(stage));}
                {
                    if(rolling) {
                        long retirement=System.nanoTime();
                        try {host.retireAfterRollingReplacement(replacement,host.coherentAutoLimit());}
                        catch(IOException | RuntimeException | OutOfMemoryError refused){
                            host.retentionDeferred(refused.getMessage()==null?"Retirement refused":refused.getMessage());
                        } finally{host.checkpointProfile("retirement",microsSince(retirement));}
                    }
                    return replacement;
                }
            });
            session.lastCheckpointFrame=record.captureFrame;
        }catch(IOException | RuntimeException | OutOfMemoryError e) {
            failure=e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();
            if(nativeUnresolved[0])markRecovery(session,true);
        }
        host.automaticCheckpointResult(reason,record,failure,microsSince(start)/1000);
        return !nativeUnresolved[0];
    }

    /** Owned immutable capture. Only this owner consumes the arrays returned by
     * the quiesced native host. Never references mutable guest memory. */
    private static final class CoherentCapture {
        final CheckpointStore.Identity identity;
        final CheckpointStore.Capture capture;
        final long run,frame,generation;
        final String epoch;
        CoherentCapture(CheckpointStore.Identity identity,CheckpointStore.Capture capture,Session session,
                long frame,long generation) {
            this.identity=identity;this.capture=capture;this.run=session.runToken;
            this.epoch=session.captureSessionId;this.frame=frame;this.generation=generation;
        }
    }

    private static void admitCoherent(Host host,CheckpointStore.Identity identity,CheckpointStore.Kind kind)
            throws IOException {
        admitCoherent(host,identity,kind,false);
    }

    private static boolean admitCoherent(Host host,CheckpointStore.Identity identity,CheckpointStore.Kind kind,
                                         boolean periodic) throws IOException {
        boolean rolling=false;
        if(kind==CheckpointStore.Kind.AUTO) {
            long count=host.checkpointStore().listMetadata(identity).stream()
                    .filter(r->r.coherent()&&r.kind==CheckpointStore.Kind.AUTO).count();
            int cap=host.coherentAutoLimit();
            if(count>=cap){
                if(!periodic || !host.rollingRetentionEnabled() || cap<=0 || count!=cap)
                    throw new IOException("Automatic history limit reached; existing checkpoints preserved");
                host.checkpointOwnership().require(CheckpointStore.MAX_MACHINE_BYTES+CheckpointStore.MAX_NATIVE_BYTES+4L*1024*1024);
                if(!host.admitRollingReplacement(identity,cap))
                    throw new IOException("Automatic history limit reached; existing checkpoints preserved");
                rolling=true;
            }
        }
        host.checkpointOwnership().require(CheckpointStore.MAX_MACHINE_BYTES+CheckpointStore.MAX_NATIVE_BYTES+4L*1024*1024);
        return rolling;
    }

    private CoherentCapture captureCoherentOwned(Host host,Session session,
            VirtualSdGenerationStore.TransactionControl control,CheckpointStore.Kind kind) throws IOException {
        CheckpointStore.Identity identity=coherentIdentity(host,session);
        long stage=System.nanoTime();
        admitCoherent(host,identity,kind);
        host.checkpointProfile("paused-admission",microsSince(stage));
        stage=System.nanoTime();
        GameSaveStore.Recovery durable=host.activeTimelineStore().verifiedCanonical(identity,host.canonicalGameSaveStore());
        host.checkpointProfile("paused-native-verify",microsSince(stage));
        long frame=host.checkpointFrame();
        if(frame<=0 || session.runToken<=0 || durable.generation<=0)
            throw new IOException("No durable guest execution boundary");
        CheckpointStore.Capture captured=host.captureCheckpoint();
        control.checkCancellation();
        if(frame!=host.checkpointFrame())throw new IOException("Guest execution advanced during checkpoint capture");
        if(captured==null||!captured.supported||captured.libretroApi!=identity.libretroApi)
            throw new IOException(captured==null?"No machine capture":captured.error==null?"Serializer capability mismatch":captured.error);
        stage=System.nanoTime();
        DsCheckpointPair.verify(identity,captured.machineState,captured.nativeSave);
        host.checkpointProfile("paused-pair-validation",microsSince(stage));
        stage=System.nanoTime();
        GameSaveStore.Recovery after=host.activeTimelineStore().verifiedCanonical(identity,host.canonicalGameSaveStore());
        if(after.generation!=durable.generation || !java.security.MessageDigest.isEqual(after.bytes,captured.nativeSave))
            throw new IOException("Capture no longer matches durable native generation");
        host.checkpointProfile("paused-native-reverify",microsSince(stage));
        return new CoherentCapture(identity,captured,session,frame,after.generation);
    }

    private CheckpointStore.Record publishCoherentOwned(Host host,Session session,CoherentCapture pending,
            VirtualSdGenerationStore.TransactionControl control,CheckpointStore.Kind kind) throws IOException {
        // A periodic publication may be delayed past resumed frames, never
        // past a different session, epoch, branch or verified native generation.
        if(!session.captureSessionId.equals(pending.epoch) || session.branchId!=null ||
                !pending.identity.sameAs(coherentIdentity(host,session)))
            throw new IOException("Captured checkpoint no longer belongs to the owned timeline");
        GameSaveStore.Recovery durable=host.activeTimelineStore().verifiedCanonical(pending.identity,host.canonicalGameSaveStore());
        if(durable.generation!=pending.generation || !java.security.MessageDigest.isEqual(durable.bytes,pending.capture.nativeSave))
            throw new IOException("Canonical progress advanced during checkpoint publication");
        host.checkpointOwnership().require((long)pending.capture.machineState.length+pending.capture.nativeSave.length+4L*1024*1024);
        return host.checkpointStore().createCoherent(pending.identity,pending.capture,pending.run,pending.epoch,
                pending.frame,durable,kind,control);
    }

    private CheckpointStore.Record createCoherentCheckpoint(HostEntry entry,Session session,
            VirtualSdGenerationStore.TransactionControl control,CheckpointStore.Kind kind) throws IOException {
        Host host=entry.host;
        StorageOwnership storage=host.checkpointOwnership();
        if(!host.coherentCheckpointAvailable() || storage==null)
            throw new IOException("Coherent checkpoints require supported DS cartridge mode");
        return storage.run(control,()->publishCoherentOwned(host,session,captureCoherentOwned(host,session,control,kind),control,kind));
    }

    /** One periodic operation at a time, holding the owner transition lock.
     * The host must defer ordinary periodic native flushes until this returns.
     * Resume happens only after the stopped-frame pair is verified. Publication
     * owns storage independently of the resumed guest, not of its timeline. */
    boolean periodicCoherentCheckpoint(HostToken token,long expectedRun,String reason) {
        transitions.lock();
        try {
            HostEntry entry=currentHost(token);
            Session session=sessionFor(token);
            if(entry==null||session==null||!isCurrentRun(token,expectedRun)||session.branchId!=null||
                    !entry.host.coherentAutoEnabled()||!entry.host.coherentCheckpointAvailable())return false;
            Host host=entry.host;
            if(host.frameBoundaryAutomatic())
                return frameBoundaryCheckpoint(token,session,host,expectedRun,reason);
            long start=System.nanoTime();
            StorageOwnership storage=host.checkpointOwnership();
            var control=VirtualSdGenerationStore.NO_CANCELLATION;
            try {
                // Do not interrupt the guest merely to discover a full history.
                storage.run(control,()->{admitCoherent(host,coherentIdentity(host,session),CheckpointStore.Kind.AUTO);return null;});
            }catch(IOException | RuntimeException e) {
                host.automaticCheckpointResult(reason,null,e.getMessage(),(System.nanoTime()-start)/1000000);
                return true;
            }
            host.checkpointProfile("baseline-admission",microsSince(start));
            long stopStart=System.nanoTime();
            if(!pauseInternal(token,reason,false))return false;
            host.checkpointProfile("baseline-stop-and-receipt",microsSince(stopStart));
            long frame=host.checkpointFrame();
            session.lastAutoAttemptFrame=frame;
            CoherentCapture capture=null;
            String failure=null;
            try {
                capture=storage.run(control,()->captureCoherentOwned(host,session,control,CheckpointStore.Kind.AUTO));
                host.automaticBoundaryCaptured(reason,capture.frame,(System.nanoTime()-start)/1000000);
            }catch(IOException | RuntimeException | OutOfMemoryError e){failure=e.getMessage();}
            // Resume is guarded by the Activity's foreground gate. No other
            // owner transition can interleave while this worker publishes.
            long restart=System.nanoTime();
            host.resumeAutomatic(()->resume(token));
            host.checkpointProfile("baseline-restart-and-receipt",microsSince(restart));
            CheckpointStore.Record record=null;
            if(capture!=null) {
                final CoherentCapture immutable=capture;
                long publicationStart=System.nanoTime();
                try {
                    record=storage.run(control,()->publishCoherentOwned(host,session,immutable,control,CheckpointStore.Kind.AUTO));
                    session.lastCheckpointFrame=record.captureFrame;
                }catch(IOException | RuntimeException | OutOfMemoryError e){failure=e.getMessage();}
                host.automaticPublicationFinished(reason,immutable.frame,(System.nanoTime()-publicationStart)/1000000,record!=null);
            }
            host.automaticCheckpointResult(reason,record,failure,(System.nanoTime()-start)/1000000);
            return true;
        }finally{transitions.unlock();}
    }

    enum CoherentAction { EXACT_CANONICAL, HISTORICAL, OPEN_EXISTING_BRANCH, RETURN_CANONICAL }

    /** Manual only, exclusively paused, with the same coordinated namespace lease
     * as cartridge saves. No native write is allowed until a target is verified
     * and the selector transaction has committed. */
    RestoreResult restoreCoherentCheckpoint(HostToken token,String checkpointId,
            CoherentAction action,VirtualSdGenerationStore.TransactionControl control) {
        transitions.lock();
        try {
            HostEntry entry=currentHost(token);
            Session session=sessionFor(token);
            if(entry==null || session==null || !entry.initialized || !entry.host.coherentCheckpointAvailable())
                return coherentFailed("Coherent cartridge session unavailable");
            synchronized(this) {
                if(session.phase!=Phase.PAUSED || exclusiveConsole!=null ||
                        session.finalizationResult!=null ||
                        (action==CoherentAction.RETURN_CANONICAL)!=(session.branchId!=null))
                    return coherentFailed("Restore requires an exclusive paused matching timeline");
                exclusiveConsole=token.console;
            }
            try {
                Host host=entry.host;
                return host.checkpointOwnership().run(control,()->restoreCoherentOwned(host,session,
                        checkpointId,action,control));
            } catch(IOException | RuntimeException | OutOfMemoryError failure) {
                return coherentFailed(failure.getMessage()==null?"Checkpoint transition failed":failure.getMessage());
            } finally {
                synchronized(this) {
                    if(session.phase==Phase.PAUSED && exclusiveConsole==token.console)exclusiveConsole=null;
                }
            }
        } finally { transitions.unlock(); }
    }

    private RestoreResult restoreCoherentOwned(Host host,Session session,String id,
            CoherentAction action,VirtualSdGenerationStore.TransactionControl control) throws IOException {
        CheckpointStore.Identity identity=coherentIdentity(host,session);
        GameSaveStore canonical=host.canonicalGameSaveStore();
        ActiveTimelineStore timelines=host.activeTimelineStore();
        HistoricalBranchStore branches=host.historicalBranchStore();
        CheckpointStore.Pair pair=null;
        HistoricalBranchStore.Branch target=null;
        ActiveTimelineStore.PendingSelection pending=null;
        byte[] nativeSave;
        byte[] machine=null;
        if(action==CoherentAction.RETURN_CANONICAL) {
            // The branch was durably flushed by pause. Keep its selector and
            // journal intact until the canonical ROM is successfully reopened.
            ActiveTimelineStore.Resolution selected=timelines.resolveExisting(identity,canonical,branches);
            if(!selected.mayLoad() || selected.branch==null || !session.branchId.equals(selected.branch.id))
                throw new IOException("Current historical authority is unresolved");
            GameSaveStore.Recovery current=timelines.inspectCanonicalRecovery(identity,canonical);
            if(current.status!=GameSaveStore.Status.AVAILABLE)
                throw new IOException("Latest verified canonical save is unavailable");
            nativeSave=current.bytes;
        } else if(action==CoherentAction.OPEN_EXISTING_BRANCH) {
            timelines.verifiedCanonical(identity,canonical);
            target=branches.openCoherent(id,identity,host.checkpointStore());
            GameSaveStore.Recovery current=target.saves.load(identity.romSha256);
            if(current.status!=GameSaveStore.Status.AVAILABLE || current.warning!=null)
                throw new IOException("Historical native progress unavailable");
            nativeSave=current.bytes;
        } else {
            pair=host.checkpointStore().readPair(id,identity);
            if(!pair.record.coherent())throw new IOException("Legacy checkpoint has no coherent native generation");
            if(action==CoherentAction.EXACT_CANONICAL) {
                if(!timelines.exactCanonicalEligible(identity,canonical,pair))
                    return coherentFailed("Stale checkpoint: canonical generation or digest advanced; restore as historical branch");
            } else {
                timelines.verifiedCanonical(identity,canonical);
                host.checkpointOwnership().require(pair.record.machineLength+2*pair.record.nativeLength+4L*1024*1024);
                target=branches.createPair(pair,identity,control);
            }
            nativeSave=pair.nativeSave;
            machine=pair.machineState;
        }
        control.checkCancellation();
        // Persist PREPARED before disturbing the live core, never commit
        // selection before real restoration and native readback.
        boolean selectorAttempted=false;
        try {
            if(action==CoherentAction.HISTORICAL || action==CoherentAction.OPEN_EXISTING_BRANCH) {
                selectorAttempted=true;
                pending=timelines.prepareBranch(identity,branches,target);
            } else if(action==CoherentAction.RETURN_CANONICAL) {
                selectorAttempted=true;
                pending=timelines.prepareCanonical(identity,canonical);
            }
            control.checkCancellation();
            if(!host.reopenCoherentTimeline(target,nativeSave,machine))
                throw new IOException("Native checkpoint restore or timeline reopen failed");
            control.checkCancellation();
            if(pending!=null && !timelines.commit(pending).committed)
                throw new IOException("Timeline publication did not commit");
            // Keep the last verified receipt, but issue a new paused receipt
            // before exposing a newly restored live session.
            publish(session,SessionReceiptStore.State.PAUSED);
            if(pair!=null) {
                try {host.checkpointOwnership().require(64*1024);host.checkpointStore().recordReplay(pair.record);}
                catch(IOException | RuntimeException ignored) { /* Replay receipt is optional evidence. */ }
            }
            synchronized(this) {
                session.captureSessionId=java.util.UUID.randomUUID().toString();
                session.lastCheckpointFrame=session.lastAutoAttemptFrame=0;
                session.branchId=target==null?null:target.id;
                session.transitionTo(Phase.PAUSED);
                session.stopResult=null;
            }
            return new RestoreResult(RestoreDisposition.RESTORED_PAUSED,session.branchId,null);
        } catch(IOException | RuntimeException | OutOfMemoryError failure) {
            // A failed unserialize may already have mutated core memory.
            // Retire without flushing, then cold-reopen latest canonical bytes.
            // Explicit recovery preserves any ambiguous selector evidence.
            try { host.discardCoherentCore(); } catch(RuntimeException | OutOfMemoryError ignored) {
                markRecovery(session,true);
                return coherentFailed("Failed core retirement; fresh process required");
            }
            try {
                // Prove ownership before passing any battery bytes to a native host.
                // A later selector rejection cannot undo a native load/restore.
                GameSaveStore.Recovery latest=selectorAttempted
                        ? timelines.inspectCanonicalRecovery(identity,canonical)
                        : timelines.verifiedCanonical(identity,canonical);
                if(latest.status!=GameSaveStore.Status.AVAILABLE ||
                        !host.reopenCoherentTimeline(null,latest.bytes,null))
                    throw new IOException("Verified canonical fallback unavailable");
                if(selectorAttempted) {
                    if(!timelines.recoverCanonical(identity,canonical).committed)
                        throw new IOException("Canonical recovery selection unresolved");
                } else timelines.verifiedCanonical(identity,canonical);
                publish(session,SessionReceiptStore.State.PAUSED);
                synchronized(this) {
                    session.captureSessionId=java.util.UUID.randomUUID().toString();
                    session.lastCheckpointFrame=session.lastAutoAttemptFrame=0;
                    session.branchId=null;
                    session.transitionTo(Phase.PAUSED);
                    session.stopResult=null;
                }
                return new RestoreResult(RestoreDisposition.CANONICAL_FALLBACK_PAUSED,null,
                        "Restore refused; latest verified canonical native progress reopened");
            } catch(IOException | RuntimeException | OutOfMemoryError fallback) {
                try { host.discardCoherentCore(); } catch(RuntimeException | OutOfMemoryError ignored) { }
                markRecovery(session,true);
                return coherentFailed("Restore unresolved; all histories preserved, explicit recovery required");
            }
        }
    }

    private static CheckpointStore.Identity coherentIdentity(Host host,Session session) throws IOException {
        CheckpointStore.Identity identity=host.checkpointIdentity();
        if(identity==null || session.console!=Console.DS || !"ds".equals(identity.console) ||
                !session.gameId.equals(identity.romSha256) || host.checkpointStore()==null ||
                host.activeTimelineStore()==null || host.historicalBranchStore()==null ||
                host.canonicalGameSaveStore()==null)
            throw new IOException("Coherent checkpoint host identity unavailable");
        return identity;
    }

    private static RestoreResult coherentFailed(String detail) {
        return new RestoreResult(RestoreDisposition.FAILED,null,detail);
    }

    /** Internal restore entry point. It deliberately has no Activity or public UI binding. */
    RestoreResult restoreHistoricalCheckpoint(HostToken token, String checkpointId) {
        transitions.lock();
        try {
            HostEntry entry = currentHost(token);
            Session session = sessionFor(token);
            if(entry!=null && entry.host.coherentCheckpointHost())
                return coherentFailed("Use the generation-bound coherent restore path");
            if (entry == null || session == null || !entry.initialized)
                return new RestoreResult(RestoreDisposition.FAILED, null, "No current loaded session");
            synchronized (this) {
                if (session.phase != Phase.PAUSED || exclusiveConsole != null || session.branchId != null)
                    return new RestoreResult(RestoreDisposition.FAILED, null,
                            "Historical restore requires an exclusive paused canonical session");
                session.transitionTo(Phase.QUIESCING);
                exclusiveConsole = token.console;
            }

            boolean saved;
            try { saved = entry.host.stopAndSave(); }
            catch (RuntimeException failure) { saved = false; }
            if (!saved) {
                markRecovery(session, true);
                return new RestoreResult(RestoreDisposition.FAILED, null,
                        "Canonical save could not be durably quiesced");
            }
            try { publish(session, SessionReceiptStore.State.PAUSED); }
            catch (IOException failure) {
                markRecovery(session, true);
                return new RestoreResult(RestoreDisposition.FAILED, null,
                        "Paused session receipt could not be made durable");
            }
            synchronized (this) { session.transitionTo(Phase.PAUSED); }

            HistoricalBranchStore branches;
            CheckpointStore checkpoints;
            CheckpointStore.Identity identity;
            ActiveTimelineStore timelines;
            try {
                branches = entry.host.historicalBranchStore();
                checkpoints = entry.host.checkpointStore();
                identity = entry.host.checkpointIdentity();
                timelines = entry.host.activeTimelineStore();
            } catch (RuntimeException unavailable) {
                synchronized (this) { if (exclusiveConsole == token.console) exclusiveConsole = null; }
                return new RestoreResult(RestoreDisposition.FAILED, null,
                        "Pinned branch storage or identity is unavailable");
            }
            String expectedConsole = session.storageConsole.storageName();
            if (branches == null || checkpoints == null || timelines == null || identity == null ||
                    !expectedConsole.equals(identity.console) || !session.gameId.equals(identity.romSha256)) {
                synchronized (this) { if (exclusiveConsole == token.console) exclusiveConsole = null; }
                return new RestoreResult(RestoreDisposition.FAILED, null,
                        "Checkpoint identity does not match the owned game session");
            }

            HistoricalBranchStore.Branch branch;
            try { branch = branches.create(checkpoints, checkpointId, identity); }
            catch (IOException | RuntimeException failure) {
                synchronized (this) { if (exclusiveConsole == token.console) exclusiveConsole = null; }
                return new RestoreResult(RestoreDisposition.FAILED, null,
                        failure.getMessage() == null ? "Historical branch creation failed" : failure.getMessage());
            }

            ActiveTimelineStore.PendingSelection pending;
            try { pending = timelines.prepareBranch(identity, branches, branch); }
            catch (IOException | RuntimeException failure) {
                timelines.markAmbiguous(identity);
                markRecovery(session, true);
                return new RestoreResult(RestoreDisposition.FAILED, branch.id,
                        failure.getMessage() == null ? "Branch selection could not be prepared safely" : failure.getMessage());
            }

            RestoreDisposition disposition;
            try { disposition = entry.host.restoreHistoricalBranch(branch); }
            catch (RuntimeException failure) { disposition = RestoreDisposition.FAILED; }
            if (disposition == RestoreDisposition.RESTORED_PAUSED) {
                try { timelines.commit(pending); }
                catch (IOException | RuntimeException failure) {
                    timelines.markAmbiguous(identity);
                    markRecovery(session, true);
                    return new RestoreResult(RestoreDisposition.FAILED, branch.id,
                            "Branch core restore completed, but durable selection is unresolved; both histories remain preserved");
                }
                synchronized (this) {
                    session.branchId = branch.id;
                    session.transitionTo(Phase.PAUSED);
                    if (exclusiveConsole == token.console) exclusiveConsole = null;
                }
                return new RestoreResult(disposition, branch.id, null);
            }

            timelines.markAmbiguous(identity);
            markRecovery(session, true);
            return new RestoreResult(RestoreDisposition.FAILED, branch.id,
                    "Historical restore failed; core was retired and canonical plus branch histories remain preserved for explicit recovery");
        } finally {
            transitions.unlock();
        }
    }

    private boolean stopAndPublishPaused(HostEntry entry, Session session) {
        synchronized (this) {
            if (session.finalizationResult!=null) return true;
            session.pauseUnresolved = false;
            session.transitionTo(Phase.QUIESCING);
            exclusiveConsole = session.console;
        }
        StopResult stopped = stopSession(entry, session);
        if (stopped == null || !stopped.permitsRetirement() ||
                (stopped.outcome != null &&
                        stopped.outcome != VirtualSdGenerationStore.Outcome.COMMITTED)) {
            markPauseFailure(session);
            return false;
        }
        try { publish(session, SessionReceiptStore.State.PAUSED); }
        catch (IOException failure) { markPauseFailure(session); return false; }
        synchronized (this) {
            session.transitionTo(Phase.PAUSED);
        }
        maybeCreateAutoCheckpoint(entry, session,"switch");
        synchronized (this) { if (exclusiveConsole == session.console) exclusiveConsole = null; }
        return true;
    }

    private StopResult stopSession(HostEntry entry, Session session) {
        return stopSession(entry,session,false);
    }

    private StopResult stopSession(HostEntry entry, Session session, boolean explicitRetry) {
        synchronized (this) {
            if (session.stopResult != null &&
                    (session.stopResult.terminal || session.finalizationResult!=null)) return session.stopResult;
        }
        StopResult result;
        try { result = entry.host.stopAndSaveResult(explicitRetry); }
        catch (RuntimeException failure) {
            result = StopResult.legacy(false);
        }
        if (result == null)
            result = new StopResult(VirtualSdGenerationStore.Outcome.RECOVERY_REQUIRED, false, true);
        synchronized (this) {
            session.stopResult = result;
            if (result.warning == StopWarning.SAVE_PUBLICATION_UNCERTAIN) {
                session.manualReadRetry = false;
                session.savePublicationUncertain = true;
            } else if (result.warning == StopWarning.SAVE_READ_UNAVAILABLE) session.manualReadRetry = true;
            else if (result.permitsRetirement()) {
                session.manualReadRetry = false;
                session.savePublicationUncertain = false;
            }
        }
        return result;
    }

    /** Exactly one terminal storage result per owned game, independent of pause cycles. */
    private boolean finalizeBeforeUnload(HostEntry entry, Session session) {
        StopResult result = session.finalizationResult;
        if (result == null || (!result.terminal &&
                result.outcome==VirtualSdGenerationStore.Outcome.RECOVERY_REQUIRED)) {
            try { result = entry.host.finalizeStorageBeforeUnload(); }
            catch (RuntimeException failure) {
                result = new StopResult(VirtualSdGenerationStore.Outcome.RECOVERY_REQUIRED, false, true);
            }
            if (result == null)
                result = new StopResult(VirtualSdGenerationStore.Outcome.RECOVERY_REQUIRED, false, true);
            session.finalizationResult = result;
        }
        // The caller knows whether this transition owns the active slot.
        return result.quiesced && (result.outcome == null ||
                result.outcome == VirtualSdGenerationStore.Outcome.COMMITTED ||
                result.outcome == VirtualSdGenerationStore.Outcome.UNCHANGED);
    }

    private void maybeCreateAutoCheckpoint(HostEntry entry, Session session,String reason) {
        if(entry.host.coherentCheckpointHost()) {
            Host host=entry.host;
            if(!host.coherentAutoEnabled() || session.branchId!=null || !host.coherentCheckpointAvailable())return;
            long frame=host.checkpointFrame();
            // Safe events coalesce with already captured or attempted boundaries.
            // A new execution epoch is established on every successful restore.
            if(frame<=0 || frame<=session.lastCheckpointFrame || frame<=session.lastAutoAttemptFrame ||
                    (frame-Math.max(session.lastCheckpointFrame,session.lastAutoAttemptFrame)<60 &&
                            !host.checkpointNativeProgressChanged()))return;
            session.lastAutoAttemptFrame=frame;
            long start=System.nanoTime();
            CheckpointStore.Record record=null;
            String failure=null;
            try {
                record=createCoherentCheckpoint(entry,session,VirtualSdGenerationStore.NO_CANCELLATION,CheckpointStore.Kind.AUTO);
                session.lastCheckpointFrame=record.captureFrame;
            }catch(IOException | RuntimeException | OutOfMemoryError e) {
                failure=e.getMessage()==null?e.getClass().getSimpleName():e.getMessage();
            }
            try {host.automaticCheckpointResult(reason,record,failure,(System.nanoTime()-start)/1000000);}
            catch(RuntimeException ignored){}
            return;
        }
        synchronized (this) { if (session.branchId != null) return; }
        try { createCheckpoint(entry, session, CheckpointStore.Kind.AUTO); }
        catch (IOException | RuntimeException failure) {
            try { entry.host.checkpointFailed(failure.getMessage()); }
            catch (RuntimeException ignored) { }
        }
    }

    private CheckpointStore.Record createCheckpoint(HostEntry entry, Session session,
                                                     CheckpointStore.Kind kind) throws IOException {
        CheckpointStore.Identity identity;
        CheckpointStore store;
        CheckpointStore.Capture capture;
        try {
            identity = entry.host.checkpointIdentity();
            store = entry.host.checkpointStore();
        } catch (RuntimeException failure) {
            throw new IOException("Checkpoint host identity or storage is unavailable", failure);
        }
        if (identity == null || store == null)
            throw new IOException("Checkpoint storage identity is unavailable");
        String expectedConsole = session.storageConsole.storageName();
        if (!expectedConsole.equals(identity.console) || !session.gameId.equals(identity.romSha256))
            throw new IOException("Checkpoint identity does not match the owned game session");
        try { capture = entry.host.captureCheckpoint(); }
        catch (RuntimeException failure) { throw new IOException("Checkpoint serializer capture failed", failure); }
        return store.create(identity, capture, kind, session.runToken);
    }

    private boolean publish(Session session, SessionReceiptStore.State state) throws IOException {
        return publish(session, state, null);
    }

    private boolean publish(Session session, SessionReceiptStore.State state,
                            SessionReceiptStore.PublishAttempt attempt) throws IOException {
        SessionReceiptStore store;
        synchronized (this) { store = receipts; }
        if (store == null) throw new IOException("Session receipt storage unavailable");
        long start=System.nanoTime();
        store.publish(session.storageConsole, session.gameId, state, attempt);
        HostEntry entry;
        synchronized (this) {
            session.pausedReceiptUnresolved = false;
            entry = hosts.get(session.console);
        }
        if(entry!=null)entry.host.checkpointProfile("receipt-"+state,microsSince(start));
        return true;
    }

    private void markRecovery(Session session, boolean exclusive) {
        synchronized (this) {
            session.pauseUnresolved = false;
            session.transitionTo(Phase.RECOVERY_REQUIRED);
            if (exclusive) exclusiveConsole = session.console;
        }
    }

    private HostEntry currentHost(HostToken token) {
        synchronized (this) {
            if (token == null) return null;
            HostEntry entry = hosts.get(token.console);
            return entry != null && entry.token.value == token.value && !entry.retired ? entry : null;
        }
    }

    private Session sessionFor(HostToken token) {
        synchronized (this) {
            if (token == null) return null;
            HostEntry entry = hosts.get(token.console);
            return entry != null && entry.token.value == token.value && !entry.retired
                    ? sessions.get(token.console) : null;
        }
    }

    private static SessionReceiptStore.Console toReceiptConsole(Console console) {
        return console == Console.GBA ? SessionReceiptStore.Console.GBA : SessionReceiptStore.Console.DS;
    }
}
