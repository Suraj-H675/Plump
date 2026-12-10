package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** Exercise the real owner and stores, substituting only the native callback. */
public final class DsCanonicalReturnTest {
    @Rule public final TemporaryFolder temporary = new TemporaryFolder();
    private static final String ROM = E4PCheckpointHostProbe.ROM;
    private static final byte[] BATTERY = bytes(11), CHANGED = bytes(19);

    private static byte[] bytes(int value) {
        byte[] b = new byte[256];
        Arrays.fill(b, (byte) value);
        return b;
    }

    private static final class Host extends E4PCheckpointHostProbe.Host {
        final List<byte[]> dispatched = new ArrayList<>();
        interface BeforeReturn { void run() throws IOException; }
        BeforeReturn beforeReturn = () -> { };
        BeforeReturn afterFailedReopen = () -> { };
        boolean failAfterChange;
        Host(Path path) throws IOException {
            super(path);
            identity = new CheckpointStore.Identity("ds", ROM, "melonds-libretro-ds", DsCheckpointPair.REVISION,
                    DsCheckpointPair.FRONTEND, DsCheckpointPair.CORE, "arm64-v8a", 1);
        }
        @Override public boolean coherentCheckpointAvailable() { return true; }
        @Override public void discardCoherentCore() { }
        @Override public boolean reopenCoherentTimeline(HistoricalBranchStore.Branch b, byte[] n, byte[] m) {
            assertNull(b);
            assertNull(m); // Returning to canonical must never restore a historical machine.
            dispatched.add(n.clone());
            if (failAfterChange) {
                failAfterChange = false;
                try { canonical.write(ROM, CHANGED); afterFailedReopen.run(); }
                catch (IOException failure) { throw new AssertionError(failure); }
                return false;
            }
            return true;
        }
    }

    private static HistoricalBranchStore.Branch enterBranch(Host h, boolean canonicalRecorded) throws IOException {
        if (canonicalRecorded) {
            assertTrue(h.timelines.resolveCold(true, h.identity, h.canonical, h.branches, h.checkpoints, h.receipts).mayLoad());
            h.timelines.assertWritable(h.identity, null, h.canonical);
        }
        h.canonical.write(ROM, BATTERY);
        if (canonicalRecorded) h.timelines.recordDurableSave(h.identity, null, h.canonical, BATTERY);
        // Identical contents do not make the branch a witness for the canonical journal.
        var record = h.checkpoints.create(h.identity, CheckpointStore.Capture.supported(1, new byte[8192], BATTERY),
                CheckpointStore.Kind.MANUAL);
        var branch = h.branches.create(h.checkpoints, record.id, h.identity);
        assertTrue(h.timelines.selectBranch(h.identity, h.branches, branch).committed);
        return branch;
    }

    private static EmulatorSessionOwner.RestoreResult returnThroughOwner(Host h, HistoricalBranchStore.Branch b)
            throws IOException {
        EmulatorSessionOwner owner = new EmulatorSessionOwner();
        var token = owner.attach(EmulatorSessionOwner.Console.DS, h, h.receipts);
        assertTrue(owner.initialize(token));
        assertTrue(owner.open(token, ROM, new EmulatorSessionOwner.GameLoader() {
            public String loadAndRestore() { return null; }
            public String selectedBranchId() { return b.id; }
            public void discardFailedLoad() { }
        }).opened);
        h.beforeReturn.run();
        return owner.restoreCoherentCheckpoint(token, null, EmulatorSessionOwner.CoherentAction.RETURN_CANONICAL,
                VirtualSdGenerationStore.NO_CANCELLATION);
    }

    @Test public void coldOwnerNeverDispatchesAnUnadmittedCartridge() throws Exception {
        for (String state : new String[]{"empty", "matching", "older", "cut", "receipt"}) {
            List<byte[]> loads = new ArrayList<>();
            E4PCheckpointHostProbe.Host host = new E4PCheckpointHostProbe.Host(temporary.newFolder().toPath()) {
                @Override public boolean reopenCoherentTimeline(HistoricalBranchStore.Branch branch, byte[] save,
                                                              byte[] machine) {
                    assertNull(branch);
                    assertNull(machine);
                    loads.add(save == null ? null : save.clone());
                    return true;
                }
                @Override public boolean stopAndSave() { return true; }
            };
            host.identity = new CheckpointStore.Identity("ds", ROM, "melonds-libretro-ds",
                    DsCheckpointPair.REVISION, DsCheckpointPair.FRONTEND,
                    "cb98ff868f469a2c6c0637446f0ab4f0b221154ddad949a26250ad4938fb0990", "arm64-v8a", 1);
            if (state.equals("matching") || state.equals("older")) {
                var owner = state.equals("matching") ? host.identity : new CheckpointStore.Identity("ds", ROM,
                        host.identity.coreId, host.identity.coreRevision, host.identity.coreFrontendRevision,
                        "83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30", "arm64-v8a", 1);
                assertTrue(host.timelines.resolveCold(true, owner, host.canonical, host.branches,
                        host.checkpoints, host.receipts).mayLoad());
                host.canonical.write(ROM, BATTERY);
                assertTrue(host.timelines.recordDurableSave(owner, null, host.canonical, BATTERY).committed);
            } else if (state.equals("cut")) {
                Files.write(host.files.resolve("nds-native-saves").resolve(ROM + ".11.pending"), new byte[]{7});
            } else if (state.equals("receipt")) {
                host.receipts.publish(SessionReceiptStore.Console.DS, ROM, SessionReceiptStore.State.CLOSED);
            }
            EmulatorSessionOwner owner = new EmulatorSessionOwner();
            var token = owner.attach(EmulatorSessionOwner.Console.DS, host, host.receipts);
            assertTrue(owner.initialize(token)); // The host may start before a cartridge is admitted.
            var opened = owner.open(token, ROM, host.loader());
            boolean allowed = state.equals("empty") || state.equals("matching");
            assertEquals(state, allowed, opened.opened);
            assertEquals(state, allowed ? 1 : 0, loads.size());
            if (state.equals("empty")) assertNull(loads.get(0));
            if (state.equals("matching")) assertArrayEquals(BATTERY, loads.get(0));
            assertTrue(state, owner.closeHost(token));
            assertFalse(owner.isCurrentHost(token));
        }
    }

