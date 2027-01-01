package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.*;

public final class EmulatorSessionOwnerTest {
    private static final String GAME_A = repeat('a');
    private static final String GAME_B = repeat('b');

    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    @Test public void rejectedPromotionDoesNotReleaseRunningConsoleOrItsCallbacks() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost gba = new FakeHost();
        FakeHost ds = new FakeHost();
        var gbaToken = attach(owner, root, EmulatorSessionOwner.Console.GBA, gba);
        var dsToken = attach(owner, root, EmulatorSessionOwner.Console.DS, ds);
        assertTrue(owner.initialize(gbaToken));
        assertTrue(owner.initialize(dsToken));
        assertTrue(open(owner, gbaToken, GAME_A).opened);
        assertTrue(open(owner, dsToken, GAME_B).opened);
        assertTrue(owner.resume(gbaToken));
        long run = gba.lastRunToken;
        assertTrue(owner.isCurrentRun(gbaToken, run));
        int starts = gba.starts.get(), stops = gba.stops.get(), saves = gba.successfulSaves.get();
        try {
            owner.proposeNativeSavePromotion(gbaToken);
            fail("a running game must refuse promotion");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("exclusive paused historical branch"));
        }
        assertTrue("rejected promotion must not revoke the current run", owner.isCurrentRun(gbaToken, run));
        assertEquals(starts, gba.starts.get());
        assertEquals(stops, gba.stops.get());
        assertEquals(saves, gba.successfulSaves.get());
        assertEquals(0, gba.unloads.get());
        assertFalse("a second console cannot acquire the incumbent's slot", owner.resume(dsToken));
        assertEquals(0, ds.starts.get());
        assertTrue(owner.pause(gbaToken));
        assertTrue(owner.resume(dsToken));
        assertTrue(owner.closeHost(dsToken));
        assertTrue(owner.closeHost(gbaToken));
    }

    @Test public void stalePromotionTokenDoesNotReleaseSuccessorConsole() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost oldHost = new FakeHost();
        var oldToken = attach(owner, root, EmulatorSessionOwner.Console.GBA, oldHost);
        assertTrue(owner.initialize(oldToken));
        assertTrue(open(owner, oldToken, GAME_A).opened);
        assertTrue(owner.closeHost(oldToken));
        FakeHost successor = new FakeHost();
        var token = attach(owner, root, EmulatorSessionOwner.Console.GBA, successor);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_B).opened);
        assertTrue(owner.resume(token));
        long run = successor.lastRunToken;
        assertTrue(owner.isCurrentRun(token, run));
        try {
            owner.proposeNativeSavePromotion(oldToken);
            fail("a retired token must refuse promotion");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("live owned game session"));
        }
        assertTrue("stale promotion must not revoke the successor", owner.isCurrentRun(token, run));
        assertEquals(0, successor.stops.get());
        assertEquals(0, successor.unloads.get());
        assertTrue(owner.closeHost(token));
    }

    @Test public void sharedGameBoyHostKeepsPerConsoleReceiptsAndChecksBeforeRetiring() throws Exception {
        SessionReceiptStore receipts = new SessionReceiptStore(temporary.newFolder().toPath());
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        var token = owner.attach(EmulatorSessionOwner.Console.GBA, host, receipts);
        assertTrue(owner.initialize(token));
        AtomicInteger loads = new AtomicInteger();
        var loader = new EmulatorSessionOwner.GameLoader() {
            @Override public String loadAndRestore() { loads.incrementAndGet(); return null; }
            @Override public void discardFailedLoad() { fail("no core reached the failure path"); }
        };
        assertTrue(owner.open(token, SessionReceiptStore.Console.GB, GAME_A, loader).opened);
        assertTrue(owner.resume(token));
        assertFalse(owner.open(token, SessionReceiptStore.Console.DS, GAME_B, loader).opened);
        assertEquals(0, host.stops.get());
        assertEquals(1, loads.get());
        assertEquals(SessionReceiptStore.State.RUNNING, receipts.read(SessionReceiptStore.Console.GB, GAME_A).state);
        assertEquals(SessionReceiptStore.State.UNKNOWN, receipts.read(SessionReceiptStore.Console.GBA, GAME_A).state);
        assertTrue(owner.open(token, SessionReceiptStore.Console.GBC, GAME_B, loader).opened);
        assertEquals(SessionReceiptStore.State.CLOSED, receipts.read(SessionReceiptStore.Console.GB, GAME_A).state);
        assertTrue(owner.resume(token));
        assertEquals(SessionReceiptStore.State.RUNNING, receipts.read(SessionReceiptStore.Console.GBC, GAME_B).state);
        assertEquals(SessionReceiptStore.State.UNKNOWN, receipts.read(SessionReceiptStore.Console.GB, GAME_B).state);
        assertTrue(owner.closeHost(token));
    }

    @Test public void dsVirtualSdCommitsOnlyAtRetirementNotAtPauseOrResume() throws Exception {
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        TerminalHost host = new TerminalHost();
        EmulatorSessionOwner.HostToken token = attach(owner, temporary.newFolder().toPath(),
                EmulatorSessionOwner.Console.DS, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        assertTrue(owner.resume(token));
        assertTrue(owner.pause(token));
        assertTrue(owner.resume(token));
        assertTrue(owner.pause(token));
        assertEquals("background and pause cannot silently publish virtual SD", 0, host.finalizations.get());
        assertEquals(0, host.unloads.get());

        assertTrue(open(owner, token, GAME_B).opened);
        assertEquals(1, host.finalizations.get());
        assertEquals(1, host.unloads.get());
        assertTrue(host.events.indexOf("stop-save") < host.events.indexOf("finalize-sd"));
        assertTrue(host.events.indexOf("finalize-sd") < host.events.indexOf("unload"));
        assertEquals(SessionReceiptStore.State.CLOSED,
                owner.readReceipt(EmulatorSessionOwner.Console.DS, GAME_A).state);
        assertTrue(owner.closeHost(token));
        assertEquals(2, host.finalizations.get());
    }

    @Test public void verifiedUnchangedRetiresOnceWithoutSavePublicationOrDoubleClose() throws Exception {
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        TerminalHost host = new TerminalHost();
        host.outcome = VirtualSdGenerationStore.Outcome.UNCHANGED;
        EmulatorSessionOwner.HostToken token = attach(owner, temporary.newFolder().toPath(),
                EmulatorSessionOwner.Console.DS, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        assertTrue(owner.resume(token));
        assertTrue(owner.pause(token));
        assertEquals(0, host.finalizations.get());
        assertTrue(open(owner, token, GAME_B).opened);
        assertEquals(1, host.finalizations.get());
        assertEquals(1, host.unloads.get());
        assertTrue(host.events.indexOf("finalize-sd") < host.events.indexOf("unload"));
        assertEquals(SessionReceiptStore.State.CLOSED,
                owner.readReceipt(EmulatorSessionOwner.Console.DS, GAME_A).state);
        assertTrue(owner.closeHost(token));
        assertEquals(2, host.finalizations.get());
        assertFalse(owner.closeHost(token)); // Retired token cannot close twice.
        assertEquals(2, host.finalizations.get());
    }

    @Test public void rejectedVirtualSdWriteBlocksUnloadSwitchResumeAndDoubleCommit() throws Exception {
        for (VirtualSdGenerationStore.Outcome disposition : new VirtualSdGenerationStore.Outcome[]{
                VirtualSdGenerationStore.Outcome.NOT_COMMITTED,
                VirtualSdGenerationStore.Outcome.RECOVERY_REQUIRED}) {
            EmulatorSessionOwner owner = new EmulatorSessionOwner();
            TerminalHost host = new TerminalHost();
            host.outcome = disposition;
            EmulatorSessionOwner.HostToken token = attach(owner, temporary.newFolder().toPath(),
                    EmulatorSessionOwner.Console.DS, host);
            assertTrue(owner.initialize(token));
            assertTrue(open(owner, token, GAME_A).opened);
            assertTrue(owner.resume(token));
            assertFalse(open(owner, token, GAME_B).opened);
            assertFalse(owner.resume(token));
            assertFalse(owner.closeHost(token));
            assertFalse(owner.closeHost(token));
            assertEquals("no duplicate DLDI close or generation publication", 1, host.finalizations.get());
            assertEquals(0, host.unloads.get());
            assertEquals(SessionReceiptStore.State.PAUSED,
                    owner.readReceipt(EmulatorSessionOwner.Console.DS, GAME_A).state);
            assertEquals(SessionReceiptStore.State.UNKNOWN,
                    owner.readReceipt(EmulatorSessionOwner.Console.DS, GAME_B).state);
        }
    }

    @Test public void deferredFinalizationNeverResumesOrUnloadsAndCanRetry() throws Exception {
        EmulatorSessionOwner owner=new EmulatorSessionOwner();
        TerminalHost host=new TerminalHost();
        host.outcome=VirtualSdGenerationStore.Outcome.RECOVERY_REQUIRED;
        host.retryable=true;
        var token=attach(owner,temporary.newFolder().toPath(),EmulatorSessionOwner.Console.DS,host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner,token,GAME_A).opened);
        assertTrue(owner.resume(token));
        assertFalse(owner.closeHost(token));
        int stops=host.stops.get();
        assertTrue(owner.pause(token));
        assertFalse(owner.resume(token));
        assertEquals(0,host.unloads.get());
        assertEquals(1,host.finalizations.get());
        assertFalse(owner.closeHost(token));
        assertEquals(stops,host.stops.get());
        assertEquals(2,host.finalizations.get());
        assertEquals(0,host.unloads.get());
        host.retryable=false;
        host.outcome=VirtualSdGenerationStore.Outcome.COMMITTED;
        assertTrue(owner.closeHost(token));
        assertEquals(3,host.finalizations.get());
        assertEquals(1,host.unloads.get());
        assertEquals(stops,host.stops.get());
    }

    @Test public void committedButUnresolvedCleanupCannotUnloadOrClaimRetirement() throws Exception {
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        TerminalHost host = new TerminalHost();
        host.cleanupResolved = false;
        EmulatorSessionOwner.HostToken token = attach(owner, temporary.newFolder().toPath(),
                EmulatorSessionOwner.Console.DS, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        assertTrue(owner.resume(token));
        assertFalse(owner.closeHost(token));
        assertFalse(open(owner, token, GAME_B).opened);
        assertEquals(1, host.finalizations.get());
        assertEquals(0, host.unloads.get());
    }

    @Test public void initializationAndRepeatedLifecycleCallsAreIdempotent() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        EmulatorSessionOwner.HostToken token = attach(owner, root, EmulatorSessionOwner.Console.GBA, host);
        assertTrue(owner.initialize(token));
        assertTrue(owner.initialize(token));
        assertEquals(1, host.initializations.get());
        assertTrue(open(owner, token, GAME_A).opened);

        assertTrue(owner.resume(token));
        long firstRun = host.lastRunToken;
        assertTrue(owner.resume(token));
        assertEquals(1, host.starts.get());
        assertTrue(owner.isCurrentRun(token, firstRun));
        assertTrue(owner.pause(token));
        assertTrue(owner.pause(token));
        EmulatorSessionOwner.StopResult legacyStop = owner.lastStopResult(token);
        assertNotNull(legacyStop);
        assertTrue(legacyStop.quiesced);
        assertNull("legacy stop booleans do not prove a durable generation commit", legacyStop.outcome);
        assertEquals(1, host.stops.get());
        assertTrue(owner.resume(token));
        assertEquals(2, host.starts.get());
        assertFalse(owner.isCurrentRun(token, firstRun));
        assertFalse(owner.noteSaveFailure(token, firstRun));
        assertTrue(owner.isCurrentRun(token, host.lastRunToken));
    }

    @Test public void serializedConcurrentResumeAndPauseCannotDuplicateWorkers() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        host.startEntered = new CountDownLatch(1);
        host.allowStart = new CountDownLatch(1);
        host.stopEntered = new CountDownLatch(1);
        host.allowStop = new CountDownLatch(1);
        EmulatorSessionOwner.HostToken token = attach(owner, root, EmulatorSessionOwner.Console.DS, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);

        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Boolean>> resumes = new java.util.ArrayList<>();
            for (int i = 0; i < 16; i++) resumes.add(pool.submit(() -> owner.resume(token)));
            assertTrue(host.startEntered.await(2, TimeUnit.SECONDS));
            host.allowStart.countDown();
            for (Future<Boolean> future : resumes) assertTrue(future.get(2, TimeUnit.SECONDS));
            assertEquals(1, host.starts.get());
            assertEquals(1, host.activeWorkers.get());

            List<Future<Boolean>> pauses = new java.util.ArrayList<>();
            for (int i = 0; i < 16; i++) pauses.add(pool.submit(() -> owner.pause(token)));
            assertTrue(host.stopEntered.await(2, TimeUnit.SECONDS));
            host.allowStop.countDown();
            for (Future<Boolean> future : pauses) assertTrue(future.get(2, TimeUnit.SECONDS));
            assertEquals(1, host.stops.get());
            assertEquals(0, host.activeWorkers.get());
        } finally {
            host.allowStart.countDown();
            host.allowStop.countDown();
            pool.shutdownNow();
        }
    }

    @Test public void timeoutOrSaveFailureBlocksResumeSwitchAndUnloadUntilRetry() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost gba = new FakeHost();
        EmulatorSessionOwner.HostToken gbaToken = attach(owner, root, EmulatorSessionOwner.Console.GBA, gba);
        FakeHost ds = new FakeHost();
        EmulatorSessionOwner.HostToken dsToken = attach(owner, root, EmulatorSessionOwner.Console.DS, ds);
        assertTrue(owner.initialize(gbaToken));
        assertTrue(owner.initialize(dsToken));
        assertTrue(open(owner, gbaToken, GAME_A).opened);
        assertTrue(owner.resume(gbaToken));
        gba.stopResult = false; // Represents a join timeout or native-save write error.

        assertFalse(owner.pause(gbaToken));
        assertEquals(0, gba.successfulSaves.get());
        assertFalse(owner.resume(gbaToken));
        assertFalse(open(owner, gbaToken, GAME_B).opened);
        assertFalse(open(owner, dsToken, GAME_B).opened);
        assertEquals(0, gba.unloads.get());
        assertEquals(0, ds.starts.get());

        gba.stopResult = true;
        assertTrue(owner.pause(gbaToken));
        assertTrue(open(owner, gbaToken, GAME_B).opened);
        assertEquals(1, gba.unloads.get());
    }

    @Test public void gbaRemainsPausedUnderDsAndReturnsOnlyAfterDsPause() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost gba = new FakeHost();
        EmulatorSessionOwner.HostToken gbaToken = attach(owner, root, EmulatorSessionOwner.Console.GBA, gba);
        FakeHost ds = new FakeHost();
        EmulatorSessionOwner.HostToken dsToken = attach(owner, root, EmulatorSessionOwner.Console.DS, ds);
        assertTrue(owner.initialize(gbaToken));
        assertTrue(owner.initialize(dsToken));
        assertTrue(open(owner, gbaToken, GAME_A).opened);
        assertTrue(owner.resume(gbaToken));
        assertTrue(owner.pause(gbaToken));
        assertTrue(owner.hasLoadedGame(gbaToken));
        assertTrue(open(owner, dsToken, GAME_B).opened);
        assertTrue(owner.resume(dsToken));
        assertTrue(owner.isCurrentRun(dsToken, ds.lastRunToken));
        assertFalse(owner.isCurrentRun(gbaToken, gba.lastRunToken));
        assertFalse(owner.resume(gbaToken));

        assertTrue(owner.pause(dsToken));
        assertTrue(owner.resume(gbaToken));
        assertTrue(owner.isCurrentRun(gbaToken, gba.lastRunToken));
        assertFalse(owner.isCurrentRun(dsToken, ds.lastRunToken));
        assertTrue(owner.pause(gbaToken));
        assertTrue(owner.resume(dsToken));

        // Closing a parked GBA host must not revoke DS ownership or kill its callbacks.
        assertTrue(owner.pause(dsToken));
        assertTrue(owner.resume(dsToken));
        assertTrue(owner.closeHost(gbaToken));
        assertTrue(owner.isCurrentRun(dsToken, ds.lastRunToken));
        assertTrue(owner.pause(dsToken));
        assertTrue(owner.resume(dsToken));
        assertTrue(owner.pause(dsToken));
        assertTrue(owner.resume(dsToken));
        assertTrue(owner.isCurrentRun(dsToken, ds.lastRunToken));
    }

    @Test public void multipleDsRomReloadsAndGbaReturnNeverDuplicateOwnedWorkers() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost gba = new FakeHost();
        FakeHost ds = new FakeHost();
        EmulatorSessionOwner.HostToken gbaToken = attach(owner, root, EmulatorSessionOwner.Console.GBA, gba);
        EmulatorSessionOwner.HostToken dsToken = attach(owner, root, EmulatorSessionOwner.Console.DS, ds);
        assertTrue(owner.initialize(gbaToken));
        assertTrue(owner.initialize(dsToken));

        assertTrue(open(owner, gbaToken, GAME_A).opened);
        assertTrue(owner.resume(gbaToken));
        assertTrue(owner.pause(gbaToken));
        assertTrue(open(owner, dsToken, GAME_A).opened);
        assertTrue(owner.resume(dsToken));
        long firstDsRun = ds.lastRunToken;

        assertTrue(open(owner, dsToken, GAME_B).opened);
        assertEquals(1, ds.unloads.get());
        assertEquals(SessionReceiptStore.State.CLOSED,
                owner.readReceipt(EmulatorSessionOwner.Console.DS, GAME_A).state);
        assertFalse(owner.isCurrentRun(dsToken, firstDsRun));
        assertTrue(owner.resume(dsToken));
        assertTrue(owner.pause(dsToken));
        assertTrue(owner.resume(gbaToken));
        assertFalse(owner.resume(dsToken));
        assertEquals(0, ds.activeWorkers.get());
        assertEquals(1, gba.activeWorkers.get());
        assertTrue(owner.pause(gbaToken));

        assertTrue(open(owner, dsToken, GAME_A).opened);
        assertEquals(2, ds.unloads.get());
        assertEquals(SessionReceiptStore.State.CLOSED,
                owner.readReceipt(EmulatorSessionOwner.Console.DS, GAME_B).state);
        assertTrue(owner.resume(dsToken));
        assertEquals(1, ds.activeWorkers.get());
        assertEquals(0, gba.activeWorkers.get());
        assertEquals(3, ds.starts.get());
        assertEquals(2, gba.starts.get());
        assertEquals(1, ds.initializations.get());
        assertEquals(1, gba.initializations.get());
        assertTrue(ds.successfulSaves.get() >= 2);
        assertTrue(owner.isCurrentRun(dsToken, ds.lastRunToken));
        assertEquals(SessionReceiptStore.State.RUNNING,
                owner.readReceipt(EmulatorSessionOwner.Console.DS, GAME_A).state);
    }

    @Test public void switchIsOrderedAndOldReceiptClosesBeforeNewSessionReceipt() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        EmulatorSessionOwner.HostToken token = attach(owner, root, EmulatorSessionOwner.Console.GBA, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        assertTrue(owner.resume(token));
        EmulatorSessionOwner.OpenResult switched = owner.open(token, GAME_B, new EmulatorSessionOwner.GameLoader() {
            @Override public String loadAndRestore() { host.events.add("load-new"); return null; }
            @Override public void discardFailedLoad() { host.events.add("discard"); }
        });
        assertTrue(switched.error, switched.opened);
        assertFalse(owner.isCurrentRun(token, host.lastRunToken));
        assertTrue(host.events.indexOf("stop-save") < host.events.indexOf("unload"));
        assertTrue(host.events.indexOf("unload") < host.events.indexOf("load-new"));
        assertEquals(SessionReceiptStore.State.CLOSED,
                owner.readReceipt(EmulatorSessionOwner.Console.GBA, GAME_A).state);
        assertEquals(SessionReceiptStore.State.PAUSED,
                owner.readReceipt(EmulatorSessionOwner.Console.GBA, GAME_B).state);
    }

    @Test public void staleRunAndHostTokensCannotMutateReattachedActivity() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost first = new FakeHost();
        EmulatorSessionOwner.HostToken oldToken = attach(owner, root, EmulatorSessionOwner.Console.DS, first);
        assertTrue(owner.initialize(oldToken));
        assertTrue(open(owner, oldToken, GAME_A).opened);
        assertTrue(owner.resume(oldToken));
        long oldRun = first.lastRunToken;
        assertTrue(owner.pause(oldToken));
        assertTrue(owner.resume(oldToken));
        long newRun = first.lastRunToken;
        assertFalse(owner.isCurrentRun(oldToken, oldRun));
        assertTrue(owner.isCurrentRun(oldToken, newRun));
        assertTrue(owner.closeHost(oldToken));

        FakeHost second = new FakeHost();
        EmulatorSessionOwner.HostToken newToken = attach(owner, root, EmulatorSessionOwner.Console.DS, second);
        assertTrue(owner.initialize(newToken));
        assertFalse(owner.pause(oldToken));
        assertFalse(owner.isCurrentRun(oldToken, newRun));
        assertTrue(open(owner, newToken, GAME_A).opened);
        assertTrue(owner.resume(newToken));
        assertTrue(owner.isCurrentRun(newToken, second.lastRunToken));
    }

    @Test public void failedPauseOffersRetryWithoutResumingOrTransferringTheRequest() throws Exception {
        for (var console : EmulatorSessionOwner.Console.values()) {
            EmulatorSessionOwner owner = new EmulatorSessionOwner();
            FakeHost host = new FakeHost();
            Path root = temporary.newFolder().toPath();
            var token = attach(owner, root, console, host);
            assertTrue(owner.initialize(token));
            assertTrue(open(owner, token, GAME_A).opened);
            assertTrue(owner.resume(token));
            assertFalse(owner.needsPauseRetry(token));
            host.stopResult = false;
            for (int tap = 0; tap < 2; ++tap) {
                assertFalse(owner.pause(token));
                assertTrue(owner.needsPauseRetry(token));
                assertFalse(owner.resume(token));
                assertEquals(1, host.starts.get());
                assertEquals(SessionReceiptStore.State.RUNNING, owner.readReceipt(console, GAME_A).state);
            }
            assertFalse(open(owner, token, GAME_B).opened);
            assertTrue(owner.needsPauseRetry(token));
            assertEquals(0, host.unloads.get());
            host.stopResult = true;
            assertTrue(owner.pause(token));
            assertFalse(owner.needsPauseRetry(token));
            assertEquals(SessionReceiptStore.State.PAUSED, owner.readReceipt(console, GAME_A).state);
            assertEquals(1, host.starts.get());
            assertTrue(owner.resume(token));
            assertEquals(2, host.starts.get());
            host.stopResult = false;
            assertFalse(owner.pause(token));
            host.stopResult = true;
            assertTrue(owner.closeHost(token));
            var replacement = attach(owner, root, console, new FakeHost());
            assertFalse(owner.needsPauseRetry(token));
            assertFalse(owner.needsPauseRetry(replacement));
        }
    }

    @Test public void receiptFailureBlocksStartAndUnresolvedPauseUntilPublicationRetry() throws Exception {
        Path root = temporary.newFolder().toPath();
        AtomicReference<SessionReceiptStore.Failpoint> fail = new AtomicReference<>();
        SessionReceiptStore store = new SessionReceiptStore(root, point -> {
            if (fail.compareAndSet(point, null)) throw new IOException("injected " + point);
        });
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        EmulatorSessionOwner.HostToken token = owner.attach(EmulatorSessionOwner.Console.GBA, host, store);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);

        fail.set(SessionReceiptStore.Failpoint.BEFORE_TEMP_WRITE);
        assertFalse(owner.resume(token));
        assertEquals(0, host.starts.get());
        assertTrue(owner.resume(token));
        long run = host.lastRunToken;
        assertTrue(owner.isCurrentRun(token, run));
        assertTrue(owner.noteSaveFailure(token, run));
        assertFalse(owner.needsPauseRetry(token));
        assertFalse(owner.isCurrentRun(token, run));
        assertFalse(owner.resume(token));

        fail.set(SessionReceiptStore.Failpoint.BEFORE_RENAME);
        assertFalse(owner.pause(token));
        assertTrue(owner.needsPauseRetry(token));
        assertFalse(owner.resume(token));
        fail.set(SessionReceiptStore.Failpoint.BEFORE_RENAME);
        assertFalse(open(owner, token, GAME_B).opened);
        assertTrue(owner.needsPauseRetry(token));
        assertEquals(0, host.unloads.get());
        assertTrue(owner.pause(token));
        assertFalse(owner.needsPauseRetry(token));
        assertEquals(1, host.starts.get());
        assertFalse(owner.isCurrentRun(token, host.lastRunToken));
    }

    @Test public void failedResumeOnlyReconcilesPauseReceiptWhenRenameMayHaveRun() throws Exception {
        for (var console : EmulatorSessionOwner.Console.values()) {
            var storageConsole = SessionReceiptStore.Console.valueOf(console.name());
            for (var phase : SessionReceiptStore.Failpoint.values()) {
                Path root = temporary.newFolder().toPath();
                var fail = new AtomicReference<SessionReceiptStore.Failpoint>();
                var writer = failReceiptAt(root, fail);
                var reader = new SessionReceiptStore(root);
                var owner = new EmulatorSessionOwner();
                var host = new FakeHost();
                var token = owner.attach(console, host, writer);
                assertTrue(owner.initialize(token));
                assertTrue(open(owner, token, GAME_A).opened);
                assertReceipt(reader, storageConsole, GAME_A, SessionReceiptStore.State.PAUSED, 1);
                fail.set(phase);
                assertFalse(owner.resume(token));
                assertNull("actual store must reach " + phase, fail.get());
                assertEquals(0, host.starts.get());
                boolean afterRename = switch (phase) {
                    case AFTER_RENAME, BEFORE_DIRECTORY_FSYNC, DURING_DIRECTORY_FSYNC, AFTER_DIRECTORY_FSYNC -> true;
                    default -> false;
                };
                assertReceipt(reader, storageConsole, GAME_A,
                        afterRename ? SessionReceiptStore.State.RUNNING : SessionReceiptStore.State.PAUSED,
                        afterRename ? 2 : 1);
                assertTrue(owner.pauseWithDetails(token, "background").saved());
                assertReceipt(reader, storageConsole, GAME_A, SessionReceiptStore.State.PAUSED,
                        afterRename ? 3 : 1);
                assertFalse(owner.needsPauseRetry(token));
                assertTrue(owner.pause(token));
                assertReceipt(reader, storageConsole, GAME_A, SessionReceiptStore.State.PAUSED,
                        afterRename ? 3 : 1);
                assertEquals(0, host.stops.get());
                assertEquals(0, host.checkpointCaptures.get());
                assertEquals(0, host.unloads.get());
                assertEquals(0, host.shutdowns.get());
            }
        }
    }

    @Test public void visibleButUnprovenPauseRetryDoesNotStealTheOtherConsole() throws Exception {
        Path root = temporary.newFolder().toPath();
        var fail = new AtomicReference<SessionReceiptStore.Failpoint>();
        var store = failReceiptAt(root, fail);
        var reader = new SessionReceiptStore(root);
        var owner = new EmulatorSessionOwner();
        var ds = new FakeHost();
        var gba = new FakeHost();
        var paused = owner.attach(EmulatorSessionOwner.Console.DS, ds, store);
        var running = owner.attach(EmulatorSessionOwner.Console.GBA, gba, store);
        assertTrue(owner.initialize(paused));
        assertTrue(owner.initialize(running));
        assertTrue(open(owner, paused, GAME_A).opened);
        assertTrue(open(owner, running, GAME_B).opened);
        fail.set(SessionReceiptStore.Failpoint.AFTER_RENAME);
        assertFalse(owner.resume(paused));
        assertNull(fail.get());
        assertTrue(owner.resume(running));
        long otherRun = gba.lastRunToken;
        fail.set(SessionReceiptStore.Failpoint.BEFORE_RENAME);
        assertFalse(owner.pauseWithDetails(paused, "background").saved());
        assertNull(fail.get());
        assertTrue(owner.needsPauseRetry(paused));
        assertReceipt(reader, SessionReceiptStore.Console.DS, GAME_A, SessionReceiptStore.State.RUNNING, 2);
        fail.set(SessionReceiptStore.Failpoint.BEFORE_DIRECTORY_FSYNC);
        assertFalse(owner.pauseWithDetails(paused, "pause").saved());
        assertNull(fail.get());
        assertTrue(owner.needsPauseRetry(paused));
        assertReceipt(reader, SessionReceiptStore.Console.DS, GAME_A, SessionReceiptStore.State.PAUSED, 3);
        assertTrue(owner.pauseWithDetails(paused, "pause").saved());
        assertFalse(owner.needsPauseRetry(paused));
        assertReceipt(reader, SessionReceiptStore.Console.DS, GAME_A, SessionReceiptStore.State.PAUSED, 4);
        assertTrue(owner.isCurrentRun(running, otherRun));
        assertReceipt(reader, SessionReceiptStore.Console.GBA, GAME_B, SessionReceiptStore.State.RUNNING, 2);
        assertFalse(owner.resume(paused));
        assertEquals(0, gba.stops.get());
        assertEquals(0, ds.stops.get());
        assertEquals(0, ds.starts.get());
        assertEquals(0, ds.unloads.get());
    }

    @Test public void exactResumeRetryAndCloseResolveTheirOwnReceiptsWithoutAnExtraPause() throws Exception {
        for (var console : EmulatorSessionOwner.Console.values()) {
            var storageConsole = SessionReceiptStore.Console.valueOf(console.name());
            Path root = temporary.newFolder().toPath();
            var fail = new AtomicReference<SessionReceiptStore.Failpoint>();
            var store = failReceiptAt(root, fail);
            var reader = new SessionReceiptStore(root);
            var owner = new EmulatorSessionOwner();
            var host = new FakeHost();
            var token = owner.attach(console, host, store);
            assertTrue(owner.initialize(token));
            assertTrue(open(owner, token, GAME_A).opened);
            fail.set(SessionReceiptStore.Failpoint.AFTER_RENAME);
            assertFalse(owner.resume(token));
            assertNull(fail.get());
            // An additional failed attempt before rename must not erase the previous attempt's uncertainty.
            fail.set(SessionReceiptStore.Failpoint.BEFORE_RENAME);
            assertFalse(owner.resume(token));
            assertNull(fail.get());
            assertTrue(owner.needsPauseRetry(token));
            assertTrue(owner.resume(token));
            assertFalse(owner.needsPauseRetry(token));
            assertEquals(1, host.starts.get());
            assertReceipt(reader, storageConsole, GAME_A, SessionReceiptStore.State.RUNNING, 3);
            assertTrue(owner.pause(token));
            assertReceipt(reader, storageConsole, GAME_A, SessionReceiptStore.State.PAUSED, 4);
            assertEquals(1, host.successfulSaves.get());
            fail.set(SessionReceiptStore.Failpoint.AFTER_DIRECTORY_FSYNC);
            assertFalse(owner.resume(token));
            assertNull(fail.get());
            assertReceipt(reader, storageConsole, GAME_A, SessionReceiptStore.State.RUNNING, 5);
            fail.set(SessionReceiptStore.Failpoint.BEFORE_RENAME);
            assertFalse(owner.closeHost(token));
            assertNull(fail.get());
            assertTrue(owner.isCurrentHost(token));
            assertReceipt(reader, storageConsole, GAME_A, SessionReceiptStore.State.RUNNING, 5);
            assertTrue(owner.closeHost(token));
            assertReceipt(reader, storageConsole, GAME_A, SessionReceiptStore.State.CLOSED, 6);
            assertFalse(owner.pause(token));
            assertFalse(owner.needsPauseRetry(token));
            assertFalse(owner.isCurrentHost(token));
            assertEquals(1, host.unloads.get());
            assertEquals(1, host.shutdowns.get());
            assertEquals(1, host.starts.get());
        }
    }

    private static SessionReceiptStore failReceiptAt(Path root,
            AtomicReference<SessionReceiptStore.Failpoint> fail) {
        return new SessionReceiptStore(root, point -> {
            if (fail.compareAndSet(point, null)) throw new IOException("injected " + point);
        });
    }

    private static void assertReceipt(SessionReceiptStore store, SessionReceiptStore.Console console,
            String gameId, SessionReceiptStore.State state, long generation) {
        var receipt = store.read(console, gameId);
        assertEquals(state, receipt.state);
        assertNotNull(receipt.receipt);
        assertEquals(generation, receipt.receipt.generation);
    }

    @Test public void retiredGameBoyHostOffersOnlyExactClosedReceiptRetry() throws Exception {
        for (var storage : new SessionReceiptStore.Console[]{
                SessionReceiptStore.Console.GB, SessionReceiptStore.Console.GBC, SessionReceiptStore.Console.GBA}) {
            for (var point : new SessionReceiptStore.Failpoint[]{
                    SessionReceiptStore.Failpoint.BEFORE_RENAME, SessionReceiptStore.Failpoint.BEFORE_DIRECTORY_FSYNC}) {
                Path root = temporary.newFolder().toPath();
                var fail = new AtomicReference<SessionReceiptStore.Failpoint>();
                var store = failReceiptAt(root, fail);
                var reader = new SessionReceiptStore(root);
                var owner = new EmulatorSessionOwner();
                var host = new FakeHost();
                var old = owner.attach(EmulatorSessionOwner.Console.GBA, host, store);
                assertTrue(owner.initialize(old));
                assertTrue(owner.open(old, storage, GAME_A, new EmulatorSessionOwner.GameLoader() {
                    @Override public String loadAndRestore() { return null; }
                    @Override public void discardFailedLoad() { fail("no load failure"); }
                }).opened);
                assertTrue(owner.resume(old));
                assertNull(owner.pendingGameBoyCloseReceipt());
                assertFalse(owner.retryGameBoyCloseReceipt(old));
                fail.set(point);
                assertFalse(owner.closeHost(old));
                assertNull(fail.get());
                assertTrue(owner.isCurrentHost(old));
                assertSame(old, owner.pendingGameBoyCloseReceipt());
                assertThrows(IllegalStateException.class, () ->
                        owner.attach(EmulatorSessionOwner.Console.GBA, new FakeHost(), store));
                long afterFailure = point == SessionReceiptStore.Failpoint.BEFORE_RENAME ? 2 : 3;
                assertReceipt(reader, storage, GAME_A, afterFailure == 2 ? SessionReceiptStore.State.RUNNING
                        : SessionReceiptStore.State.CLOSED, afterFailure);
                fail.set(SessionReceiptStore.Failpoint.BEFORE_RENAME);
                assertFalse(owner.retryGameBoyCloseReceipt(old));
                assertNull(fail.get());
                assertSame(old, owner.pendingGameBoyCloseReceipt());
                assertTrue(owner.retryGameBoyCloseReceipt(old));
                assertReceipt(reader, storage, GAME_A, SessionReceiptStore.State.CLOSED, afterFailure + 1);
                assertEquals(1, host.stops.get());
                assertEquals(1, host.unloads.get());
                assertEquals(1, host.shutdowns.get());
                assertEquals(1, host.starts.get());
                assertFalse(owner.isCurrentHost(old));
                assertFalse(owner.retryGameBoyCloseReceipt(old));
                assertNull(owner.pendingGameBoyCloseReceipt());
                var replacement = owner.attach(EmulatorSessionOwner.Console.GBA, new FakeHost(), store);
                assertTrue(owner.initialize(replacement));
                assertFalse(owner.retryGameBoyCloseReceipt(old));
                assertTrue(owner.isCurrentHost(replacement));
            }
        }
    }

    @Test public void unfinishedNativeRetirementDoesNotOfferClosedReceiptRetry() throws Exception {
        for (int interrupted = 0; interrupted < 3; interrupted++) {
            var owner = new EmulatorSessionOwner();
            var host = new FakeHost();
            var old = attach(owner, temporary.newFolder().toPath(), EmulatorSessionOwner.Console.GBA, host);
            assertTrue(owner.initialize(old));
            assertTrue(open(owner, old, GAME_A).opened);
            assertTrue(owner.resume(old));
            host.stopResult = interrupted != 0;
            host.failUnload = interrupted == 1;
            host.failShutdown = interrupted == 2;
            assertFalse(owner.closeHost(old));
            assertNull(owner.pendingGameBoyCloseReceipt());
            assertFalse(owner.retryGameBoyCloseReceipt(old));
            assertTrue(owner.isCurrentHost(old));
            assertEquals(1, host.stops.get());
            assertEquals(interrupted == 2 ? 1 : 0, host.unloads.get());
            assertEquals(0, host.shutdowns.get());
            assertEquals(SessionReceiptStore.State.RUNNING,
                    owner.readReceipt(EmulatorSessionOwner.Console.GBA, GAME_A).state);
        }
    }

    @Test public void gameBoyReceiptRetryCannotTouchAnIncumbentDsRun() throws Exception {
        Path root = temporary.newFolder().toPath();
        var fail = new AtomicReference<SessionReceiptStore.Failpoint>();
        var store = failReceiptAt(root, fail);
        var reader = new SessionReceiptStore(root);
        var owner = new EmulatorSessionOwner();
        var gameBoy = new FakeHost();
        var ds = new FakeHost();
        var retiring = owner.attach(EmulatorSessionOwner.Console.GBA, gameBoy, store);
        var incumbent = owner.attach(EmulatorSessionOwner.Console.DS, ds, store);
        assertTrue(owner.initialize(retiring));
        assertTrue(owner.initialize(incumbent));
        assertTrue(open(owner, retiring, GAME_A).opened);
        assertTrue(open(owner, incumbent, GAME_B).opened);
        assertTrue(owner.resume(incumbent));
        long run = ds.lastRunToken;
        fail.set(SessionReceiptStore.Failpoint.BEFORE_RENAME);
        assertFalse(owner.closeHost(retiring));
        assertNull(fail.get());
        assertSame(retiring, owner.pendingGameBoyCloseReceipt());
        assertFalse(owner.retryGameBoyCloseReceipt(incumbent));
        assertFalse(owner.retryGameBoyCloseReceipt(retiring));
        assertTrue(owner.isCurrentRun(incumbent, run));
        assertEquals(0, ds.stops.get());
        assertReceipt(reader, SessionReceiptStore.Console.DS, GAME_B, SessionReceiptStore.State.RUNNING, 2);
        assertReceipt(reader, SessionReceiptStore.Console.GBA, GAME_A, SessionReceiptStore.State.PAUSED, 1);
        assertTrue(owner.pause(incumbent));
        assertTrue(owner.retryGameBoyCloseReceipt(retiring));
        assertTrue(owner.isCurrentHost(incumbent));
        assertReceipt(reader, SessionReceiptStore.Console.DS, GAME_B, SessionReceiptStore.State.PAUSED, 3);
        assertReceipt(reader, SessionReceiptStore.Console.GBA, GAME_A, SessionReceiptStore.State.CLOSED, 2);
        assertEquals(1, gameBoy.stops.get());
        assertEquals(1, gameBoy.unloads.get());
        assertEquals(1, gameBoy.shutdowns.get());
    }

    @Test public void dsReplacementWaitsForOriginalWriterJoinAndDurableClosedReceipt() throws Exception {
        Path root = temporary.newFolder().toPath();
        AtomicReference<SessionReceiptStore.Failpoint> failAtPoint = new AtomicReference<>();
        SessionReceiptStore receipts = new SessionReceiptStore(root, point -> {
            if (failAtPoint.compareAndSet(point, null)) throw new IOException("injected CLOSED receipt failure");
        });
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        CountDownLatch release = new CountDownLatch(1);
        Thread writer = new Thread(() -> {
            try {
                release.await();
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
            }
        }, "held synthetic DS save writer");
        writer.setDaemon(true);

        // The fake core owns no files. Its stop decision uses the real bounded join;
        // the real owner and handoff still have to publish CLOSED before replacement.
        FakeHost incumbent = new FakeHost() {
            @Override public EmulatorSessionOwner.StopResult stopAndSaveResult() {
                return GameplayThreads.awaitStop(writer)
                        ? EmulatorSessionOwner.StopResult.legacy(super.stopAndSave())
                        : EmulatorSessionOwner.StopResult.AUTOSAVE_UNRESOLVED;
            }
        };
        var token = owner.attach(EmulatorSessionOwner.Console.DS, incumbent, receipts);
        var queue = new RuntimeHostHandoff<Void>();
        var main = new LinkedBlockingQueue<Runnable>();
        var grants = new AtomicInteger();
        var blocked = new AtomicInteger();
        var previous = new DsHostRetirement(queue, owner, new DsPeriodicSave(), main::add,
                () -> {}, () -> {}, () -> {});
        var replacement = new DsHostRetirement(queue, owner, new DsPeriodicSave(), main::add, () -> {
            assertFalse("a live writer cannot outlast the old host", writer.isAlive());
            assertEquals(SessionReceiptStore.State.CLOSED,
                    receipts.read(SessionReceiptStore.Console.DS, GAME_A).state);
            assertFalse("old host must be retired before the replacement attaches", owner.isCurrentHost(token));
            grants.incrementAndGet();
        }, () -> {}, blocked::incrementAndGet);

        try {
            writer.start();
            previous.request();
            assertTrue(owner.initialize(token));
            assertTrue(open(owner, token, GAME_A).opened);
            assertTrue(owner.resume(token));
            replacement.request();
            assertFalse(replacement.owns());

            previous.destroy(token);
            runRetirementCompletion(main);
            assertTrue("writer remains deliberately held", writer.isAlive());
            assertEquals(1, blocked.get());
            assertEquals(0, grants.get());
            assertTrue(owner.isCurrentHost(token));
            assertEquals(0, incumbent.unloads.get());
            assertEquals(0, incumbent.shutdowns.get());
            assertEquals(SessionReceiptStore.State.RUNNING, receipts.read(SessionReceiptStore.Console.DS, GAME_A).state);

            release.countDown();
            writer.join(5000);
            assertFalse(writer.isAlive());
            failAtPoint.set(SessionReceiptStore.Failpoint.BEFORE_RENAME);
            replacement.retry();
            runRetirementCompletion(main);
            assertNull("CLOSED fault must be exercised", failAtPoint.get());
            assertEquals(2, blocked.get());
            assertEquals(0, grants.get());
            assertTrue(owner.isCurrentHost(token));
            assertEquals(1, incumbent.successfulSaves.get());
            assertEquals(1, incumbent.unloads.get());
            assertEquals(1, incumbent.shutdowns.get());
            assertEquals(SessionReceiptStore.State.RUNNING, receipts.read(SessionReceiptStore.Console.DS, GAME_A).state);

            replacement.retry();
            runRetirementCompletion(main);
            assertTrue(replacement.owns());
            assertEquals(1, grants.get());
            assertEquals(1, incumbent.successfulSaves.get());
            assertEquals(1, incumbent.unloads.get());
            assertEquals(1, incumbent.shutdowns.get());
            assertTrue(main.isEmpty());
        } finally {
            release.countDown();
            writer.join(5000);
        }
    }

    private static void runRetirementCompletion(BlockingQueue<Runnable> main)
            throws InterruptedException {
        Runnable finished = main.poll(10, TimeUnit.SECONDS);
        assertNotNull("expected one retirement result on the serial main executor", finished);
        finished.run();
    }

    @Test public void committedStopOutcomeSurvivesPausedAndClosedReceiptFailures() throws Exception {
        Path root = temporary.newFolder().toPath();
        AtomicReference<SessionReceiptStore.Failpoint> failAtPoint = new AtomicReference<>();
        SessionReceiptStore receipts = new SessionReceiptStore(root, point -> {
            if (failAtPoint.compareAndSet(point, null))
                throw new IOException("injected receipt failure at " + point);
        });
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        AtomicInteger stopCalls = new AtomicInteger();
        AtomicInteger unloadCalls = new AtomicInteger();
        AtomicInteger shutdownCalls = new AtomicInteger();
        EmulatorSessionOwner.Host host = new EmulatorSessionOwner.Host() {
            @Override public boolean initializeCore() { return true; }
            @Override public boolean stopAndSave() { stopCalls.incrementAndGet(); return true; }
            @Override public EmulatorSessionOwner.StopResult stopAndSaveResult() {
                stopCalls.incrementAndGet();
                return new EmulatorSessionOwner.StopResult(
                        VirtualSdGenerationStore.Outcome.COMMITTED, true, true);
            }
            @Override public boolean startLoops(long runToken) { return true; }
            @Override public void unloadGame() { unloadCalls.incrementAndGet(); }
            @Override public void shutdownCore() { shutdownCalls.incrementAndGet(); }
        };
        EmulatorSessionOwner.HostToken token = owner.attach(EmulatorSessionOwner.Console.DS, host, receipts);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        assertTrue(owner.resume(token));

        failAtPoint.set(SessionReceiptStore.Failpoint.BEFORE_RENAME);
        assertFalse("PAUSED receipt failure must remain separate from the durable store commit",
                owner.pause(token));
        assertEquals(VirtualSdGenerationStore.Outcome.COMMITTED, owner.lastStopResult(token).outcome);
        assertTrue(owner.closeHost(token));
        assertEquals(1, stopCalls.get());
        assertEquals(1, unloadCalls.get());
        assertEquals(1, shutdownCalls.get());

        Path secondRoot = temporary.newFolder().toPath();
        AtomicReference<SessionReceiptStore.Failpoint> secondFailAtPoint = new AtomicReference<>();
        SessionReceiptStore secondReceipts = new SessionReceiptStore(secondRoot, point -> {
            if (secondFailAtPoint.compareAndSet(point, null))
                throw new IOException("injected receipt failure at " + point);
        });
        EmulatorSessionOwner secondOwner = new EmulatorSessionOwner();
        AtomicInteger secondStopCalls = new AtomicInteger();
        AtomicInteger secondUnloadCalls = new AtomicInteger();
        AtomicInteger secondShutdownCalls = new AtomicInteger();
        EmulatorSessionOwner.Host secondHost = new EmulatorSessionOwner.Host() {
            @Override public boolean initializeCore() { return true; }
            @Override public boolean stopAndSave() { secondStopCalls.incrementAndGet(); return true; }
            @Override public EmulatorSessionOwner.StopResult stopAndSaveResult() {
                secondStopCalls.incrementAndGet();
                return new EmulatorSessionOwner.StopResult(
                        VirtualSdGenerationStore.Outcome.COMMITTED, true, true);
            }
            @Override public boolean startLoops(long runToken) { return true; }
            @Override public void unloadGame() { secondUnloadCalls.incrementAndGet(); }
            @Override public void shutdownCore() { secondShutdownCalls.incrementAndGet(); }
        };
        EmulatorSessionOwner.HostToken secondToken = secondOwner.attach(
                EmulatorSessionOwner.Console.DS, secondHost, secondReceipts);
        assertTrue(secondOwner.initialize(secondToken));
        assertTrue(open(secondOwner, secondToken, GAME_A).opened);
        assertTrue(secondOwner.resume(secondToken));
        assertTrue(secondOwner.pause(secondToken));
        secondFailAtPoint.set(SessionReceiptStore.Failpoint.AFTER_RENAME);
        assertFalse("CLOSED receipt failure must not erase the already committed store outcome",
                secondOwner.closeHost(secondToken));
        assertEquals(VirtualSdGenerationStore.Outcome.COMMITTED,
                secondOwner.lastStopResult(secondToken).outcome);
        assertEquals(1, secondStopCalls.get());
        assertEquals(1, secondUnloadCalls.get());
        assertEquals(1, secondShutdownCalls.get());
        assertTrue(secondOwner.closeHost(secondToken));
        assertEquals("closeHost may retry its receipt but never calls the terminal store callback again",
                1, secondStopCalls.get());
        assertEquals(1, secondUnloadCalls.get());
        assertEquals(1, secondShutdownCalls.get());
    }

    @Test public void committedButUnquiescedStopKeepsTheOwnerAndWorkingImageBlocked() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        AtomicInteger stopCalls = new AtomicInteger();
        AtomicInteger unloadCalls = new AtomicInteger();
        AtomicInteger shutdownCalls = new AtomicInteger();
        EmulatorSessionOwner.Host host = new EmulatorSessionOwner.Host() {
            @Override public boolean initializeCore() { return true; }
            @Override public boolean stopAndSave() { stopCalls.incrementAndGet(); return true; }
            @Override public EmulatorSessionOwner.StopResult stopAndSaveResult() {
                stopCalls.incrementAndGet();
                return new EmulatorSessionOwner.StopResult(
                        VirtualSdGenerationStore.Outcome.COMMITTED, false, true);
            }
            @Override public boolean startLoops(long runToken) { return true; }
            @Override public void unloadGame() { unloadCalls.incrementAndGet(); }
            @Override public void shutdownCore() { shutdownCalls.incrementAndGet(); }
        };
        EmulatorSessionOwner.HostToken token = owner.attach(
                EmulatorSessionOwner.Console.DS, host, new SessionReceiptStore(root));
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        assertTrue(owner.resume(token));

        assertFalse(owner.pause(token));
        assertEquals(VirtualSdGenerationStore.Outcome.COMMITTED, owner.lastStopResult(token).outcome);
        assertFalse(owner.closeHost(token));
        assertFalse(owner.closeHost(token));
        assertEquals("a terminal store result cannot be published twice by closeHost", 1, stopCalls.get());
        assertEquals("native state is not unloaded until quiescence is proven", 0, unloadCalls.get());
        assertEquals("native state is not shut down while a frame worker may still be live", 0,
                shutdownCalls.get());
    }

    @Test public void loaderRuntimeWithoutMessageCannotBeTreatedAsSuccessfulOpen() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        EmulatorSessionOwner.HostToken token = attach(owner, root, EmulatorSessionOwner.Console.GBA, host);
        assertTrue(owner.initialize(token));
        AtomicInteger discarded = new AtomicInteger();
        EmulatorSessionOwner.OpenResult result = owner.open(token, GAME_A, new EmulatorSessionOwner.GameLoader() {
            @Override public String loadAndRestore() { throw new IllegalStateException(); }
            @Override public void discardFailedLoad() { discarded.incrementAndGet(); }
        });
        assertFalse("A message-less loader crash must not publish a playable session", result.opened);
        assertEquals(1, discarded.get());
        assertFalse(owner.hasLoadedGame(token));
        assertFalse(owner.resume(token));
        assertTrue(open(owner, token, GAME_B).opened);
    }

    @Test public void allocationFailureRetiresPartialLoadWithoutNewSessionReceipt() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        var token = attach(owner, root, EmulatorSessionOwner.Console.DS, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        assertTrue(owner.resume(token));
        AtomicInteger discarded = new AtomicInteger();
        var result=owner.open(token,GAME_B,new EmulatorSessionOwner.GameLoader() {
            public String loadAndRestore() {throw new OutOfMemoryError("injected JNI allocation");}
            public void discardFailedLoad(){discarded.incrementAndGet();}
        });
        assertFalse(result.opened);
        assertEquals(1,discarded.get());
        assertFalse(owner.hasLoadedGame(token));
        assertEquals(SessionReceiptStore.State.CLOSED,owner.readReceipt(EmulatorSessionOwner.Console.DS,GAME_A).state);
        assertEquals(SessionReceiptStore.State.UNKNOWN,owner.readReceipt(EmulatorSessionOwner.Console.DS,GAME_B).state);
        assertFalse(owner.resume(token));
        assertTrue(open(owner,token,GAME_A).opened);
    }

    @Test public void failedPartialRomCleanupMustBlockFurtherGamesAndOtherConsole() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost gba = new FakeHost();
        FakeHost ds = new FakeHost();
        EmulatorSessionOwner.HostToken gbaToken = attach(owner, root, EmulatorSessionOwner.Console.GBA, gba);
        EmulatorSessionOwner.HostToken dsToken = attach(owner, root, EmulatorSessionOwner.Console.DS, ds);
        assertTrue(owner.initialize(gbaToken));
        assertTrue(owner.initialize(dsToken));
        EmulatorSessionOwner.OpenResult broken = owner.open(gbaToken, GAME_A, new EmulatorSessionOwner.GameLoader() {
            @Override public String loadAndRestore() { return "Native restore failed"; }
            @Override public void discardFailedLoad() { throw new IllegalStateException("Native unload failed"); }
        });
        assertFalse(broken.opened);
        assertFalse("Unknown native core ownership cannot start another GBA ROM", open(owner, gbaToken, GAME_B).opened);
        assertFalse("Unknown native core ownership cannot switch to DS", open(owner, dsToken, GAME_B).opened);
        assertFalse(owner.resume(gbaToken));
        assertFalse(owner.pause(gbaToken));
        assertFalse("Do not attempt to shut down a partially loaded core after cleanup failed",
                owner.closeHost(gbaToken));
        assertEquals(0, gba.starts.get());
        assertEquals(0, gba.unloads.get());
    }


    @Test public void conflictingIncomingReceiptsCannotLoadOrDisplaceARunningGame() throws Exception {
        for (boolean alreadyRunning : new boolean[] {false, true}) {
            Path root = temporary.newFolder().toPath();
            var space = SessionReceiptStore.Console.DS;
            byte[][] orig = SessionReceiptStoreTest.installSameGenerationPair(root,
                    temporary.newFolder().toPath(), space, GAME_B,
                    SessionReceiptStore.State.RUNNING, SessionReceiptStore.State.CLOSED);
            var owner = new EmulatorSessionOwner();
            var host = new FakeHost();
            var token = attach(owner, root, EmulatorSessionOwner.Console.DS, host);
            assertTrue(owner.initialize(token));
            if (alreadyRunning) {
                assertTrue(open(owner, token, GAME_A).opened);
                assertTrue(owner.resume(token));
            }
            var refused = owner.open(token, GAME_B, new EmulatorSessionOwner.GameLoader() {
                @Override public String replacementBlocker() { fail("conflict is known before preflight"); return null; }
                @Override public String loadAndRestore() { fail("unresolved receipt cannot load a core"); return null; }
                @Override public void discardFailedLoad() { fail("no native replacement was attempted"); }
            });
            assertFalse(refused.opened);
            assertEquals(0, host.stops.get());
            assertEquals(0, host.unloads.get());
            assertEquals(alreadyRunning, owner.isCurrentRun(token, host.lastRunToken));
            assertArrayEquals(orig[0], Files.readAllBytes(root.resolve("ds-" + GAME_B + ".0")));
            assertArrayEquals(orig[1], Files.readAllBytes(root.resolve("ds-" + GAME_B + ".1")));
            assertTrue(owner.closeHost(token));
        }
    }

    @Test public void gbaCanRetryReplacementCloseBeforeRename() throws Exception {
        replacementCloseRetry(EmulatorSessionOwner.Console.GBA,
                SessionReceiptStore.Failpoint.BEFORE_RENAME, SessionReceiptStore.State.PAUSED);
    }

    @Test public void gbaCanRetryReplacementCloseAfterRename() throws Exception {
        replacementCloseRetry(EmulatorSessionOwner.Console.GBA,
                SessionReceiptStore.Failpoint.BEFORE_DIRECTORY_FSYNC, SessionReceiptStore.State.CLOSED);
    }

    @Test public void dsCanRetryReplacementCloseBeforeRename() throws Exception {
        replacementCloseRetry(EmulatorSessionOwner.Console.DS,
                SessionReceiptStore.Failpoint.BEFORE_RENAME, SessionReceiptStore.State.PAUSED);
    }

    @Test public void dsCanRetryReplacementCloseAfterRename() throws Exception {
        replacementCloseRetry(EmulatorSessionOwner.Console.DS,
                SessionReceiptStore.Failpoint.BEFORE_DIRECTORY_FSYNC, SessionReceiptStore.State.CLOSED);
    }

    private void replacementCloseRetry(EmulatorSessionOwner.Console console,
            SessionReceiptStore.Failpoint refusal, SessionReceiptStore.State observedBeforeRecovery)
            throws Exception {
        Path root = temporary.newFolder().toPath();
        var storeConsole = SessionReceiptStore.Console.valueOf(console.name());
        var host = new FakeHost();
        var owner = new EmulatorSessionOwner();
        var unavailable = new java.util.concurrent.atomic.AtomicBoolean(true);
        var receipts = new SessionReceiptStore(root, point -> {
            if (host.unloads.get() == 1 && unavailable.get() && point == refusal)
                throw new IOException("synthetic close receipt storage refusal");
        });
        var token = owner.attach(console, host, receipts);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        assertTrue(owner.resume(token));
        AtomicInteger preflights = new AtomicInteger();
        AtomicInteger loads = new AtomicInteger();
        long[] latestInterruptedGeneration = {0};
        var loader = new EmulatorSessionOwner.GameLoader() {
            @Override public String replacementBlocker() {
                preflights.incrementAndGet();
                // Both production hosts clear the previous cartridge identity after unload.
                return host.unloads.get() == 0 ? null : "Previous native identity no longer exists";
            }
            @Override public String loadAndRestore() {
                var boundary = receipts.read(storeConsole, GAME_A);
                assertEquals(SessionReceiptStore.State.CLOSED, boundary.state);
                assertTrue("A fresh durable publication was required after storage recovered",
                        boundary.receipt.generation > latestInterruptedGeneration[0]);
                loads.incrementAndGet();
                return null;
            }
            @Override public void discardFailedLoad() { fail("no load failure expected"); }
        };

        var first = owner.open(token, GAME_B, loader);
        assertFalse(first.opened);
        assertTrue(first.error.contains("close receipt"));
        var interrupted = receipts.read(storeConsole, GAME_A);
        assertEquals(observedBeforeRecovery, interrupted.state);
        assertFalse(owner.resume(token)); // It is not safe to resume the unloaded game.
        var blockedRetry = owner.open(token, GAME_B, loader);
        assertFalse(blockedRetry.opened); // Still unavailable.
        assertEquals(1, host.stops.get());
        assertEquals(1, host.unloads.get());
        assertEquals(0, host.shutdowns.get());
        assertEquals(0, loads.get());
        assertEquals(SessionReceiptStore.State.UNKNOWN, receipts.read(storeConsole, GAME_B).state);
        var stillInterrupted = receipts.read(storeConsole, GAME_A);
        assertEquals(observedBeforeRecovery, stillInterrupted.state);
        if (refusal == SessionReceiptStore.Failpoint.BEFORE_RENAME)
            assertEquals(interrupted.receipt.generation, stillInterrupted.receipt.generation);
        latestInterruptedGeneration[0] = stillInterrupted.receipt.generation;

        unavailable.set(false);
        var retry = owner.open(token, GAME_B, loader);
        assertTrue(console + ": " + retry.error, retry.opened);
        assertTrue(blockedRetry.error.contains("close receipt"));
        assertEquals(1, preflights.get()); // Old-cartridge preflight cannot be reconstructed.
        assertEquals(1, host.stops.get());
        assertEquals(1, host.unloads.get());
        assertEquals(0, host.shutdowns.get());
        assertEquals(1, loads.get());
        assertEquals(SessionReceiptStore.State.PAUSED, receipts.read(storeConsole, GAME_B).state);
        assertTrue(owner.resume(token));
        assertTrue(owner.closeHost(token));
    }

    @Test public void inactiveEmptyHostShutdownFailureCannotEvictRunningConsole() throws Exception {
        inactiveRetirementDoesNotEvict("empty-shutdown");
    }

    @Test public void inactivePausedHostShutdownFailureCannotEvictRunningConsole() throws Exception {
        inactiveRetirementDoesNotEvict("shutdown");
    }

    @Test public void inactiveFinalizationFailureCannotEvictRunningConsole() throws Exception {
        inactiveRetirementDoesNotEvict("finalize");
    }

    @Test public void inactiveClosedReceiptFailureCannotEvictRunningConsole() throws Exception {
        inactiveRetirementDoesNotEvict("receipt");
    }

    @Test public void delayedPauseAfterInactiveCloseFailureCannotEvictRunningConsole() throws Exception {
        inactiveRetirementDoesNotEvict("delayed-pause");
    }

    @Test public void ordinaryInactiveCloseKeepsTheRunningConsole() throws Exception {
        inactiveRetirementDoesNotEvict("healthy");
    }

    private void inactiveRetirementDoesNotEvict(String scenario) throws Exception {
        Path root = temporary.newFolder().toPath();
        var failure = new AtomicReference<SessionReceiptStore.Failpoint>();
        var receipts = new SessionReceiptStore(root, point -> {
            if (failure.compareAndSet(point, null)) throw new IOException("synthetic CLOSED write refusal");
        });
        var retired = new TerminalHost();
        var running = new FakeHost();
        boolean initiallyEmpty = scenario.equals("empty-shutdown");
        boolean healthy = scenario.equals("healthy");
        var owner = new EmulatorSessionOwner();
        var inactive = owner.attach(EmulatorSessionOwner.Console.DS, retired, receipts);
        var active = owner.attach(EmulatorSessionOwner.Console.GBA, running, receipts);
        assertTrue(owner.initialize(inactive));
        assertTrue(owner.initialize(active));
        if (!initiallyEmpty) {
            assertTrue(open(owner, inactive, GAME_A).opened);
            assertTrue(owner.resume(inactive));
            assertTrue(owner.pause(inactive));
        }
        assertTrue(open(owner, active, GAME_B).opened);
        assertTrue(owner.resume(active));
        long run = running.lastRunToken;
        var activeReceipt = receipts.read(SessionReceiptStore.Console.GBA, GAME_B).receipt;
        assertEquals(SessionReceiptStore.State.RUNNING, activeReceipt.state);

        switch (scenario) {
            case "empty-shutdown": case "shutdown": retired.failShutdown = true; break;
            case "finalize": retired.cleanupResolved = false; break;
            case "receipt": failure.set(SessionReceiptStore.Failpoint.BEFORE_RENAME); break;
            case "delayed-pause": retired.stopResult = false; break;
            case "healthy": break;
            default: fail("unknown fault");
        }
        assertEquals(healthy, owner.closeHost(inactive));
        assertTrue("inactive retirement stole the incumbent run: " + scenario, owner.isCurrentRun(active, run));

        if (scenario.equals("delayed-pause")) {
            retired.stopResult = true;
            int blockedStops = retired.stops.get();
            assertFalse("a failed inactive session cannot acquire Pause while the incumbent runs",
                    owner.pause(inactive));
            assertEquals(blockedStops, retired.stops.get());
            assertTrue(owner.isCurrentRun(active, run));
        }
        assertEquals(0, running.stops.get());
        assertEquals(0, running.unloads.get());
        assertEquals(1, running.starts.get());
        assertEquals(activeReceipt.generation, receipts.read(SessionReceiptStore.Console.GBA, GAME_B).receipt.generation);
        assertEquals(SessionReceiptStore.State.RUNNING, receipts.read(SessionReceiptStore.Console.GBA, GAME_B).state);
        assertFalse(owner.resume(inactive));
        assertEquals(healthy ? SessionReceiptStore.State.CLOSED :
                        initiallyEmpty ? SessionReceiptStore.State.UNKNOWN : SessionReceiptStore.State.PAUSED,
                receipts.read(SessionReceiptStore.Console.DS, GAME_A).state);

        assertTrue(owner.pause(active));
        if (scenario.equals("receipt")) {
            assertTrue("old receipt can retry once incumbent has paused", owner.closeHost(inactive));
            assertEquals(1, retired.unloads.get());
            assertEquals(1, retired.shutdowns.get());
            assertEquals(SessionReceiptStore.State.CLOSED, receipts.read(SessionReceiptStore.Console.DS, GAME_A).state);
        }
        if (scenario.endsWith("shutdown")) {
            assertFalse("old shutdown failure remains quarantined", owner.closeHost(inactive));
            assertFalse(owner.initialize(inactive));
        }
        assertTrue(owner.resume(active));
    }

    @Test public void initialDsPauseReceiptBeforeRenameCanRetryWithoutReload() throws Exception {
        firstPauseReceiptCanRetry(EmulatorSessionOwner.Console.DS, SessionReceiptStore.Console.DS,
                SessionReceiptStore.Failpoint.BEFORE_RENAME, false);
    }

    @Test public void initialDsPauseReceiptAfterRenameCanRetryWithoutReload() throws Exception {
        firstPauseReceiptCanRetry(EmulatorSessionOwner.Console.DS, SessionReceiptStore.Console.DS,
                SessionReceiptStore.Failpoint.BEFORE_DIRECTORY_FSYNC, false);
    }

    @Test public void replacementGbcPauseReceiptBeforeRenameCanRetryWithoutReload() throws Exception {
        firstPauseReceiptCanRetry(EmulatorSessionOwner.Console.GBA, SessionReceiptStore.Console.GBC,
                SessionReceiptStore.Failpoint.BEFORE_RENAME, true);
    }

    @Test public void replacementGbcPauseReceiptAfterRenameCanRetryWithoutReload() throws Exception {
        firstPauseReceiptCanRetry(EmulatorSessionOwner.Console.GBA, SessionReceiptStore.Console.GBC,
                SessionReceiptStore.Failpoint.BEFORE_DIRECTORY_FSYNC, true);
    }

    private void firstPauseReceiptCanRetry(EmulatorSessionOwner.Console console, SessionReceiptStore.Console storage,
            SessionReceiptStore.Failpoint failpoint, boolean replace) throws Exception {
        var point = new AtomicReference<SessionReceiptStore.Failpoint>();
        var receipts = new SessionReceiptStore(temporary.newFolder().toPath(), at -> {
            if (point.get() == at) throw new IOException("synthetic initial pause receipt refusal");
        });
        var host = new FakeHost();
        var owner = new EmulatorSessionOwner();
        var token = owner.attach(console, host, receipts);
        assertTrue(owner.initialize(token));
        if (replace) {
            assertTrue(open(owner, token, GAME_A).opened);
            assertTrue(owner.resume(token));
        }
        var loadCalls = new AtomicInteger();
        var opened = owner.open(token, storage, GAME_B, new EmulatorSessionOwner.GameLoader() {
            @Override public String loadAndRestore() {
                loadCalls.incrementAndGet();
                point.set(failpoint);
                return null;
            }
            @Override public void discardFailedLoad() { fail("valid native game must remain available for retry"); }
        });
        assertFalse("durability is still required before initial success", opened.opened);
        assertTrue("new native attachment has an exact UI retry disposition", opened.awaitingPauseReceipt);
        assertEquals(1, loadCalls.get());
        assertTrue(owner.hasLoadedGame(token));
        assertEquals(replace ? 1 : 0, host.unloads.get());
        assertFalse(owner.resume(token));
        assertEquals(replace ? 1 : 0, host.starts.get());
        var before = receipts.read(storage, GAME_B);
        assertEquals(failpoint == SessionReceiptStore.Failpoint.BEFORE_RENAME
                ? SessionReceiptStore.State.UNKNOWN : SessionReceiptStore.State.PAUSED, before.state);

        assertTrue("native-loaded but unverified first Pause needs retry", owner.needsPauseRetry(token));
        assertFalse(owner.pause(token)); // Storage is still unavailable.
        assertTrue(owner.needsPauseRetry(token));
        assertEquals(1, loadCalls.get());
        assertFalse(owner.resume(token));
        point.set(null);
        var interrupted = receipts.read(storage, GAME_B);
        assertTrue(owner.pause(token));
        assertFalse(owner.needsPauseRetry(token));
        var completed = receipts.read(storage, GAME_B);
        assertEquals(SessionReceiptStore.State.PAUSED, completed.state);
        assertTrue(completed.receipt.generation > (interrupted.receipt == null ? 0 : interrupted.receipt.generation));
        assertTrue(owner.resume(token));
        assertEquals(replace ? 2 : 1, host.starts.get());
        assertEquals(1, loadCalls.get());
        assertEquals(replace ? 1 : 0, host.unloads.get());
        assertTrue(owner.closeHost(token));
    }

    @Test public void saveAndAudioWarningsRequireMatchingOwnerRunAndKind() throws Exception {
        for (boolean save : new boolean[]{true, false}) {
            var owner = new EmulatorSessionOwner();
            var host = new FakeHost();
            var token = attach(owner, temporary.newFolder().toPath(), EmulatorSessionOwner.Console.GBA, host);
            assertTrue(owner.initialize(token));
            assertTrue(open(owner, token, GAME_A).opened && owner.resume(token));
            long run = host.lastRunToken;
            assertTrue(save ? owner.noteSaveFailure(token, run) : owner.noteAudioFailure(token, run));
            assertFalse(owner.takeSaveFailureNotice(token, run + 1));
            assertFalse(save ? owner.takeAudioFailureNotice(token, run) : owner.takeSaveFailureNotice(token, run));
            assertTrue(save ? owner.takeSaveFailureNotice(token, run) : owner.takeAudioFailureNotice(token, run));
            assertFalse(owner.takeSaveFailureNotice(token, run));
            assertFalse(owner.takeAudioFailureNotice(token, run));
            assertTrue(owner.closeHost(token));
        }
    }

    @Test public void completedPausePermanentlyFencesQueuedSaveWarningDespiteLaterFailedClose() throws Exception {
        var owner = new EmulatorSessionOwner();
        var host = new FakeHost();
        var token = attach(owner, temporary.newFolder().toPath(), EmulatorSessionOwner.Console.DS, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened && owner.resume(token));
        long run = host.lastRunToken;
        assertTrue(owner.noteSaveFailure(token, run));
        assertTrue(owner.pause(token));
        host.failShutdown = true;
        assertFalse(owner.closeHost(token));
        assertFalse(owner.takeSaveFailureNotice(token, run));
    }

    @Test public void failedNativeUnloadCannotBeRecordedAsCleanShutdown() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        EmulatorSessionOwner.HostToken token = attach(owner, root, EmulatorSessionOwner.Console.GBA, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        assertTrue(owner.resume(token));
        host.failUnload = true;
        assertFalse(owner.closeHost(token));
        assertNotEquals("Native unload failed: must not pretend the session closed cleanly",
                SessionReceiptStore.State.CLOSED,
                owner.readReceipt(EmulatorSessionOwner.Console.GBA, GAME_A).state);
        assertFalse(owner.resume(token));
        host.failUnload = false;
        assertTrue(owner.closeHost(token));
        assertEquals(SessionReceiptStore.State.CLOSED,
                owner.readReceipt(EmulatorSessionOwner.Console.GBA, GAME_A).state);
    }

    @Test public void uncertainCoreShutdownCannotBeReusedOrClaimClosed() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        EmulatorSessionOwner.HostToken token = attach(owner, root, EmulatorSessionOwner.Console.DS, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        assertTrue(owner.resume(token));
        host.failShutdown = true;
        assertFalse(owner.closeHost(token));
        assertNotEquals(SessionReceiptStore.State.CLOSED,
                owner.readReceipt(EmulatorSessionOwner.Console.DS, GAME_A).state);
        assertFalse("A partially shut-down native core cannot accept a new game",
                open(owner, token, GAME_B).opened);
        assertFalse(owner.resume(token));
        assertFalse(owner.pause(token));
        assertFalse("A failed shutdown remains quarantined until process restart", owner.closeHost(token));
    }

    @Test public void checkpointRequiresPausedOwnedGameAndPauseCreatesAnAutoRecord() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        host.checkpointStore = new CheckpointStore(root.resolve("checkpoints"));
        host.checkpointIdentity = checkpointIdentity(GAME_A);
        host.checkpointCapture = CheckpointStore.Capture.supported(1, new byte[]{1, 2, 3}, new byte[]{4, 5});
        EmulatorSessionOwner.HostToken token = attach(owner, root.resolve("receipts"), EmulatorSessionOwner.Console.GBA, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);

        CheckpointStore.Record manual = owner.createManualCheckpoint(token);
        assertEquals(CheckpointStore.Kind.MANUAL, manual.kind);
        assertEquals(1, host.checkpointCaptures.get());
        assertTrue(owner.resume(token));
        try { owner.createManualCheckpoint(token); fail("Running session capture must be rejected"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("paused")); }
        assertEquals(1, host.checkpointCaptures.get());

        assertTrue(owner.pause(token));
        assertEquals(2, host.checkpointCaptures.get());
        List<CheckpointStore.Record> records = host.checkpointStore.listValid(host.checkpointIdentity);
        assertEquals(1, records.stream().filter(r -> r.kind == CheckpointStore.Kind.MANUAL).count());
        assertEquals(1, records.stream().filter(r -> r.kind == CheckpointStore.Kind.AUTO).count());
    }

    @Test public void historicalRestoreRequiresPausedCanonicalSessionAndSuppressesCanonicalCheckpointing() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        host.checkpointStore = new CheckpointStore(root.resolve("checkpoints"));
        host.checkpointIdentity = checkpointIdentity(GAME_A);
        host.checkpointCapture = CheckpointStore.Capture.supported(1, new byte[]{1, 2, 3}, new byte[]{4, 5});
        host.branchStore = new HistoricalBranchStore(root.resolve("branches"), ignored -> { },
                ignored -> Long.MAX_VALUE, ignored -> { }, ignored -> { });
        host.timelineStore = new ActiveTimelineStore(root.resolve("timelines"), ignored -> { });
        host.restoreDisposition = EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED;
        CheckpointStore.Record historical = host.checkpointStore.create(host.checkpointIdentity,
                host.checkpointCapture, CheckpointStore.Kind.MANUAL);
        EmulatorSessionOwner.HostToken token = attach(owner, root.resolve("receipts"),
                EmulatorSessionOwner.Console.GBA, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        assertTrue(owner.resume(token));
        EmulatorSessionOwner.RestoreResult running = owner.restoreHistoricalCheckpoint(token, historical.id);
        assertEquals(EmulatorSessionOwner.RestoreDisposition.FAILED, running.disposition);
        assertTrue(owner.pause(token));
        host.checkpointCaptures.set(0);

        EmulatorSessionOwner.RestoreResult result = owner.restoreHistoricalCheckpoint(token, historical.id);
        assertEquals(EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED, result.disposition);
        assertNotNull(result.branchId);
        assertTrue(host.events.indexOf("stop-save") < host.events.indexOf("restore-branch"));
        assertEquals(1, host.restores.get());
        try { owner.createManualCheckpoint(token); fail("Branch cannot publish canonical checkpoint metadata"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("branch")); }
        assertTrue(owner.resume(token));
        assertTrue(owner.pause(token));
        assertEquals("No auto checkpoint may be tagged canonical after branch selection", 0,
                host.checkpointCaptures.get());
        assertTrue(host.checkpointStore.listValid(host.checkpointIdentity).stream()
                .allMatch(record -> "canonical".equals(record.branchId)));
    }

    @Test public void failedHistoricalRestoreRetiresCoreAndPreservesAmbiguousHistories() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        host.checkpointStore = new CheckpointStore(root.resolve("checkpoints"));
        host.checkpointIdentity = checkpointIdentity(GAME_A);
        host.checkpointCapture = CheckpointStore.Capture.supported(1, new byte[]{9, 8, 7}, new byte[]{6, 5});
        host.branchStore = new HistoricalBranchStore(root.resolve("branches"), ignored -> { },
                ignored -> Long.MAX_VALUE, ignored -> { }, ignored -> { });
        host.timelineStore = new ActiveTimelineStore(root.resolve("timelines"), ignored -> { });
        host.restoreDisposition = EmulatorSessionOwner.RestoreDisposition.CANONICAL_FALLBACK_PAUSED;
        CheckpointStore.Record historical = host.checkpointStore.create(host.checkpointIdentity,
                host.checkpointCapture, CheckpointStore.Kind.MANUAL);
        EmulatorSessionOwner.HostToken token = attach(owner, root.resolve("receipts"),
                EmulatorSessionOwner.Console.GBA, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);

        EmulatorSessionOwner.RestoreResult result = owner.restoreHistoricalCheckpoint(token, historical.id);
        assertEquals(EmulatorSessionOwner.RestoreDisposition.FAILED, result.disposition);
        assertFalse(Files.exists(root.resolve("branches").resolve("quarantine-" + result.branchId)));
        assertFalse(owner.resume(token));
        assertEquals(ActiveTimelineStore.Classification.AMBIGUOUS,
                host.timelineStore.resolveCold(true, host.checkpointIdentity,
                        new GameSaveStore(root.resolve("canonical").toFile(), ignored -> { }),
                        host.branchStore).classification);
    }

    @Test public void exclusiveOwnerLockPreventsCloseDuringPausedCapture() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        host.checkpointStore = new CheckpointStore(root.resolve("checkpoints"));
        host.checkpointIdentity = new CheckpointStore.Identity("ds", GAME_A, "melonds-libretro-ds",
                "16f127dbb587a73371827ce79689c5d237c4b59b", "f394adbacb5722ee97c1b37c8064da9a25818310",
                "83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30", "arm64-v8a", 1);
        host.checkpointCapture = CheckpointStore.Capture.supported(1, new byte[]{7}, new byte[]{8});
        host.captureEntered = new CountDownLatch(1);
        host.allowCapture = new CountDownLatch(1);
        EmulatorSessionOwner.HostToken token = attach(owner, root.resolve("receipts"), EmulatorSessionOwner.Console.DS, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<CheckpointStore.Record> capture = pool.submit(() -> owner.createManualCheckpoint(token));
            assertTrue(host.captureEntered.await(2, TimeUnit.SECONDS));
            CountDownLatch closeStarted = new CountDownLatch(1);
            Future<Boolean> close = pool.submit(() -> { closeStarted.countDown(); return owner.closeHost(token); });
            assertTrue(closeStarted.await(2, TimeUnit.SECONDS));
            Thread.sleep(100);
            assertFalse("Close waits until the session-owned capture releases the transition lock", close.isDone());
            assertEquals(0, host.unloads.get());
            host.allowCapture.countDown();
            CheckpointStore.Record manual = capture.get(2, TimeUnit.SECONDS);
            assertEquals(CheckpointStore.Kind.MANUAL, manual.kind);
            assertTrue(close.get(2, TimeUnit.SECONDS));
            assertEquals(1, host.unloads.get());
            assertEquals(1, host.checkpointStore.listValid(host.checkpointIdentity).stream()
                    .filter(r -> r.kind == CheckpointStore.Kind.MANUAL).count());
        } finally {
            host.allowCapture.countDown();
            pool.shutdownNow();
        }
    }

    @Test public void identityMismatchAndUnsupportedSerializerDoNotPublish() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        host.checkpointStore = new CheckpointStore(root.resolve("checkpoints"));
        host.checkpointIdentity = checkpointIdentity(GAME_B);
        host.checkpointCapture = CheckpointStore.Capture.supported(1, new byte[]{1}, new byte[]{2});
        EmulatorSessionOwner.HostToken token = attach(owner, root.resolve("receipts"), EmulatorSessionOwner.Console.GBA, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        try { owner.createManualCheckpoint(token); fail("Wrong game identity must be rejected"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("identity")); }
        assertEquals(0, host.checkpointCaptures.get());

        host.checkpointIdentity = checkpointIdentity(GAME_A);
        host.checkpointCapture = CheckpointStore.Capture.unsupported(1, "pinned core has no serializer");
        try { owner.createManualCheckpoint(token); fail("Unsupported serializer must fail closed"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("no serializer")); }
        assertTrue(host.checkpointStore.listValid(host.checkpointIdentity).isEmpty());
    }

    @Test public void failedAutomaticCheckpointDoesNotUndoDurablePauseOrNativeSave() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        host.checkpointStore = new CheckpointStore(root.resolve("checkpoints"), CheckpointStoreTest::sync,
                path -> Long.MAX_VALUE, point -> {
                    if (point == CheckpointStore.FaultPoint.AFTER_TEMP_WRITE) throw new IOException("injected disk error");
                });
        host.checkpointIdentity = checkpointIdentity(GAME_A);
        host.checkpointCapture = CheckpointStore.Capture.supported(1, new byte[]{1}, new byte[]{2});
        EmulatorSessionOwner.HostToken token = attach(owner, root.resolve("receipts"), EmulatorSessionOwner.Console.GBA, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        assertTrue(owner.resume(token));
        assertTrue(owner.pause(token));
        assertEquals(1, host.successfulSaves.get());
        assertTrue(host.checkpointFailure.contains("injected disk error"));
        assertEquals(SessionReceiptStore.State.PAUSED,
                owner.readReceipt(EmulatorSessionOwner.Console.GBA, GAME_A).state);
        assertTrue(owner.resume(token));
    }

    @Test public void quiescedLegacyCloseCreatesAutoCheckpointAndRetriesAfterPausedFailure() throws Exception {
        Path directRoot = temporary.newFolder().toPath();
        EmulatorSessionOwner directOwner = new EmulatorSessionOwner();
        FakeHost directHost = new FakeHost();
        directHost.checkpointStore = new CheckpointStore(directRoot.resolve("checkpoints"));
        directHost.checkpointIdentity = checkpointIdentity(GAME_A);
        directHost.checkpointCapture = CheckpointStore.Capture.supported(1,
                new byte[]{1, 2, 3}, new byte[]{4, 5});
        EmulatorSessionOwner.HostToken directToken = attach(directOwner,
                directRoot.resolve("receipts"), EmulatorSessionOwner.Console.GBA, directHost);
        assertTrue(directOwner.initialize(directToken));
        assertTrue(open(directOwner, directToken, GAME_A).opened);
        assertTrue(directOwner.resume(directToken));
        assertTrue("a clean legacy stop is sufficient to close and checkpoint the host",
                directOwner.closeHost(directToken));
        assertEquals(1, directHost.checkpointCaptures.get());
        assertEquals(1, directHost.checkpointStore.listValid(directHost.checkpointIdentity).stream()
                .filter(record -> record.kind == CheckpointStore.Kind.AUTO).count());

        Path retryRoot = temporary.newFolder().toPath();
        AtomicReference<Boolean> failOnce = new AtomicReference<>(true);
        CheckpointStore retryStore = new CheckpointStore(retryRoot.resolve("checkpoints"),
                CheckpointStoreTest::sync, path -> Long.MAX_VALUE, point -> {
                    if (point == CheckpointStore.FaultPoint.AFTER_TEMP_WRITE &&
                            failOnce.compareAndSet(true, false))
                        throw new IOException("injected first AUTO capture failure");
                });
        EmulatorSessionOwner retryOwner = new EmulatorSessionOwner();
        FakeHost retryHost = new FakeHost();
        retryHost.checkpointStore = retryStore;
        retryHost.checkpointIdentity = checkpointIdentity(GAME_A);
        retryHost.checkpointCapture = CheckpointStore.Capture.supported(1,
                new byte[]{6, 7}, new byte[]{8, 9});
        EmulatorSessionOwner.HostToken retryToken = attach(retryOwner,
                retryRoot.resolve("receipts"), EmulatorSessionOwner.Console.GBA, retryHost);
        assertTrue(retryOwner.initialize(retryToken));
        assertTrue(open(retryOwner, retryToken, GAME_A).opened);
        assertTrue(retryOwner.resume(retryToken));
        assertTrue(retryOwner.pause(retryToken));
        assertEquals("legacy boolean stop remains quiescence-only", null,
                retryOwner.lastStopResult(retryToken).outcome);
        assertEquals(0, retryStore.listValid(retryHost.checkpointIdentity).stream()
                .filter(record -> record.kind == CheckpointStore.Kind.AUTO).count());
        assertTrue("close retries a transient AUTO capture failure after the already paused session",
                retryOwner.closeHost(retryToken));
        assertEquals(2, retryHost.checkpointCaptures.get());
        assertEquals(1, retryStore.listValid(retryHost.checkpointIdentity).stream()
                .filter(record -> record.kind == CheckpointStore.Kind.AUTO).count());
    }

    @Test public void repeatedGameSwitchesKeepManualAndAutomaticRecordsIndependent() throws Exception {
        Path root = temporary.newFolder().toPath();
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        FakeHost host = new FakeHost();
        host.checkpointStore = new CheckpointStore(root.resolve("checkpoints"));
        host.checkpointIdentity = checkpointIdentity(GAME_A);
        host.checkpointCapture = CheckpointStore.Capture.supported(1, new byte[]{1}, new byte[]{2});
        EmulatorSessionOwner.HostToken token = attach(owner, root.resolve("receipts"), EmulatorSessionOwner.Console.GBA, host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner, token, GAME_A).opened);
        CheckpointStore.Record manualA = owner.createManualCheckpoint(token);
        assertTrue(owner.resume(token));
        assertTrue(owner.open(token, GAME_B, new EmulatorSessionOwner.GameLoader() {
            @Override public String loadAndRestore() { host.checkpointIdentity = checkpointIdentity(GAME_B); return null; }
            @Override public void discardFailedLoad() { }
        }).opened);
        CheckpointStore.Record manualB = owner.createManualCheckpoint(token);
        assertTrue(owner.resume(token));
        assertTrue(owner.open(token, GAME_A, new EmulatorSessionOwner.GameLoader() {
            @Override public String loadAndRestore() { host.checkpointIdentity = checkpointIdentity(GAME_A); return null; }
            @Override public void discardFailedLoad() { }
        }).opened);
        assertTrue(owner.resume(token));
        assertTrue(owner.pause(token));

        List<CheckpointStore.Record> gameA = host.checkpointStore.listValid(checkpointIdentity(GAME_A));
        List<CheckpointStore.Record> gameB = host.checkpointStore.listValid(checkpointIdentity(GAME_B));
        assertEquals(manualA.id, gameA.stream().filter(r -> r.kind == CheckpointStore.Kind.MANUAL)
                .findFirst().orElseThrow().id);
        assertEquals(manualB.id, gameB.stream().filter(r -> r.kind == CheckpointStore.Kind.MANUAL)
                .findFirst().orElseThrow().id);
        assertTrue(gameA.stream().anyMatch(r -> r.kind == CheckpointStore.Kind.AUTO));
        assertTrue(gameB.stream().anyMatch(r -> r.kind == CheckpointStore.Kind.AUTO));
        assertFalse(gameA.stream().anyMatch(r -> r.identity.romSha256.equals(GAME_B)));
        assertFalse(gameB.stream().anyMatch(r -> r.identity.romSha256.equals(GAME_A)));
    }

    private EmulatorSessionOwner.HostToken attach(EmulatorSessionOwner owner, Path root,
                                                   EmulatorSessionOwner.Console console, FakeHost host) {
        return owner.attach(console, host, new SessionReceiptStore(root));
    }

    private EmulatorSessionOwner.OpenResult open(EmulatorSessionOwner owner,
                                                  EmulatorSessionOwner.HostToken token, String game) {
        return owner.open(token, game, new EmulatorSessionOwner.GameLoader() {
            @Override public String loadAndRestore() { return null; }
            @Override public void discardFailedLoad() { }
        });
    }

    private static String repeat(char value) {
        char[] bytes = new char[64];
        Arrays.fill(bytes, value);
        return new String(bytes);
    }

    private static CheckpointStore.Identity checkpointIdentity(String gameId) {
        return new CheckpointStore.Identity("gba", gameId, "mgba-libretro",
                "d58ea8a86f30598fbf3958585de3d33028535072", "none",
                "05c9a63ed92b9dee8ac802992d9852c02a03515dd99b42d8b654b03434db4429",
                "arm64-v8a", 1);
    }

    private static final class TerminalHost extends FakeHost {
        final AtomicInteger finalizations = new AtomicInteger();
        VirtualSdGenerationStore.Outcome outcome = VirtualSdGenerationStore.Outcome.COMMITTED;
        boolean cleanupResolved = true;
        boolean retryable;
        @Override public EmulatorSessionOwner.StopResult finalizeStorageBeforeUnload() {
            finalizations.incrementAndGet();
            events.add("finalize-sd");
            return new EmulatorSessionOwner.StopResult(outcome,
                    cleanupResolved && (outcome == VirtualSdGenerationStore.Outcome.COMMITTED ||
                            outcome == VirtualSdGenerationStore.Outcome.UNCHANGED), !retryable);
        }
    }

    private static class FakeHost implements EmulatorSessionOwner.Host {
        final AtomicInteger initializations = new AtomicInteger();
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger stops = new AtomicInteger();
        final AtomicInteger successfulSaves = new AtomicInteger();
        final AtomicInteger unloads = new AtomicInteger();
        final AtomicInteger activeWorkers = new AtomicInteger();
        final AtomicInteger shutdowns = new AtomicInteger();
        final List<String> events = new CopyOnWriteArrayList<>();
        volatile boolean stopResult = true;
        volatile boolean failUnload;
        volatile boolean failShutdown;
        volatile long lastRunToken;
        volatile CountDownLatch startEntered;
        volatile CountDownLatch allowStart;
        volatile CountDownLatch stopEntered;
        volatile CountDownLatch allowStop;
        final AtomicInteger checkpointCaptures = new AtomicInteger();
        volatile CheckpointStore checkpointStore;
        volatile CheckpointStore.Identity checkpointIdentity;
        volatile CheckpointStore.Capture checkpointCapture = CheckpointStore.Capture.unsupported(1, "not configured");
        volatile CountDownLatch captureEntered;
        volatile CountDownLatch allowCapture;
        volatile String checkpointFailure;
        volatile HistoricalBranchStore branchStore;
        volatile ActiveTimelineStore timelineStore;
        volatile EmulatorSessionOwner.RestoreDisposition restoreDisposition =
                EmulatorSessionOwner.RestoreDisposition.FAILED;
        final AtomicInteger restores = new AtomicInteger();

        @Override public boolean initializeCore() {
            initializations.incrementAndGet();
            events.add("initialize");
            return true;
        }

        @Override public boolean stopAndSave() {
            stops.incrementAndGet();
            events.add("stop-save");
            if (stopEntered != null) stopEntered.countDown();
            await(allowStop);
            if (!stopResult) return false;
            if (activeWorkers.get() > 0) activeWorkers.set(0);
            successfulSaves.incrementAndGet();
            return true;
        }

        @Override public boolean startLoops(long runToken) {
            lastRunToken = runToken;
            starts.incrementAndGet();
            events.add("start");
            int count = activeWorkers.incrementAndGet();
            if (count > 1) throw new AssertionError("duplicate worker pair");
            if (startEntered != null) startEntered.countDown();
            await(allowStart);
            return true;
        }

        @Override public void unloadGame() {
            if (failUnload) throw new IllegalStateException("injected native unload failure");
            unloads.incrementAndGet();
            events.add("unload");
            activeWorkers.set(0);
        }

        @Override public void shutdownCore() {
            if (failShutdown) throw new IllegalStateException("injected shutdown failure");
            shutdowns.incrementAndGet();
        }

        @Override public CheckpointStore checkpointStore() { return checkpointStore; }
        @Override public HistoricalBranchStore historicalBranchStore() { return branchStore; }
        @Override public ActiveTimelineStore activeTimelineStore() { return timelineStore; }
        @Override public EmulatorSessionOwner.RestoreDisposition restoreHistoricalBranch(
                HistoricalBranchStore.Branch branch) {
            events.add("restore-branch");
            restores.incrementAndGet();
            return restoreDisposition;
        }
        @Override public CheckpointStore.Identity checkpointIdentity() { return checkpointIdentity; }
        @Override public CheckpointStore.Capture captureCheckpoint() {
            checkpointCaptures.incrementAndGet();
            if (captureEntered != null) captureEntered.countDown();
            await(allowCapture);
            return checkpointCapture;
        }
        @Override public void checkpointFailed(String message) { checkpointFailure = message; }

        private static void await(CountDownLatch latch) {
            if (latch == null) return;
            try {
                if (!latch.await(3, TimeUnit.SECONDS)) throw new AssertionError("transition gate timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new AssertionError(interrupted);
            }
        }
    }

    @Test public void onlyTheRetryButtonCanAdmitAnUnpublishedReadRetry() throws Exception {
        Path root=temporary.newFolder().toPath();
        var owner=new EmulatorSessionOwner();
        var instructions=new java.util.ArrayList<Boolean>();
        var admitted=new java.util.concurrent.atomic.AtomicBoolean();
        var host=new FakeHost(){
            @Override public EmulatorSessionOwner.StopResult stopAndSaveResult(boolean explicitRetry) {
                instructions.add(explicitRetry);
                stopResult=!admitted.get() || explicitRetry;
                if (!stopResult) {
                    stopAndSave();
                    return EmulatorSessionOwner.StopResult.SAVE_READ_UNAVAILABLE;
                }
                return super.stopAndSaveResult();
            }
        };
        var token=attach(owner,root,EmulatorSessionOwner.Console.GBA,host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner,token,GAME_A).opened);
        assertTrue(owner.resume(token));
        // The first ordinary tap is not an explicit retry.
        assertTrue(owner.pauseFromButton(token).saved());
        assertTrue(owner.resume(token));
        instructions.clear();
        admitted.set(true);
        assertTrue(owner.noteSaveFailure(token,host.lastRunToken,true));
        assertTrue(owner.needsPauseRetry(token));
        assertFalse(owner.resume(token));
        assertFalse(owner.pauseWithDetails(token,"background").saved());
        assertFalse(owner.closeHost(token));
        assertEquals(0,host.unloads.get());
        assertTrue(owner.needsPauseRetry(token));
        assertTrue(owner.pauseFromButton(token).saved());
        assertEquals(java.util.List.of(false,false,true),instructions);
        assertFalse(owner.needsPauseRetry(token));
    }

    @Test public void uncertainPublicationReplacesTheDefinitelyUnwrittenStopResult() throws Exception {
        Path root=temporary.newFolder().toPath();
        var owner=new EmulatorSessionOwner();
        var explicitCalls=new AtomicInteger();
        var host=new FakeHost() {
            @Override public EmulatorSessionOwner.StopResult stopAndSaveResult(boolean explicit) {
                if (explicit) explicitCalls.incrementAndGet();
                return explicitCalls.get()==0 ? EmulatorSessionOwner.StopResult.SAVE_READ_UNAVAILABLE :
                        EmulatorSessionOwner.StopResult.SAVE_PUBLICATION_UNCERTAIN;
            }
        };
        var token=attach(owner,root,EmulatorSessionOwner.Console.GBA,host);
        assertTrue(owner.initialize(token));
        assertTrue(open(owner,token,GAME_A).opened);
        assertTrue(owner.resume(token));
        var readRefusal=owner.pauseFromButton(token);
        assertFalse(readRefusal.saved());
        assertEquals(EmulatorSessionOwner.StopWarning.SAVE_READ_UNAVAILABLE,owner.takePauseWarning(readRefusal));
        assertTrue(owner.needsPauseRetry(token));
        var manual=owner.pauseFromButton(token);
        assertFalse(manual.saved());
        assertEquals(EmulatorSessionOwner.StopWarning.SAVE_PUBLICATION_UNCERTAIN,owner.takePauseWarning(manual));
        assertFalse(owner.needsPauseRetry(token));
        assertFalse(owner.pauseFromButton(token).saved());
        assertFalse(owner.closeHost(token));
        assertFalse(owner.resume(token));
        assertEquals(1,explicitCalls.get());
        assertEquals(0,host.unloads.get());
    }
}
