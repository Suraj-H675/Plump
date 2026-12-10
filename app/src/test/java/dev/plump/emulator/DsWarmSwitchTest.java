package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** Real transition owner and app-private stores; no ROM, native engine, or device. */
public final class DsWarmSwitchTest {
    private static final String A = E4PCheckpointHostProbe.ROM, B = "c".repeat(64);
    private static final String CORE = "cb98ff868f469a2c6c0637446f0ab4f0b221154ddad949a26250ad4938fb0990";
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    private interface AtUnload { void run() throws IOException; }

    private static final class Session extends E4PCheckpointHostProbe.Host {
        final EmulatorSessionOwner owner = new EmulatorSessionOwner();
        final EmulatorSessionOwner.HostToken token;
        int stops, finalizations, unloads, dispatches, discards;
        long run;
        String resident;
        byte[] lastBattery;
        AtUnload onUnload = () -> {};

        Session(Path root) throws IOException {
            super(root);
            token = owner.attach(EmulatorSessionOwner.Console.DS, this, receipts);
            assertTrue(owner.initialize(token));
        }
        CheckpointStore.Identity target(String rom) {
            return new CheckpointStore.Identity("ds", rom, "melonds-libretro-ds",
                    DsCheckpointPair.REVISION, DsCheckpointPair.FRONTEND, CORE, "arm64-v8a", 1);
        }
        EmulatorSessionOwner.OpenResult open(String rom) {
            identity = target(rom);
            return owner.open(token, rom, loader());
        }
        void store(String rom, byte[] bytes) throws IOException {
            canonical.write(rom, bytes);
            assertTrue(timelines.recordDurableSave(target(rom), null, canonical, bytes).committed);
        }
        SessionReceiptStore.State state(String rom) {
            return receipts.read(SessionReceiptStore.Console.DS, rom).state;
        }
        @Override public boolean stopAndSave() { stops++; return true; }
        @Override public EmulatorSessionOwner.StopResult finalizeStorageBeforeUnload() {
            finalizations++;
            return EmulatorSessionOwner.StopResult.legacy(true);
        }
        @Override public void unloadGame() {
            unloads++; resident = null;
            try { onUnload.run(); } catch (IOException e) { throw new AssertionError(e); }
        }
        @Override public boolean startLoops(long token) { run = token; return resident != null; }
        @Override public void discardCoherentCore() { discards++; }
        @Override public boolean reopenCoherentTimeline(HistoricalBranchStore.Branch branch,
                                                       byte[] nativeSave, byte[] machineState) {
            assertNull(machineState);
            resident = identity.romSha256; dispatches++;
            lastBattery = nativeSave == null ? null : nativeSave.clone();
            return true;
        }
    }

    private static Map<String,String> contents(Path root) throws IOException {
        Map<String,String> result = new TreeMap<>();
        try (Stream<Path> stream = Files.walk(root)) {
            for (Path p : (Iterable<Path>) stream::iterator)
                result.put(root.relativize(p).toString(), Files.isDirectory(p) ? "dir" :
                        ActiveTimelineStore.sha256(Files.readAllBytes(p)));
        }
        return result;
    }

    @Test public void rejectedTargetKeepsRunningGameTokenBytesAndExactReceipts() throws Exception {
        Session h = new Session(temporary.newFolder().toPath());
        assertTrue(h.open(A).opened);
        h.store(A, new byte[]{3, 5});
        assertTrue(h.owner.resume(h.token));
        Path cut = h.files.resolve("nds-native-saves").resolve(B + ".42.pending");
        Files.write(cut, new byte[]{7});
        var before = contents(h.files);
        assertFalse(h.open(B).opened);
        assertEquals(before, contents(h.files));
        assertTrue(h.owner.isCurrentRun(h.token, h.run));
        assertEquals(A, h.resident);
        assertEquals(0, h.stops + h.finalizations + h.unloads + h.discards);
        assertEquals(1, h.dispatches);
    }