    @Test public void recordedCanonicalSurvivesBothBranchSlotsAndFreshOwner() throws Exception {
        Path root = temporary.newFolder().toPath();
        Host first = new Host(root);
        var branch = enterBranch(first, true);
        Host cold = new Host(root);
        assertEquals(branch.id, cold.timelines.resolveCold(true, cold.identity, cold.canonical, cold.branches, cold.checkpoints, cold.receipts).branch.id);
        assertEquals(EmulatorSessionOwner.RestoreDisposition.RESTORED_PAUSED, returnThroughOwner(cold, branch).disposition);
        assertEquals(1, cold.dispatched.size());
        assertArrayEquals(BATTERY, cold.dispatched.get(0));
        assertArrayEquals(BATTERY, cold.timelines.verifiedCanonical(cold.identity, cold.canonical).bytes);
        assertArrayEquals(BATTERY, branch.saves.load(ROM).bytes);
    }

    @Test public void unattributedBatteryNeverReachesHostOrDisplacesBranch() throws Exception {
        Path root = temporary.newFolder().toPath();
        Host h = new Host(root);
        var branch = enterBranch(h, false);
        assertEquals(EmulatorSessionOwner.RestoreDisposition.FAILED, returnThroughOwner(h, branch).disposition);
        assertTrue(h.dispatched.isEmpty());
        assertArrayEquals(BATTERY, h.canonical.load(ROM).bytes);
        assertEquals(branch.id, h.timelines.resolveCold(true, h.identity, h.canonical, h.branches, h.checkpoints, h.receipts).branch.id);
        assertArrayEquals(BATTERY, branch.saves.load(ROM).bytes);
    }

    private static CheckpointStore.Identity legacyIdentity() {
        return new CheckpointStore.Identity("ds", ROM, "melonds-libretro-ds", DsCheckpointPair.REVISION,
                DsCheckpointPair.FRONTEND, "83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30",
                "arm64-v8a", 1);
    }

    @Test public void legacyBranchOnlyProofNeverHandsAnUnattributedBatteryToTheHost() throws Exception {
        Host h = new Host(temporary.newFolder().toPath());
        h.identity = legacyIdentity();
        var branch = enterBranch(h, false);
        assertEquals(EmulatorSessionOwner.RestoreDisposition.FAILED, returnThroughOwner(h, branch).disposition);
        assertTrue(h.dispatched.isEmpty());
        assertArrayEquals(BATTERY, h.canonical.load(ROM).bytes);
        assertArrayEquals(BATTERY, branch.saves.load(ROM).bytes);
    }

    @Test public void failedLegacyReturnDoesNotDispatchUnboundBytesAfterSelectorLoss() throws Exception {
        Host h = new Host(temporary.newFolder().toPath());
        h.identity = legacyIdentity();
        var branch = enterBranch(h, true);
        h.failAfterChange = true;
        h.afterFailedReopen = () -> {
            Path dir = h.files.resolve("active-timelines");
            Files.delete(dir.resolve("ds-" + ROM + ".canonical-owner"));
            for (int i = 0; i < 2; i++) Files.write(dir.resolve("ds-" + ROM + "." + i + ".timeline"), new byte[]{9});
        };
        assertEquals(EmulatorSessionOwner.RestoreDisposition.FAILED, returnThroughOwner(h, branch).disposition);
        assertEquals(1, h.dispatched.size()); // Only the original, then-attributed battery; never the changed journal.
        assertArrayEquals(BATTERY, h.dispatched.get(0));
        assertArrayEquals(CHANGED, h.canonical.load(ROM).bytes);
        assertArrayEquals(BATTERY, branch.saves.load(ROM).bytes);
    }

