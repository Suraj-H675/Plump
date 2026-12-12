package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.Assert.*;

/** A core may resume its own selector. Only the historical reader understands a pre-selector battery. */
public final class GbaFreshAdmissionTest {
    private static final String A = "a".repeat(64);
    private static final String B = "b".repeat(64);
    private static final String PRIOR = "10353b6c5eb8ace7a7ed1205173554b597b9b76738a2363b69e1de12c40991b6";
    private static final String REBUILT = "f5875696c8157adfc2409df0a0859761e42ddf76033a286fca74196e0e838814";
    private static final String REV = "d58ea8a86f30598fbf3958585de3d33028535072";
    private static final byte[] BATTERY = {9, 2, 6, 5};
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    private static CheckpointStore.Identity game(String rom, String core) {
        return new CheckpointStore.Identity("gba", rom, "mgba-libretro", REV, "none", core, "arm64-v8a", 1);
    }
    private static CheckpointStore.Identity game(String system, String rom, String core) {
        return new CheckpointStore.Identity(system, rom, "mgba-libretro", REV, "none", core, "arm64-v8a", 1);
    }

    @Test public void newGameBoySystemsRequireExactDurableBatteryOwnership() throws Exception {
        for (String system : new String[]{"gb", "gbc"}) {
            Fixture f = new Fixture(temporary.newFolder().toPath());
            var id = game(system, A, REBUILT);
            assertTrue(f.cold(id).mayLoad());
            assertNull(f.timelines.verifiedCanonical(id, f.battery).bytes);
            f.battery.write(A, BATTERY);
            assertTrue(f.timelines.recordDurableSave(id, null, f.battery, BATTERY).committed);
            var before = contents(f.root);
            // New objects have no cache of the prior run. Unmatched identities are refused.
            Fixture freshOwner = new Fixture(f.root);
            assertArrayEquals(BATTERY, freshOwner.cold(id).nativeSave);
            assertFalse(freshOwner.cold(game(system, A, PRIOR)).mayLoad());
            assertFalse(freshOwner.cold(game("gba", A, REBUILT)).mayLoad());
            assertFalse(freshOwner.cold(game(system.equals("gb") ? "gbc" : "gb", A, REBUILT)).mayLoad());
            assertEquals(before, contents(f.root));
        }
    }

    @Test public void idleFlushesPreserveTheLastDistinctBatteryAcrossRestarts() throws Exception {
        for (String system : new String[]{"gba", "gb", "gbc"}) {
            var id = game(system, A, REBUILT);
            Fixture f = new Fixture(temporary.newFolder().toPath());
            assertTrue(f.cold(id).mayLoad());
            byte[] latest = {9, 2, 6, 6};
            f.timelines.flushNativeIfChanged(id, null, f.battery, BATTERY);
            f.timelines.flushNativeIfChanged(id, null, f.battery, latest);
            Fixture reopened = new Fixture(f.root);
            assertArrayEquals(latest, reopened.cold(id).nativeSave);
            var before = contents(f.root);
            for (int tick = 0; tick < 3; tick++)
                reopened.timelines.flushNativeIfChanged(id, null, reopened.battery, latest.clone());
            assertEquals(before, contents(f.root));
            assertEquals(2, reopened.battery.load(A).generation);

            // Damage the latest generation. The old one remains available as evidence,
            // but neither that fallback nor the live snapshot authorizes a new write.
            Files.write(f.root.resolve("native-saves/" + A + ".0.sav"), new byte[]{0});
            assertArrayEquals(BATTERY, reopened.battery.load(A).bytes);
            var damaged = contents(f.root);
            assertThrows(IOException.class, () ->
                    reopened.timelines.flushNativeIfChanged(id, null, reopened.battery, latest));
            assertEquals(damaged, contents(f.root));
        }
    }