    @Test public void freshPreviewDoesNotPublishAndColdLoadRechecksAfterRetirement() throws Exception {
        Session h = new Session(temporary.newFolder().toPath());
        assertTrue(h.open(A).opened);
        h.store(A, new byte[]{11});
        Path cut = h.files.resolve("nds-native-saves").resolve(B + ".42.pending");
        h.onUnload = () -> {
            assertEquals(ActiveTimelineStore.Classification.MISSING_POINTER,
                    h.timelines.resolveExisting(h.target(B), h.canonical, h.branches).classification);
            Files.write(cut, new byte[]{17}); // New evidence after the otherwise successful preview.
        };
        assertFalse(h.open(B).opened);
        assertEquals(SessionReceiptStore.State.CLOSED, h.state(A)); // Old game was already retired.
        assertEquals(SessionReceiptStore.State.UNKNOWN, h.state(B));
        assertArrayEquals(new byte[]{11}, h.canonical.load(A).bytes);
        assertArrayEquals(new byte[]{17}, Files.readAllBytes(cut));
        assertEquals(ActiveTimelineStore.Classification.MISSING_POINTER,
                h.timelines.resolveExisting(h.target(B), h.canonical, h.branches).classification);
        assertEquals(1, h.dispatches);
    }

    @Test public void supportedSwitchAndSameTitleReopenUseFinalSavedGeneration() throws Exception {
        Session h = new Session(temporary.newFolder().toPath());
        assertTrue(h.open(A).opened);
        assertTrue(h.open(B).opened); // Truly fresh B.
        h.store(B, new byte[]{2});
        assertTrue(h.open(A).opened); // Same pinned core and existing A.
        assertTrue(h.open(B).opened);
        assertArrayEquals(new byte[]{2}, h.lastBattery);
        h.onUnload = () -> h.store(B, new byte[]{9}); // B's last flush before B reopens.
        assertTrue(h.open(B).opened);
        assertEquals(B, h.resident);
        assertArrayEquals(new byte[]{9}, h.lastBattery);
        assertEquals(SessionReceiptStore.State.CLOSED, h.state(A));
        assertEquals(SessionReceiptStore.State.PAUSED, h.state(B));
        assertEquals(5, h.dispatches);
        h.onUnload = () -> {};
        assertTrue(h.owner.closeHost(h.token));
    }

    @Test public void reselectingBrokenActiveTitleDoesNotCloseIt() throws Exception {
        Session h = new Session(temporary.newFolder().toPath());
        assertTrue(h.open(A).opened);
        h.store(A, new byte[]{3});
        h.canonical.write(A, new byte[]{99}); // Not the generation bound to the current selector.
        var before = contents(h.files);
        assertFalse(h.open(A).opened);
        assertEquals(before, contents(h.files));
        assertEquals(A, h.resident);
        assertEquals(SessionReceiptStore.State.PAUSED, h.state(A));
        assertEquals(0, h.stops + h.finalizations + h.unloads + h.discards);
        assertEquals(1, h.dispatches);
    }

    @Test public void missingHistoricalDirectoriesAreNotRecreatedByInspection() throws Exception {
        Session h = new Session(temporary.newFolder().toPath());
        assertTrue(h.open(A).opened);
        var id = h.target(B);
        var checkpoint = h.checkpoints.create(id, CheckpointStore.Capture.supported(1,
                new byte[8192], new byte[]{1, 3}), CheckpointStore.Kind.MANUAL);
        var branch = h.branches.create(h.checkpoints, checkpoint.id, id);
        assertTrue(h.timelines.selectBranch(id, h.branches, branch).committed);
        var intact = contents(h.files);
        assertNull(h.timelines.dsReplacementBlocker(id, h.canonical, h.branches, h.checkpoints, h.receipts));
        assertEquals(intact, contents(h.files));
        Path root = h.files.resolve("historical-branches");
        Files.move(root, h.root.resolve("retained")); // Simulate a missing branch root.
        var before = contents(h.files);
        assertFalse(h.open(B).opened);
        assertEquals(before, contents(h.files));
        assertEquals(A, h.resident);
        assertEquals(0, h.unloads);
        Path missing = h.root.resolve("missing-journal");
        assertThrows(IOException.class, () -> GameSaveStore.openExisting(missing.toFile(), dir -> {}));
        assertFalse(Files.exists(missing));
    }
}