    @Test public void nativeErrorFallbackNeverDispatchesChangedUnboundBattery() throws Exception {
        Host h = new Host(temporary.newFolder().toPath());
        var branch = enterBranch(h, true);
        h.failAfterChange = true;
        assertEquals(EmulatorSessionOwner.RestoreDisposition.FAILED, returnThroughOwner(h, branch).disposition);
        assertEquals(1, h.dispatched.size()); // Primary used verified bytes; fallback never used the change.
        assertArrayEquals(BATTERY, h.dispatched.get(0));
        assertArrayEquals(CHANGED, h.canonical.load(ROM).bytes);
        assertArrayEquals(BATTERY, branch.saves.load(ROM).bytes);
    }
    @Test public void lostOrDamagedWitnessCannotBeReplacedWithMatchingBranchEvidence() throws Exception {
        for (boolean alias : new boolean[]{false, true}) {
            Host h = new Host(temporary.newFolder().toPath());
            var branch = enterBranch(h, true);
            Path witness = h.files.resolve("active-timelines/ds-" + ROM + ".canonical-owner");
            byte[] saved = Files.readAllBytes(witness);
            h.beforeReturn = () -> {
                if (alias) {
                    Path preserved = witness.resolveSibling("preserved-owner-copy");
                    Files.move(witness, preserved);
                    Files.createSymbolicLink(witness, preserved.getFileName());
                } else {
                    Files.write(witness, new byte[]{1, 2, 3});
                }
            };
            assertEquals(EmulatorSessionOwner.RestoreDisposition.FAILED, returnThroughOwner(h, branch).disposition);
            assertTrue(h.dispatched.isEmpty());
            assertEquals(branch.id, h.timelines.resolveCold(true, h.identity, h.canonical, h.branches, h.checkpoints, h.receipts).branch.id);
            assertArrayEquals(BATTERY, h.canonical.load(ROM).bytes);
            if (alias) {
                assertTrue(Files.isSymbolicLink(witness));
                assertArrayEquals(saved, Files.readAllBytes(witness));
            } else assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(witness));
        }
    }

    @Test public void foreignWitnessPreventsTrustedLegacyReaderFromTakingASelectorlessBattery() throws Exception {
        Host h = new Host(temporary.newFolder().toPath());
        enterBranch(h, true);
        Path dir = h.files.resolve("active-timelines");
        Files.delete(dir.resolve("ds-" + ROM + ".0.timeline"));
        Files.delete(dir.resolve("ds-" + ROM + ".1.timeline"));
        byte[] retained = Files.readAllBytes(dir.resolve("ds-" + ROM + ".canonical-owner"));
        CheckpointStore.Identity legacy = legacyIdentity();
        assertThrows(IOException.class, () -> h.timelines.inspectCanonicalRecovery(legacy, h.canonical));
        assertThrows(IOException.class, () -> h.timelines.recoverCanonical(legacy, h.canonical));
        assertArrayEquals(retained, Files.readAllBytes(dir.resolve("ds-" + ROM + ".canonical-owner")));
        assertArrayEquals(BATTERY, h.canonical.load(ROM).bytes);
        assertArrayEquals(BATTERY, h.timelines.inspectCanonicalRecovery(h.identity, h.canonical).bytes);
    }

    @Test public void interruptedWitnessPublicationNeverConsumesCanonicalAuthority() throws Exception {
        Host h = new Host(temporary.newFolder().toPath());
        assertTrue(h.timelines.resolveCold(true, h.identity, h.canonical, h.branches, h.checkpoints, h.receipts).mayLoad());
        h.canonical.write(ROM, BATTERY);
        h.timelines.recordDurableSave(h.identity, null, h.canonical, BATTERY);
        Path selectors = h.files.resolve("active-timelines");
        Path witness = selectors.resolve("ds-" + ROM + ".canonical-owner");
        assertFalse(Files.exists(witness)); // No sidecar write on an ordinary save.
        var record = h.checkpoints.create(h.identity, CheckpointStore.Capture.supported(1, new byte[8192], CHANGED),
                CheckpointStore.Kind.MANUAL);
        var branch = h.branches.create(h.checkpoints, record.id, h.identity);
        ActiveTimelineStore interrupted = new ActiveTimelineStore(selectors, E4PCheckpointHostProbe::sync,
                p -> { if (p == ActiveTimelineStore.FaultPoint.BEFORE_RENAME) throw new IOException("cut"); });
        assertThrows(IOException.class, () -> interrupted.selectBranch(h.identity, h.branches, branch));
        assertFalse(Files.exists(witness));
        assertArrayEquals(BATTERY, h.timelines.verifiedCanonical(h.identity, h.canonical).bytes);
        assertTrue(h.timelines.selectBranch(h.identity, h.branches, branch).committed);
        assertTrue(Files.isRegularFile(witness));
        assertArrayEquals(BATTERY, h.timelines.inspectCanonicalRecovery(h.identity, h.canonical).bytes);
        assertArrayEquals(CHANGED, branch.saves.load(ROM).bytes);
    }

}