    @Test public void idleBranchFlushVerifiesOwnershipAndRepairsMissingHistory() throws Exception {
        Fixture f = new Fixture(temporary.newFolder().toPath());
        var id = game(A, REBUILT);
        assertTrue(f.cold(id).mayLoad());
        f.timelines.flushNativeIfChanged(id, null, f.battery, BATTERY);
        var point = f.checkpoints.create(id, CheckpointStore.Capture.supported(1, new byte[128], BATTERY),
                CheckpointStore.Kind.MANUAL);
        var branch = f.branches.create(f.checkpoints, point.id, id);
        assertTrue(f.timelines.selectBranch(id, f.branches, branch).committed);
        var before = contents(f.root);
        f.timelines.flushNativeIfChanged(id, branch.id, branch.saves, BATTERY.clone());
        assertThrows(IOException.class, () -> f.timelines.flushNativeIfChanged(id, null, f.battery, BATTERY));
        assertEquals(before, contents(f.root));
        Files.delete(branch.journalDirectory.resolve(A + ".history"));
        f.timelines.flushNativeIfChanged(id, branch.id, branch.saves, BATTERY);
        assertEquals(2, branch.saves.snapshotForPromotion(A).generation);
        assertEquals(1, f.battery.load(A).generation);
    }

    @Test public void pauseDuringPeriodicSaveLetsTheSelectorCommitBeforeStopping() throws Exception {
        Fixture f = new Fixture(temporary.newFolder().toPath());
        var id = game(A, REBUILT);
        assertTrue(f.cold(id).mayLoad());
        f.timelines.flushNativeIfChanged(id, null, f.battery, BATTERY);

        var published = new CountDownLatch(1);
        var journal = new GameSaveStore(f.battery.storageDirectory(), d -> {}, point -> {
            if (point == GameSaveStore.WritePoint.AFTER_RECORD_MOVE) {
                published.countDown();
                LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(5));
                assertFalse("pause interrupted the save writer", Thread.currentThread().isInterrupted());
            }
        });
        byte[] latest = {7, 8, 9, 0};
        var periodic = new FutureTask<Void>(() -> {
            f.timelines.flushNativeIfChanged(id, null, journal, latest);
            return null;
        });
        Thread core = new Thread(periodic);
        core.start();
        try {
            assertTrue(published.await(5, TimeUnit.SECONDS));
            assertTrue(GameplayThreads.joinCore(core));
            assertFalse("join returned while the save was active", core.isAlive());
            periodic.get(1, TimeUnit.SECONDS);
        } finally {
            LockSupport.unpark(core);
            core.join(2000);
        }
        f.timelines.flushNativeIfChanged(id, null, f.battery, latest);
        var cold = new Fixture(f.root).cold(id);
        assertTrue(cold.mayLoad());
        assertEquals(2, cold.nativeGeneration);
        assertArrayEquals(latest, cold.nativeSave);
    }

    @Test public void interruptedJournalPublicationCannotBeMistakenForAnIdleFlush() throws Exception {
        Fixture f = new Fixture(temporary.newFolder().toPath());
        var id = game(A, REBUILT);
        assertTrue(f.cold(id).mayLoad());
        f.timelines.flushNativeIfChanged(id, null, f.battery, BATTERY);
        var interrupted = new GameSaveStore(f.battery.storageDirectory(), d -> {}, p -> {
            if (p == GameSaveStore.WritePoint.AFTER_RECORD_MOVE) throw new IOException("cut");
        });
        byte[] latest = {1, 2, 3, 4};
        assertThrows(IOException.class, () -> f.timelines.flushNativeIfChanged(id, null, interrupted, latest));
        assertArrayEquals(latest, f.battery.load(A).bytes);
        var before = contents(f.root);
        Fixture reopened = new Fixture(f.root);
        assertFalse(reopened.cold(id).mayLoad());
        assertThrows(IOException.class, () -> reopened.timelines.flushNativeIfChanged(id, null, reopened.battery, latest));
        assertEquals(before, contents(f.root));
    }

    @Test public void olderGbaLabelsCannotConferGameBoyOrColorOwnership() throws Exception {
        for (String system : new String[]{"gb", "gbc"}) {
            Fixture f = new Fixture(temporary.newFolder().toPath());
            var id = game(system, A, PRIOR);
            f.receipts.publish(SessionReceiptStore.Console.GBA, A, SessionReceiptStore.State.CLOSED);
            var before = contents(f.root);
            assertNotNull(f.timelines.mgbaReplacementBlocker(id, f.battery, f.branches, f.checkpoints, f.receipts));
            assertFalse(f.cold(id).mayLoad());
            assertEquals(before, contents(f.root));
            Fixture anonymous = new Fixture(temporary.newFolder().toPath());
            anonymous.battery.write(A, BATTERY);
            before = contents(anonymous.root);
            assertFalse(anonymous.cold(id).mayLoad());
            assertEquals(before, contents(anonymous.root));
        }
    }

    @Test public void batterylessGameCanReopenItsOwnEmptySelectorButNeverAdoptAnOrphan() throws Exception {
        Fixture f = new Fixture(temporary.newFolder().toPath());
        var id = game("gb", A, REBUILT);
        assertTrue(f.cold(id).mayLoad());
        f.receipts.publish(SessionReceiptStore.Console.GB, A, SessionReceiptStore.State.CLOSED);
        Fixture reopen = new Fixture(f.root);
        assertEquals(0, reopen.timelines.verifiedCanonical(id, f.battery).generation);
        assertTrue(reopen.cold(id).mayLoad());
        f.battery.write(A, BATTERY);
        var before = contents(f.root);
        assertThrows(IOException.class, () -> reopen.timelines.verifiedCanonical(id, f.battery));
        assertFalse(reopen.cold(id).mayLoad());
        assertEquals(before, contents(f.root));
    }

    private static Map<String,String> contents(Path root) throws IOException {
        Map<String,String> result = new TreeMap<>();
        try (var paths = Files.walk(root)) {
            for (Path p : (Iterable<Path>)paths::iterator)
                result.put(root.relativize(p).toString(), Files.isDirectory(p) ? "dir" :
                        ActiveTimelineStore.sha256(Files.readAllBytes(p)));
        }
        return result;
    }
    private static final class Fixture {
        final Path root;
        final GameSaveStore battery;
        final HistoricalBranchStore branches;
        final CheckpointStore checkpoints;
        final SessionReceiptStore receipts;
        final ActiveTimelineStore timelines;
        int prepares;
        Fixture(Path path) throws IOException {
            root = path;
            battery = new GameSaveStore(path.resolve("native-saves").toFile(), d -> {});
            branches = new HistoricalBranchStore(path.resolve("historical-branches"), d -> {},
                    d -> Long.MAX_VALUE, d -> {}, p -> {});
            checkpoints = new CheckpointStore(path.resolve("checkpoints"), d -> {}, d -> Long.MAX_VALUE, p -> {});
            receipts = new SessionReceiptStore(path.resolve("session-receipts"));
            timelines = new ActiveTimelineStore(path.resolve("active-timelines"), d -> {}, p -> {
                if (p == ActiveTimelineStore.FaultPoint.BEFORE_PREPARE) prepares++;
            });
        }
        ActiveTimelineStore.Resolution cold(CheckpointStore.Identity game) {
            return timelines.resolveCold(true, game, battery, branches, checkpoints, receipts);
        }
    }

    @Test public void unregisteredReadersCannotClaimFreshOrPreSelectorBatteries() throws Exception {
        for (String system : new String[]{"gb", "gbc", "gba", "ds"}) {
            String foreignCore = system.equals("ds") ? "mgba-libretro" : "melonds-libretro-ds";
            for (String core : new String[]{"unregistered", foreignCore}) {
                var id = new CheckpointStore.Identity(system, A, core, REV, "none", PRIOR, "arm64-v8a", 1);
                Fixture f = new Fixture(temporary.newFolder().toPath());
                var empty = contents(f.root);
                assertNotNull(system.equals("ds")
                        ? f.timelines.dsReplacementBlocker(id, f.battery, f.branches, f.checkpoints, f.receipts)
                        : f.timelines.mgbaReplacementBlocker(id, f.battery, f.branches, f.checkpoints, f.receipts));
                assertFalse(f.cold(id).mayLoad());
                assertEquals(empty, contents(f.root));

                f.battery.write(A, BATTERY);
                var before = contents(f.root);
                var boot = f.cold(id);
                assertFalse(boot.mayLoad());
                assertNull(boot.nativeSave);
                assertThrows(IOException.class, () -> f.timelines.inspectCanonicalRecovery(id, f.battery));
                assertThrows(IOException.class, () -> f.timelines.selectCanonical(id, f.battery));
                assertThrows(IOException.class, () -> f.timelines.recoverCanonical(id, f.battery));
                assertEquals(0, f.prepares);
                assertEquals(before, contents(f.root));
            }
        }
    }

    @Test public void matchingBranchDoesNotGiveAnUnregisteredReaderOwnership() throws Exception {
        var id = new CheckpointStore.Identity("gb", A, "unregistered", REV, "none", REBUILT, "arm64-v8a", 1);
        Fixture f = new Fixture(temporary.newFolder().toPath());
        var source = f.checkpoints.create(id, CheckpointStore.Capture.supported(1, new byte[128], BATTERY),
                CheckpointStore.Kind.MANUAL);
        var branch = f.branches.create(f.checkpoints, source.id, id);
        var before = contents(f.root);
        assertThrows(IOException.class, () -> f.timelines.selectBranch(id, f.branches, branch));
        assertThrows(IOException.class, () -> f.timelines.recoverBranch(id, f.branches, branch));
        assertEquals(0, f.prepares);
        assertEquals(before, contents(f.root));
    }

    @Test public void previouslyRecordedUnknownCoreRemainsEvidenceNotAuthority() throws Exception {
        Fixture f = new Fixture(temporary.newFolder().toPath());
        var registered = game("gb", A, REBUILT);
        assertTrue(f.cold(registered).mayLoad());
        f.battery.write(A, BATTERY);
        assertTrue(f.timelines.recordDurableSave(registered, null, f.battery, BATTERY).committed);

        // Simulate two intact generations written by a reader this build doesn't support.
        var id = new CheckpointStore.Identity("gb", A, "unregistered", REV, "none", REBUILT, "arm64-v8a", 1);
        for (int slot = 0; slot < 2; slot++) {
            Path file = f.root.resolve("active-timelines/gb-" + A + "." + slot + ".timeline");
            String record = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            String body = record.substring(0, record.indexOf("selector_sha256="))
                    .replace("core_id=mgba-libretro", "core_id=" + id.coreId);
            String hash = ActiveTimelineStore.sha256(body.getBytes(StandardCharsets.UTF_8));
            Files.write(file, (body + "selector_sha256=" + hash + "\n").getBytes(StandardCharsets.UTF_8));
        }
        var before = contents(f.root);
        var result = f.timelines.resolveExisting(id, f.battery, f.branches);
        assertEquals(ActiveTimelineStore.Classification.CORE_BUILD_REVIEW_REQUIRED, result.classification);
        assertNull(result.nativeSave);
        assertThrows(IOException.class, () -> f.timelines.assertWritable(id, null, f.battery));
        f.timelines.markAmbiguous(id);
        assertFalse(f.cold(registered).mayLoad());
        assertThrows(IOException.class, () -> f.timelines.recoverCanonical(registered, f.battery));
        assertEquals(before, contents(f.root));
    }

    @Test public void rebuiltGbaCannotClaimUnownedBatteryThroughColdOrExplicitSelection() throws Exception {
        Fixture f = new Fixture(temporary.newFolder().toPath());
        var id = game(A, REBUILT);
        f.battery.write(A, BATTERY);
        Map<String,String> before = contents(f.root);
        // Old MainActivity used this short call. Cut before the first selector write,
        // independently of result classification or of a subsequent disk error.
        boolean[] attempted = {false};
        var cut = new ActiveTimelineStore(f.root.resolve("active-timelines"), d -> {}, p -> {
            if (p == ActiveTimelineStore.FaultPoint.BEFORE_PREPARE) {
                attempted[0] = true;
                throw new IOException("fixture cut");
            }
        });
        assertFalse(cut.resolveCold(true, id, f.battery, f.branches).mayLoad());
        assertFalse("unattributed GBA journal reached BEFORE_PREPARE", attempted[0]);
        assertFalse(f.cold(id).mayLoad());
        assertThrows(IOException.class, () -> f.timelines.inspectCanonicalRecovery(id, f.battery));
        assertThrows(IOException.class, () -> f.timelines.selectCanonical(id, f.battery));
        assertThrows(IOException.class, () -> f.timelines.prepareCanonical(id, f.battery));
        assertThrows(IOException.class, () -> f.timelines.recoverCanonical(id, f.battery));
        assertEquals(0, f.prepares);
        assertEquals(before, contents(f.root));
    }

    @Test public void exactHistoricalReaderCanKeepItsLegacyBatteryButCannotGuessOnConflictingEvidence() throws Exception {
        Fixture f = new Fixture(temporary.newFolder().toPath());
        f.battery.write(A, BATTERY);
        f.receipts.publish(SessionReceiptStore.Console.GBA, A, SessionReceiptStore.State.CLOSED);
        var before = contents(f.root);
        // Copying the old digest to a different ABI, revision or serializer profile does not inherit its exception.
        for (var altered : new CheckpointStore.Identity[]{
                new CheckpointStore.Identity("gba", A, "mgba-libretro", REV, "none", PRIOR, "x86_64", 1),
                new CheckpointStore.Identity("gba", A, "mgba-libretro", REV, "none", PRIOR, "arm64-v8a", 2),
                new CheckpointStore.Identity("gba", A, "mgba-libretro", "0".repeat(40), "none", PRIOR, "arm64-v8a", 1)}) {
            assertFalse(f.cold(altered).mayLoad());
        }
        assertEquals(before, contents(f.root));
        Path pending = Files.write(f.root.resolve("native-saves").resolve(A + ".12.pending"), new byte[]{8});
        assertFalse(f.cold(game(A, PRIOR)).mayLoad());
        assertEquals(0, f.prepares);
        Files.delete(pending); // Remove only this test's injected crash remnant.
        assertArrayEquals(BATTERY, f.cold(game(A, PRIOR)).nativeSave);
        before = contents(f.root);
        assertFalse(f.cold(game(A, REBUILT)).mayLoad());
        assertThrows(IOException.class, () -> f.timelines.recoverCanonical(game(A, REBUILT), f.battery));
        assertEquals(before, contents(f.root));
    }

    @Test public void onlyCompleteAndEmptyInventoryCanBootstrapRebuiltGba() throws Exception {
        for (String remnant : new String[]{"battery-pending", "battery-corrupt", "receipt", "receipt-tmp",
                "checkpoint", "branch", "branch-pending", "selector-torn", "selector-temp", "promotion", "archive"}) {
            Fixture f = new Fixture(temporary.newFolder().toPath());
            var id = game(A, REBUILT);
            switch (remnant) {
                case "battery-pending": Files.write(f.root.resolve("native-saves").resolve(A + ".42.pending"), BATTERY); break;
                case "battery-corrupt": Files.write(f.root.resolve("native-saves").resolve(A + ".0.sav"), BATTERY); break;
                case "receipt": f.receipts.publish(SessionReceiptStore.Console.GBA, A, SessionReceiptStore.State.CLOSED); break;
                case "receipt-tmp": Files.write(Files.createDirectory(f.root.resolve("session-receipts"))
                        .resolve("gba-" + A + ".0.tmp-42"), BATTERY); break;
                case "checkpoint": case "branch":
                    var old = game(A, PRIOR);
                    var record = f.checkpoints.create(old, CheckpointStore.Capture.supported(1, new byte[128],
                            BATTERY), CheckpointStore.Kind.MANUAL);
                    if (remnant.equals("branch")) f.branches.create(f.checkpoints, record.id, old);
                    break;
                case "branch-pending": Files.createDirectories(f.root.resolve(
                        "historical-branches/.pending-00000000-0000-0000-0000-000000000001")); break;
                case "selector-torn": Files.write(Files.createDirectory(f.root.resolve("active-timelines"))
                        .resolve("gba-" + A + ".0.timeline"), BATTERY); break;
                case "selector-temp": Files.write(Files.createDirectory(f.root.resolve("active-timelines"))
                        .resolve("gba-" + A + ".0.timeline.tmp-00000000-0000-0000-0000-000000000001"), BATTERY); break;
                case "promotion": Files.createDirectories(f.root.resolve("active-timelines/native-save-promotions/gba-" + A)); break;
                case "archive": Files.createDirectories(f.root.resolve(
                        "active-timelines/recovery-evidence/00000000-0000-0000-0000-000000000001")); break;
                default: throw new AssertionError();
            }
            var before = contents(f.root);
            assertNotNull(remnant, f.timelines.mgbaReplacementBlocker(id, f.battery, f.branches, f.checkpoints, f.receipts));
            assertFalse(remnant, f.cold(id).mayLoad());
            assertThrows(remnant, IOException.class, () -> f.timelines.recoverCanonical(id, f.battery));
            assertEquals(remnant, 0, f.prepares);
            assertEquals(remnant, before, contents(f.root));
        }
        Fixture f = new Fixture(temporary.newFolder().toPath());
        var id = game(A, REBUILT);
        // Other known titles or the other console's lifecycle record do not claim this cartridge.
        f.receipts.publish(SessionReceiptStore.Console.GBA, B, SessionReceiptStore.State.CLOSED);
        f.receipts.publish(SessionReceiptStore.Console.DS, A, SessionReceiptStore.State.PAUSED);
        var before = contents(f.root);
        assertFalse(f.timelines.resolveCold(true, id, f.battery, f.branches).mayLoad());
        assertNull(f.timelines.mgbaReplacementBlocker(id, f.battery, f.branches, f.checkpoints, f.receipts));
        assertEquals(before, contents(f.root));
        assertTrue(f.cold(id).mayLoad());
        f.battery.write(A, BATTERY);
        assertTrue(f.timelines.recordDurableSave(id, null, f.battery, BATTERY).committed);
        before = contents(f.root);
        assertArrayEquals(BATTERY, f.timelines.resolveCold(true, id, f.battery, f.branches).nativeSave);
        assertEquals(before, contents(f.root));
    }

    @Test public void onlyTheVerifiedCanonicalGenerationCanReturnFromARebuiltGbaBranch() throws Exception {
        Fixture f = new Fixture(temporary.newFolder().toPath());
        var id = game(A, REBUILT);
        assertTrue(f.cold(id).mayLoad());
        f.battery.write(A, BATTERY);
        assertTrue(f.timelines.recordDurableSave(id, null, f.battery, BATTERY).committed);
        var record = f.checkpoints.create(id, CheckpointStore.Capture.supported(1, new byte[128],
                new byte[]{12, 3, 4}), CheckpointStore.Kind.MANUAL);
        var branch = f.branches.create(f.checkpoints, record.id, id);
        assertTrue(f.timelines.selectBranch(id, f.branches, branch).committed);
        assertArrayEquals(BATTERY, f.timelines.inspectCanonicalRecovery(id, f.battery).bytes);
        var before = contents(f.root);
        assertFalse(f.cold(game(A, PRIOR)).mayLoad());
        assertThrows(IOException.class, () -> f.timelines.recoverCanonical(game(A, PRIOR), f.battery));
        assertEquals(before, contents(f.root));
        assertTrue(f.timelines.recoverCanonical(id, f.battery).committed);
        assertArrayEquals(BATTERY, f.cold(id).nativeSave);
        f.battery.write(A, new byte[]{0, 1}); // A new generation with no matching owner record.
        before = contents(f.root);
        assertFalse(f.cold(id).mayLoad());
        assertThrows(IOException.class, () -> f.timelines.recoverCanonical(id, f.battery));
        assertEquals(before, contents(f.root));
    }

    /** Real owner transition and stores, fake native boundary. Only successful admission reaches dispatch. */
    private static final class Playing implements EmulatorSessionOwner.Host {
        final Fixture fixture;
        final EmulatorSessionOwner owner = new EmulatorSessionOwner();
        final EmulatorSessionOwner.HostToken token;
        String resident;
        int dispatches, stops, unloads, discards;
        long run;
        Runnable retiring = () -> {};
        byte[] loaded;
        Playing(Fixture f) {
            fixture = f;
            token = owner.attach(EmulatorSessionOwner.Console.GBA, this, f.receipts);
            assertTrue(owner.initialize(token));
        }
        boolean open(String rom) {
            var id = game(rom, REBUILT);
            return owner.open(token, rom, new EmulatorSessionOwner.GameLoader() {
                @Override public String replacementBlocker() {
                    return fixture.timelines.mgbaReplacementBlocker(id, fixture.battery, fixture.branches,
                            fixture.checkpoints, fixture.receipts);
                }
                @Override public String loadAndRestore() {
                    var resolved = fixture.cold(id);
                    if (!resolved.mayLoad()) return resolved.detail;
                    resident = rom;
                    loaded = resolved.nativeSave;
                    dispatches++;
                    return null;
                }
                @Override public void discardFailedLoad() { discards++; }
            }).opened;
        }
        @Override public boolean initializeCore() { return true; }
        @Override public boolean stopAndSave() { stops++; return true; }
        @Override public boolean startLoops(long runToken) { run = runToken; return true; }
        @Override public void unloadGame() { unloads++; resident = null; retiring.run(); }
        @Override public void shutdownCore() {}
    }

    @Test public void rejectingIncomingGbaPreservesPausedOrRunningGameAndAcceptsRealSameCoreSwitches() throws Exception {
        for (boolean running : new boolean[]{false, true}) {
            Fixture f = new Fixture(temporary.newFolder().toPath());
            Playing h = new Playing(f);
            assertTrue(h.open(A));
            f.battery.write(A, BATTERY);
            assertTrue(f.timelines.recordDurableSave(game(A, REBUILT), null, f.battery, BATTERY).committed);
            if (running) assertTrue(h.owner.resume(h.token));
            Path cut = Files.write(f.root.resolve("native-saves").resolve(B + ".42.pending"), new byte[]{15});
            var before = contents(f.root);
            assertFalse(h.open(B));
            assertEquals(A, h.resident);
            assertEquals(before, contents(f.root));
            assertEquals(0, h.stops + h.unloads + h.discards);
            assertEquals(1, h.dispatches);
            if (running) assertTrue(h.owner.isCurrentRun(h.token, h.run));
            Files.delete(cut); // Only this synthetic case's incoming remnant.
            assertTrue(h.open(B));
            assertTrue(h.open(A));
            assertArrayEquals(BATTERY, h.loaded);
            assertEquals(3, h.dispatches);
            // Reselecting the same title must use the final saved generation, not the preview's bytes.
            h.retiring = () -> {
                try {
                    byte[] latest = {6, 2, 6};
                    f.battery.write(A, latest);
                    assertTrue(f.timelines.recordDurableSave(game(A, REBUILT), null, f.battery, latest).committed);
                } catch (IOException e) { throw new AssertionError(e); }
            };
            assertTrue(h.open(A));
            assertArrayEquals(new byte[]{6, 2, 6}, h.loaded);
            h.retiring = () -> {};
            assertTrue(h.owner.closeHost(h.token));
        }
    }

    @Test public void incomingMutationAfterPreviewIsRefusedBeforeCartridgeDispatch() throws Exception {
        Fixture f = new Fixture(temporary.newFolder().toPath());
        Playing h = new Playing(f);
        assertTrue(h.open(A));
        h.retiring = () -> {
            try { f.receipts.publish(SessionReceiptStore.Console.GBA, B, SessionReceiptStore.State.CLOSED); }
            catch (IOException e) { throw new AssertionError(e); }
        };
        assertFalse(h.open(B));
        assertEquals(1, h.dispatches);
        assertEquals(1, h.unloads);
        assertEquals(SessionReceiptStore.State.CLOSED, f.receipts.read(SessionReceiptStore.Console.GBA, A).state);
        assertEquals(SessionReceiptStore.State.CLOSED, f.receipts.read(SessionReceiptStore.Console.GBA, B).state);
        assertFalse(f.timelines.resolveExisting(game(B, REBUILT), f.battery, f.branches).mayLoad());
    }
}
