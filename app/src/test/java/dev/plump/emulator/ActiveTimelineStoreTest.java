package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.Assert.*;

public final class ActiveTimelineStoreTest {
    private static final String ROM = repeat('a');
    private static final CheckpointStore.Identity ID = new CheckpointStore.Identity("gba", ROM,
            "mgba-libretro", "d58ea8a86f30598fbf3958585de3d33028535072", "none",
            // Fixtures below which import a pre-selector battery must use its historical reader.
            "10353b6c5eb8ace7a7ed1205173554b597b9b76738a2363b69e1de12c40991b6", "arm64-v8a", 1);
    private static final byte[] MACHINE = bytes(8192, 17);
    private static final byte[] NATIVE = bytes(256, 29);

    @Rule public final TemporaryFolder temporary = new TemporaryFolder();

    private static CheckpointStore.Identity gbaBuild(String digest) {
        return new CheckpointStore.Identity(ID.console, ID.romSha256, ID.coreId, ID.coreRevision,
                ID.coreFrontendRevision, digest, ID.abi, ID.libretroApi);
    }

    private static Map<String, String> contents(Path root) throws IOException {
        Map<String, String> evidence = new TreeMap<>();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path path : (Iterable<Path>) paths::iterator)
                evidence.put(root.relativize(path).toString(), Files.isDirectory(path) ? "dir" :
                        ActiveTimelineStore.sha256(Files.readAllBytes(path)));
        }
        return evidence;
    }

    // Synthetic storage only. These candidate digests do not authorize a runtime change.
    private static final String DS_PRIOR = "83e7b9389083576d70c05466911f4796a8099bc1b43f5d56381c493c0d950c30";
    private static final String DS_CANDIDATE = "cb98ff868f469a2c6c0637446f0ab4f0b221154ddad949a26250ad4938fb0990";

    private static CheckpointStore.Identity dsBuild(String digest) {
        return new CheckpointStore.Identity("ds", ROM, "melonds-libretro-ds", DsCheckpointPair.REVISION,
                DsCheckpointPair.FRONTEND, digest, "arm64-v8a", 1);
    }

    @Test public void onlyVerifiedEmptyTimelineMaySkipAnUnavailableNativeSave() throws Exception {
        Path root = temporary.newFolder().toPath();
        GameSaveStore canonical = saves(root.resolve("native"));
        ActiveTimelineStore timeline = timelines(root.resolve("timelines"));
        HistoricalBranchStore history = branches(root.resolve("branches"));
        assertTrue(coldWithInventory(timeline, ID, canonical, history, root).mayLoad());
        timeline.assertNoNativeSave(ID, null, canonical);

        timeline.flushNativeIfChanged(ID, null, canonical, NATIVE);
        var before = contents(root);
        assertThrows(IOException.class, () -> timeline.assertNoNativeSave(ID, null, canonical));
        assertEquals(before, contents(root));
        assertArrayEquals(NATIVE, timeline.verifiedCanonical(ID, canonical).bytes);
    }

    @Test public void unpublishedDiskFullRetriesWithoutRiskingPreviouslyVerifiedProgress() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path battery = root.resolve("native");
        GameSaveStore normal = saves(battery);
        ActiveTimelineStore timeline = timelines(root.resolve("timelines"));
        HistoricalBranchStore history = branches(root.resolve("branches"));
        assertTrue(coldWithInventory(timeline, ID, normal, history, root).mayLoad());
        timeline.flushNativeIfChanged(ID, null, normal, NATIVE);
        Map<String, String> previous = contents(root);
        byte[] advance = bytes(256, 31);
        GameSaveStore full = new GameSaveStore(battery.toFile(), ActiveTimelineStoreTest::syncSave, point -> {
            if (point == GameSaveStore.WritePoint.RECORD_PARTIAL_WRITE) throw new IOException("ENOSPC");
        });
        GameSaveStore.SaveFailure refusal = assertThrows(GameSaveStore.SaveFailure.class,
                () -> timeline.flushNativeIfChanged(ID, null, full, advance));
        assertEquals(GameSaveStore.FailureReason.STORAGE_FULL, refusal.reason);
        assertEquals(previous, contents(root));
        ActiveTimelineStore cold = timelines(root.resolve("timelines"));
        assertArrayEquals(NATIVE, cold.resolveExisting(ID, normal, history).nativeSave);
        cold.flushNativeIfChanged(ID, null, normal, advance);
        var accepted = cold.resolveExisting(ID, normal, history);
        assertEquals(2, accepted.nativeGeneration);
        assertArrayEquals(advance, accepted.nativeSave);
        assertEquals(previous.get("native/" + ROM + ".1.sav"),
                contents(root).get("native/" + ROM + ".1.sav"));
    }

    @Test public void diskFullAfterPublicationOrWithoutThePriorBindingStaysAmbiguous() throws Exception {
        for (String fault : new String[]{"after-move", "recheck-fails", "selector"}) {
            Path root = temporary.newFolder().toPath();
            Path battery = root.resolve("native");
            Path selectors = root.resolve("timelines");
            GameSaveStore normal = saves(battery);
            ActiveTimelineStore timeline = timelines(selectors);
            HistoricalBranchStore history = branches(root.resolve("branches"));
            assertTrue(coldWithInventory(timeline, ID, normal, history, root).mayLoad());
            timeline.flushNativeIfChanged(ID, null, normal, NATIVE);
            byte[] advance = bytes(256, 31);
            Path oldSlot = battery.resolve(ROM + ".1.sav");
            byte[] oldBytes = Files.readAllBytes(oldSlot);
            if (fault.equals("selector")) {
                var once = new java.util.concurrent.atomic.AtomicBoolean();
                ActiveTimelineStore failing = new ActiveTimelineStore(selectors, ActiveTimelineStoreTest::sync,
                        point -> {
                            if (point == ActiveTimelineStore.FaultPoint.AFTER_TEMP_WRITE &&
                                    once.compareAndSet(false, true)) throw new IOException("ENOSPC");
                        });
                assertThrows(IOException.class, () -> failing.flushNativeIfChanged(ID, null, normal, advance));
            } else {
                GameSaveStore failing = new GameSaveStore(battery.toFile(), ActiveTimelineStoreTest::syncSave,
                        point -> {
                            if (fault.equals("after-move") && point == GameSaveStore.WritePoint.AFTER_RECORD_MOVE)
                                throw new IOException("ENOSPC");
                            if (fault.equals("recheck-fails") && point == GameSaveStore.WritePoint.RECORD_PARTIAL_WRITE) {
                                // A deliberately damaged older binding must never be assumed preserved.
                                Files.write(oldSlot, new byte[]{7});
                                throw new IOException("ENOSPC");
                            }
                        });
                assertThrows(IOException.class, () -> timeline.flushNativeIfChanged(ID, null, failing, advance));
            }
            var after = timelines(selectors).resolveExisting(ID, normal, history);
            assertEquals(fault, ActiveTimelineStore.Classification.AMBIGUOUS, after.classification);
            assertFalse(after.mayLoad());
            if (!fault.equals("recheck-fails")) assertArrayEquals(oldBytes, Files.readAllBytes(oldSlot));
        }
    }

    @Test public void dsWorkerRetriesOnlyAnUnpublishedFailureWithExactPreviousBinding() throws Exception {
        for (String fault : new String[]{"unpublished", "record-renamed", "previous-binding-damaged"}) {
            Path root = temporary.newFolder().toPath();
            Path nativeRoot = root.resolve("native");
            Path timelineRoot = root.resolve("timelines");
            CheckpointStore.Identity ds = dsBuild(DS_CANDIDATE);
            GameSaveStore canonical = saves(nativeRoot);
            ActiveTimelineStore timeline = timelines(timelineRoot);
            HistoricalBranchStore history = branches(root.resolve("branches"));
            assertTrue(coldWithInventory(timeline, ds, canonical, history, root).mayLoad());

            byte[] prior = bytes(8192, 17);
            byte[] pending = bytes(8192, 29);
            byte[] fresh = bytes(8192, 31);
            timeline.flushNativeIfChanged(ds, null, canonical, prior);
            Path priorSlot = nativeRoot.resolve(ROM + ".1.sav");
            byte[] exactPriorSlot = Files.readAllBytes(priorSlot);
            Map<String, String> previous = contents(root);
            GameSaveStore failing = new GameSaveStore(nativeRoot.toFile(), ActiveTimelineStoreTest::syncSave, point -> {
                if (fault.equals("record-renamed")) {
                    if (point == GameSaveStore.WritePoint.AFTER_RECORD_MOVE) throw new IOException("ENOSPC");
                } else if (point == GameSaveStore.WritePoint.RECORD_PARTIAL_WRITE) {
                    if (fault.equals("previous-binding-damaged")) Files.write(priorSlot, new byte[]{7});
                    throw new IOException("ENOSPC");
                }
            });

            ActiveTimelineStore reopened = timelines(timelineRoot);
            if (fault.equals("unpublished")) {
                assertEquals(ActiveTimelineStore.NativeFlushResult.RETRYABLE_UNPUBLISHED,
                        timeline.flushCanonicalNativeForWorker(ds, failing, pending, () -> {}));
                assertEquals(previous, contents(root));
                var unchanged = reopened.resolveExisting(ds, canonical, history);
                assertEquals(1, unchanged.nativeGeneration);
                assertArrayEquals(prior, unchanged.nativeSave);

                assertEquals(ActiveTimelineStore.NativeFlushResult.VERIFIED,
                        reopened.flushCanonicalNativeForWorker(ds, canonical, fresh, () -> {}));
                var advanced = timelines(timelineRoot).resolveExisting(ds, canonical, history);
                assertEquals(2, advanced.nativeGeneration);
                assertArrayEquals(fresh, advanced.nativeSave);
                assertArrayEquals(exactPriorSlot, Files.readAllBytes(priorSlot));
            } else {
                assertThrows(fault, IOException.class,
                        () -> timeline.flushCanonicalNativeForWorker(ds, failing, pending, () -> {}));
                var unavailable = reopened.resolveExisting(ds, canonical, history);
                assertEquals(fault, ActiveTimelineStore.Classification.AMBIGUOUS, unavailable.classification);
                assertFalse(fault, unavailable.mayLoad());
                Map<String, String> ambiguous = contents(root);
                assertThrows(fault, IOException.class,
                        () -> reopened.flushCanonicalNativeForWorker(ds, canonical, fresh, () -> {}));
                assertEquals(ambiguous, contents(root));
                if (fault.equals("record-renamed")) assertArrayEquals(exactPriorSlot, Files.readAllBytes(priorSlot));
            }
        }
    }

    @Test public void differentCoreNeverLoadsOrRebindsCanonicalOrBranchHistory() throws Exception {
        checkPriorBuild(ID, gbaBuild(repeat('c')));
    }

    @Test public void producerDomainNeverReassignsSavedBatteryOrMachineState() throws Exception {
        String[] abis = {"x86_64", "arm64-v8a"};
        String[] domains = {
                PinnedCheckpointIdentity.producerAbi(true, "aarch64", 183, abis),
                PinnedCheckpointIdentity.producerAbi(true, "x86_64", 62, abis),
                "x86_64"  // Old preference-based label: never grant it an alias.
        };
        for (CheckpointStore.Identity core : new CheckpointStore.Identity[]{ID, dsBuild(DS_PRIOR)}) {
            for (String own : domains) {
                Path root = temporary.newFolder().toPath();
                GameSaveStore saves = saves(root.resolve("native"));
                HistoricalBranchStore branches = branches(root.resolve("branches"));
                ActiveTimelineStore timelines = timelines(root.resolve("timelines"));
                CheckpointStore checkpoints = new CheckpointStore(root.resolve("checkpoints"));
                CheckpointStore.Identity owner = withAbi(core, own);
                assertTrue(coldWithInventory(timelines, owner, saves, branches, root).mayLoad());
                saves.write(ROM, NATIVE);
                timelines.recordDurableSave(owner, null, saves, NATIVE);
                CheckpointStore.Record point = checkpoints.create(owner,
                        CheckpointStore.Capture.supported(1, MACHINE, NATIVE), CheckpointStore.Kind.MANUAL);
                Map<String, String> initial = contents(root);
                for (String other : domains) {
                    if (own.equals(other)) continue;
                    CheckpointStore.Identity foreign = withAbi(core, other);
                    ActiveTimelineStore.Resolution boot = coldWithInventory(timelines, foreign, saves, branches, root);
                    assertFalse(boot.mayLoad());
                    assertFalse(boot.potentialExactStateAvailable());
                    assertNull(boot.nativeSave);
                    assertTrue(checkpoints.listValid(foreign).isEmpty());
                    assertThrows(IOException.class, () -> checkpoints.readPair(point.id, foreign));
                    assertThrows(IOException.class, () -> timelines.assertWritable(foreign, null, saves));
                    assertThrows(IOException.class, () -> timelines.recoverCanonical(foreign, saves));
                    assertEquals(initial, contents(root));
                }
                assertArrayEquals(NATIVE, coldWithInventory(timelines, owner, saves, branches, root).nativeSave);
                assertArrayEquals(MACHINE, checkpoints.readPair(point.id, owner).machineState);
                assertEquals(initial, contents(root));
            }
        }
    }

    private static CheckpointStore.Identity withAbi(CheckpointStore.Identity source, String abi) {
        return new CheckpointStore.Identity(source.console, source.romSha256, source.coreId,
                source.coreRevision, source.coreFrontendRevision, source.coreBinarySha256, abi, source.libretroApi);
    }

    @Test public void historicalDsCanonicalAndBranchStayWithTheirExactBuild() throws Exception {
        checkPriorBuild(dsBuild(DS_PRIOR), dsBuild(DS_CANDIDATE));
    }

    private void checkPriorBuild(CheckpointStore.Identity original, CheckpointStore.Identity later) throws Exception {
        for (String fixture : new String[]{"canonical", "branch", "branch-only"}) {
            boolean selectBranch = !fixture.equals("canonical");
            Path root = temporary.newFolder().toPath();
            GameSaveStore canonical = saves(root.resolve("canonical"));
            if (!fixture.equals("branch-only")) canonical.write(ROM, bytes(256, 3));
            HistoricalBranchStore branches = branches(root.resolve("branches"));
            CheckpointStore checkpoints = new CheckpointStore(root.resolve("checkpoints"));
            ActiveTimelineStore before = timelines(root.resolve("timelines"));
            if (!selectBranch) assertTrue(before.resolveCold(true, original, canonical, branches, checkpoints).mayLoad());
            CheckpointStore.Record machine = checkpoints.create(original,
                    CheckpointStore.Capture.supported(1, MACHINE, NATIVE), CheckpointStore.Kind.MANUAL);
            HistoricalBranchStore.Branch branch = branches.create(checkpoints, machine.id, original);
            if (selectBranch) before.selectBranch(original, branches, branch);
            Map<String, String> untouched = contents(root);
            assertTrue(checkpoints.listValid(later).isEmpty());
            assertThrows(IOException.class, () -> checkpoints.readPair(machine.id, later));
            assertThrows(IOException.class, () -> branches.open(branch.id, later));
            assertArrayEquals(MACHINE, checkpoints.readPair(machine.id, original).machineState);

            ActiveTimelineStore cold = timelines(root.resolve("timelines"));
            ActiveTimelineStore.Resolution stopped = cold.resolveCold(true, later, canonical, branches);
            assertFalse(stopped.mayLoad());
            assertFalse(stopped.potentialExactStateAvailable());
            assertNull(stopped.nativeSave);
            assertNull(stopped.branch);
            assertNull(stopped.timeline);
            assertEquals(ActiveTimelineStore.Classification.CORE_BUILD_REVIEW_REQUIRED, stopped.classification);
            assertThrows(IOException.class, () -> cold.assertWritable(later, null, canonical));
            assertThrows(IOException.class, () -> cold.recoverCanonical(later, canonical));
            assertThrows(IOException.class, () -> cold.recoverBranch(later, branches, branch));
            assertEquals(untouched, contents(root));
            ActiveTimelineStore.Resolution restored = cold.resolveCold(true, original, canonical, branches);
            assertArrayEquals(selectBranch ? NATIVE : bytes(256, 3), restored.nativeSave);
            assertEquals(selectBranch, restored.potentialExactStateAvailable());
            assertEquals(untouched, contents(root));
        }
    }

    @Test public void explicitDsRecoveryRefusesToRebindAValidOldCanonicalSelector() throws Exception {
        Path root = temporary.newFolder().toPath();
        GameSaveStore saves = saves(root.resolve("native"));
        ActiveTimelineStore store = timelines(root.resolve("timelines"));
        saves.write(ROM, NATIVE);
        assertTrue(store.resolveCold(true, dsBuild(DS_PRIOR), saves, branches(root.resolve("branches")),
                new CheckpointStore(root.resolve("checkpoints"))).mayLoad());
        Map<String, String> before = contents(root);
        assertThrows(IOException.class, () -> store.inspectCanonicalRecovery(dsBuild(DS_CANDIDATE), saves));
        assertThrows(IOException.class, () -> store.recoverCanonical(dsBuild(DS_CANDIDATE), saves));
        assertEquals(before, contents(root));
    }

    @Test public void selectorlessDsBatteryIsNotEvidenceForANewBuild() throws Exception {
        Path root = temporary.newFolder().toPath();
        GameSaveStore saves = saves(root.resolve("native"));
        HistoricalBranchStore branches = branches(root.resolve("branches"));
        ActiveTimelineStore store = timelines(root.resolve("timelines"));
        saves.write(ROM, NATIVE);
        Map<String, String> before = contents(root);
        CheckpointStore.Identity candidate = dsBuild(DS_CANDIDATE);
        ActiveTimelineStore.Resolution r = coldWithInventory(store, candidate, saves, branches, root);
        assertFalse(r.mayLoad());
        assertEquals(ActiveTimelineStore.Classification.CORE_BUILD_REVIEW_REQUIRED, r.classification);
        assertFalse(r.potentialExactStateAvailable());
        assertNull(r.nativeSave);
        assertThrows(IOException.class, () -> store.selectCanonical(candidate, saves));
        assertThrows(IOException.class, () -> store.prepareCanonical(candidate, saves));
        assertThrows(IOException.class, () -> store.recoverCanonical(candidate, saves));
        assertEquals(before, contents(root));
        // Preserve the originally documented v1 canonical bootstrap on the original build.
        assertArrayEquals(NATIVE, store.resolveCold(true, dsBuild(DS_PRIOR), saves, branches, new CheckpointStore(root.resolve("checkpoints"))).nativeSave);
    }

    @Test public void freshDsCandidateCanSelectEmptyThenKeepItsOwnNativeGenerations() throws Exception {
        Path root = temporary.newFolder().toPath();
        GameSaveStore saves = saves(root.resolve("native"));
        HistoricalBranchStore branches = branches(root.resolve("branches"));
        ActiveTimelineStore store = timelines(root.resolve("timelines"));
        CheckpointStore.Identity candidate = dsBuild(DS_CANDIDATE);
        ActiveTimelineStore.Resolution fresh = coldWithInventory(store, candidate, saves, branches, root);
        assertTrue(fresh.mayLoad());
        assertNull(fresh.nativeSave);
        store.assertWritable(candidate, null, saves);
        saves.write(ROM, NATIVE);
        store.recordDurableSave(candidate, null, saves, NATIVE);
        assertArrayEquals(NATIVE, coldWithInventory(store, candidate, saves, branches, root).nativeSave);
        assertArrayEquals(NATIVE, store.inspectCanonicalRecovery(candidate, saves).bytes);
        assertTrue(store.recoverCanonical(candidate, saves).committed);

        // A new journal generation not bound by that selector is not automatically its own.
        byte[] different = bytes(NATIVE.length, 97);
        saves.write(ROM, different);
        Map<String, String> drifted = contents(root);
        assertFalse(coldWithInventory(store, candidate, saves, branches, root).mayLoad());
        assertThrows(IOException.class, () -> store.inspectCanonicalRecovery(candidate, saves));
        assertThrows(IOException.class, () -> store.recoverCanonical(candidate, saves));
        assertEquals(drifted, contents(root));
    }

    @Test public void dsCandidateRecognizesItsCommittedCanonicalRecordAfterArchiving() throws Exception {
        Path root = temporary.newFolder().toPath(), selectors = root.resolve("timelines");
        GameSaveStore canonical = saves(root.resolve("canonical"));
        HistoricalBranchStore branches = branches(root.resolve("branches"));
        CheckpointStore.Identity candidate = dsBuild(DS_CANDIDATE);
        ActiveTimelineStore store = timelines(selectors);
        assertTrue(coldWithInventory(store, candidate, canonical, branches, root).mayLoad());
        canonical.write(ROM, NATIVE);
        store.recordDurableSave(candidate, null, canonical, NATIVE);
        ActiveTimelineStore cut = new ActiveTimelineStore(selectors, ActiveTimelineStoreTest::sync,
                point -> { if (point == ActiveTimelineStore.FaultPoint.BEFORE_PREPARE) throw new IOException("cut"); });
        assertThrows(IOException.class, () -> cut.recoverCanonical(candidate, canonical));
        assertTrue(Files.exists(selectors.resolve("ds-" + ROM + ".recovery")));
        ActiveTimelineStore restarted = timelines(selectors);
        Map<String, String> preserved = contents(root);
        assertThrows(IOException.class, () -> restarted.inspectCanonicalRecovery(dsBuild(DS_PRIOR), canonical));
        assertArrayEquals(NATIVE, restarted.inspectCanonicalRecovery(candidate, canonical).bytes);
        assertEquals(preserved, contents(root)); // Both host preflight paths were read-only.
        assertTrue(restarted.recoverCanonical(candidate, canonical).committed);
        assertArrayEquals(NATIVE, coldWithInventory(restarted, candidate, canonical, branches, root).nativeSave);
    }

    @Test public void matchingDsBranchCannotVouchForUnboundCanonicalBattery() throws Exception {
        Path root = temporary.newFolder().toPath();
        GameSaveStore canonical = saves(root.resolve("canonical"));
        canonical.write(ROM, NATIVE);
        HistoricalBranchStore branches = branches(root.resolve("branches"));
        CheckpointStore checkpoints = new CheckpointStore(root.resolve("checkpoints"));
        CheckpointStore.Identity candidate = dsBuild(DS_CANDIDATE);
        // Deliberately the same battery bytes and generation: a branch is still not canonical proof.
        CheckpointStore.Record record = checkpoints.create(candidate,
                CheckpointStore.Capture.supported(1, MACHINE, NATIVE), CheckpointStore.Kind.MANUAL);
        HistoricalBranchStore.Branch branch = branches.create(checkpoints, record.id, candidate);
        ActiveTimelineStore store = timelines(root.resolve("timelines"));
        store.selectBranch(candidate, branches, branch);
        Map<String, String> before = contents(root);
        assertThrows(IOException.class, () -> store.inspectCanonicalRecovery(candidate, canonical));
        assertThrows(IOException.class, () -> store.recoverCanonical(candidate, canonical));
        assertThrows(IOException.class, () -> store.selectCanonical(candidate, canonical));
        assertTrue(coldWithInventory(store, candidate, canonical, branches, root).potentialExactStateAvailable());
        assertEquals(before, contents(root));
    }

    @Test public void tornDsSlotsDoNotTurnAForeignBatteryIntoSelectorlessLegacyData() throws Exception {
        Path root = temporary.newFolder().toPath(), dir = root.resolve("timelines");
        var canonical = saves(root.resolve("native"));
        var branches = branches(root.resolve("branches"));
        var candidate = dsBuild(DS_CANDIDATE);
        var store = timelines(dir);
        assertTrue(coldWithInventory(store, candidate, canonical, branches, root).mayLoad());
        canonical.write(ROM, NATIVE);
        store.recordDurableSave(candidate, null, canonical, NATIVE);
        for (int i = 0; i < 2; i++) Files.write(dir.resolve("ds-" + ROM + "." + i + ".timeline"), new byte[]{(byte)i});

        var legacy = dsBuild(DS_PRIOR);
        Map<String, String> untouched = contents(root);
        assertFalse(store.resolveCold(true, legacy, canonical, branches, new CheckpointStore(root.resolve("checkpoints"))).mayLoad());
        for (var reader : new CheckpointStore.Identity[]{legacy, candidate}) {
            assertThrows(IOException.class, () -> store.inspectCanonicalRecovery(reader, canonical));
            assertThrows(IOException.class, () -> store.recoverCanonical(reader, canonical));
        }
        assertArrayEquals(NATIVE, canonical.load(ROM).bytes);
        assertEquals(untouched, contents(root));
    }

    @Test public void tornArchivedBranchIsNotCanonicalEvidenceEvenForTheLegacyReader() throws Exception {
        for (boolean tearBoth : new boolean[]{false, true}) {
            Path root = temporary.newFolder().toPath(), dir = root.resolve("timelines");
            var legacy = dsBuild(DS_PRIOR);
            var canonical = saves(root.resolve("native"));
            canonical.write(ROM, NATIVE);
            var branches = branches(root.resolve("branches"));
            var checkpoints = new CheckpointStore(root.resolve("checkpoints"));
            var checkpoint = checkpoints.create(legacy, CheckpointStore.Capture.supported(1, MACHINE, NATIVE),
                    CheckpointStore.Kind.MANUAL);
            var branch = branches.create(checkpoints, checkpoint.id, legacy);
            assertTrue(timelines(dir).selectBranch(legacy, branches, branch).committed);
            var cut = new ActiveTimelineStore(dir, ActiveTimelineStoreTest::sync,
                    p -> { if (p == ActiveTimelineStore.FaultPoint.BEFORE_PREPARE) throw new IOException("cut"); });
            assertThrows(IOException.class, () -> cut.recoverBranch(legacy, branches, branch));
            assertTrue(Files.exists(dir.resolve("ds-" + ROM + ".recovery")));
            try (Stream<Path> files = Files.walk(dir.resolve("recovery-evidence"))) {
                Path[] archived = files.filter(path -> path.getFileName().toString().endsWith(".timeline.evidence"))
                        .toArray(Path[]::new);
                assertEquals(2, archived.length);
                Files.write(archived[0], new byte[]{7});
                if (tearBoth) Files.write(archived[1], new byte[]{8});
            }
            var restarted = timelines(dir);
            Map<String, String> untouched = contents(root);
            assertThrows(IOException.class, () -> restarted.inspectCanonicalRecovery(legacy, canonical));
            assertThrows(IOException.class, () -> restarted.recoverCanonical(legacy, canonical));
            assertArrayEquals(NATIVE, branch.saves.load(ROM).bytes);
            assertEquals(untouched, contents(root));
        }
    }

    @Test public void independentCanonicalProofSurvivesTornLiveOrArchivedDsSelectors() throws Exception {
        for (boolean archived : new boolean[]{false, true}) {
            Path root = temporary.newFolder().toPath(), dir = root.resolve("timelines");
            var candidate = dsBuild(DS_CANDIDATE);
            var store = timelines(dir);
            var canonical = saves(root.resolve("native"));
            var branches = branches(root.resolve("branches"));
            assertTrue(coldWithInventory(store, candidate, canonical, branches, root).mayLoad());
            canonical.write(ROM, NATIVE);
            store.recordDurableSave(candidate, null, canonical, NATIVE);
            var checkpoints = new CheckpointStore(root.resolve("checkpoints"));
            var record = checkpoints.create(candidate, CheckpointStore.Capture.supported(1, MACHINE, NATIVE),
                    CheckpointStore.Kind.MANUAL);
            var branch = branches.create(checkpoints, record.id, candidate);
            assertTrue(store.selectBranch(candidate, branches, branch).committed); // authentic canonical-owner witness
            if (archived) {
                var cut = new ActiveTimelineStore(dir, ActiveTimelineStoreTest::sync,
                        p -> { if (p == ActiveTimelineStore.FaultPoint.BEFORE_PREPARE) throw new IOException("cut"); });
                assertThrows(IOException.class, () -> cut.recoverCanonical(candidate, canonical));
            }
            try (Stream<Path> files = Files.walk(dir)) {
                String suffix = archived ? ".timeline.evidence" : ".timeline";
                Path[] selectors = files.filter(p -> p.getFileName().toString().endsWith(suffix)).toArray(Path[]::new);
                assertEquals(2, selectors.length);
                for (Path path : selectors) Files.write(path, new byte[]{5});
            }
            var restarted = timelines(dir);
            var legacy = dsBuild(DS_PRIOR);
            Map<String, String> before = contents(root);
            assertThrows(IOException.class, () -> restarted.inspectCanonicalRecovery(legacy, canonical));
            assertArrayEquals(NATIVE, restarted.inspectCanonicalRecovery(candidate, canonical).bytes);
            assertEquals(before, contents(root));
            assertTrue(restarted.recoverCanonical(candidate, canonical).committed);
            assertArrayEquals(NATIVE, coldWithInventory(restarted, candidate, canonical, branches, root).nativeSave);
            assertArrayEquals(NATIVE, branch.saves.load(ROM).bytes);
        }
    }

    @Test public void explicitRecoveryCannotUseTheColdLegacyException() throws Exception {
        Path root=temporary.newFolder().toPath();
        var store=timelines(root.resolve("timelines")); var canonical=saves(root.resolve("native"));
        var legacy=dsBuild(DS_PRIOR);
        canonical.write(ROM,NATIVE);
        Map<String,String> before=contents(root);
        assertThrows(IOException.class,()->store.inspectCanonicalRecovery(legacy,canonical));
        assertThrows(IOException.class,()->store.prepareCanonical(legacy,canonical));
        assertThrows(IOException.class,()->store.selectCanonical(legacy,canonical));
        assertThrows(IOException.class,()->store.recoverCanonical(legacy,canonical));
        assertEquals(before,contents(root));
    }

    @Test public void incompleteRestoreWithPublishedBranchCannotReachAnyRecoveryRoute() throws Exception {
        Path root=temporary.newFolder().toPath(), dir=root.resolve("timelines");
        var store=timelines(dir); var canonical=saves(root.resolve("native")); var branches=branches(root.resolve("branches"));
        var checkpoints=new CheckpointStore(root.resolve("checkpoints"));
        var candidate=dsBuild(DS_CANDIDATE); var legacy=dsBuild(DS_PRIOR);
        assertTrue(coldWithInventory(store, candidate, canonical, branches, root).mayLoad());
        canonical.write(ROM,NATIVE); store.recordDurableSave(candidate,null,canonical,NATIVE);
        var checkpoint=checkpoints.create(candidate, CheckpointStore.Capture.supported(1,MACHINE,NATIVE), CheckpointStore.Kind.MANUAL);
        var branch=branches.create(checkpoints,checkpoint.id,candidate);
        for(int i=0;i<2;i++) Files.delete(dir.resolve("ds-"+ROM+"."+i+".timeline"));
        Map<String,String> before=contents(root);
        assertFalse(store.resolveCold(true,legacy,canonical,branches, new CheckpointStore(root.resolve("checkpoints"))).mayLoad());
        assertThrows(IOException.class,()->store.inspectCanonicalRecovery(legacy,canonical));
        assertThrows(IOException.class,()->store.recoverCanonical(legacy,canonical));
        assertArrayEquals(NATIVE,branches.open(branch.id,candidate).saves.load(ROM).bytes);
        assertEquals(before,contents(root));
    }

    @Test public void coldDsWontAdoptInterruptedOrUnidentifiedBatteryJournal() throws Exception {
        for (String kind : new String[]{"target-pending", "target-unknown", "unidentified", "other-title"}) {
            Path root = temporary.newFolder().toPath();
            GameSaveStore canonical = saves(root.resolve("battery"));
            HistoricalBranchStore branches = branches(root.resolve("branches"));
            CheckpointStore checkpoints = new CheckpointStore(root.resolve("checkpoints"));
            ActiveTimelineStore store = timelines(root.resolve("selectors"));
            String name;
            switch (kind) {
                case "target-pending": name = ROM + ".12345.pending"; break;
                case "target-unknown": name = ROM + ".future"; break;
                case "unidentified": name = "unidentified"; break;
                case "other-title": name = repeat('c') + ".0.sav"; break;
                default: throw new AssertionError();
            }
            GameSaveStore author = saves(root.resolve("source"));
            String sourceRom = kind.equals("other-title") ? repeat('c') : ROM;
            author.write(sourceRom, NATIVE);
            Files.copy(root.resolve("source").resolve(sourceRom + ".1.sav"), root.resolve("battery").resolve(name));
            Map<String, String> before = contents(root);
            var result = store.resolveCold(true, dsBuild(DS_CANDIDATE), canonical, branches,
                    checkpoints, new SessionReceiptStore(root.resolve("receipts")));
            if (kind.equals("other-title")) {
                assertTrue(result.mayLoad());
                assertNull(result.nativeSave);
            } else {
                assertFalse(kind, result.mayLoad());
                assertEquals(kind, before, contents(root));
            }
        }
    }

    @Test public void dsReceiptAloneIsNotProofOfAnEmptyGame() throws Exception {
        for (String kind : new String[]{"older", "cut", "unknown", "other-ds", "same-rom-gba"}) {
            Path root = temporary.newFolder().toPath();
            GameSaveStore canonical = saves(root.resolve("battery"));
            HistoricalBranchStore branches = branches(root.resolve("branches"));
            CheckpointStore checkpoints = new CheckpointStore(root.resolve("checkpoints"));
            Path journal = Files.createDirectory(root.resolve("receipts"));
            SessionReceiptStore receipts = new SessionReceiptStore(journal);
            switch (kind) {
                case "older": receipts.publish(SessionReceiptStore.Console.DS, ROM, SessionReceiptStore.State.CLOSED); break;
                case "cut": Files.write(journal.resolve("ds-" + ROM + ".1.tmp-13"), new byte[]{7}); break;
                case "unknown": Files.write(journal.resolve("unattributed"), new byte[]{7}); break;
                case "other-ds": receipts.publish(SessionReceiptStore.Console.DS, repeat('c'), SessionReceiptStore.State.CLOSED); break;
                case "same-rom-gba": receipts.publish(SessionReceiptStore.Console.GBA, ROM, SessionReceiptStore.State.CLOSED); break;
                default: throw new AssertionError();
            }
            var store = timelines(root.resolve("selectors"));
            Map<String, String> before = contents(root);
            assertFalse("absence cannot be verified without the receipt store",
                    store.resolveCold(true, dsBuild(DS_CANDIDATE), canonical, branches, checkpoints).mayLoad());
            var first = store.resolveCold(true, dsBuild(DS_CANDIDATE), canonical, branches, checkpoints, receipts);
            if (kind.equals("other-ds") || kind.equals("same-rom-gba")) {
                assertTrue(kind, first.mayLoad());
                canonical.write(ROM, NATIVE);
                assertTrue(store.recordDurableSave(dsBuild(DS_CANDIDATE), null, canonical, NATIVE).committed);
                receipts.publish(SessionReceiptStore.Console.DS, ROM, SessionReceiptStore.State.CLOSED);
                assertArrayEquals(NATIVE, store.resolveCold(true, dsBuild(DS_CANDIDATE), canonical,
                        branches, checkpoints, receipts).nativeSave);
            } else {
                assertFalse(kind, first.mayLoad());
                assertEquals(kind, before, contents(root));
            }
        }
    }

    @Test public void malformedSelectorOrPromotionNamespaceIsNeverAFirstRun() throws Exception {
        for (String kind : new String[]{"selector", "promotion", "other-game"}) {
            Path root = temporary.newFolder().toPath();
            Path metadata = Files.createDirectory(root.resolve("selectors"));
            GameSaveStore canonical = saves(root.resolve("battery"));
            HistoricalBranchStore branches = branches(root.resolve("branches"));
            CheckpointStore checkpoints = new CheckpointStore(root.resolve("checkpoints"));
            SessionReceiptStore receipts = new SessionReceiptStore(root.resolve("receipts"));
            var store = timelines(metadata);
            if (kind.equals("selector"))
                Files.write(metadata.resolve("unattributed.timeline"), new byte[]{1});
            else
                Files.createDirectories(metadata.resolve("native-save-promotions")
                        .resolve(kind.equals("promotion") ? "old-unnamed" : "ds-" + repeat('c')));
            Map<String, String> before = contents(root);
            var opened = store.resolveCold(true, dsBuild(DS_CANDIDATE), canonical, branches, checkpoints, receipts);
            if (kind.equals("other-game")) assertTrue(opened.mayLoad());
            else {
                assertFalse(kind, opened.mayLoad());
                assertEquals(kind, before, contents(root));
            }
        }
    }

    @Test public void coldBootstrapRequiresDefinitiveHistoryInventory() throws Exception {
        for (String kind : new String[]{"unrelated", "checkpoint", "torn-checkpoint", "pending-checkpoint",
                "pending-branch", "linked-checkpoints", "unknown", "promotion"}) {
            Path root = temporary.newFolder().toPath(), slots = root.resolve("checkpoints");
            Path journals = root.resolve("branches"), selectors = root.resolve("timelines");
            GameSaveStore canonical = saves(root.resolve("native"));
            HistoricalBranchStore branches = branches(journals);
            CheckpointStore checkpoints = new CheckpointStore(slots);
            ActiveTimelineStore store = timelines(selectors);
            CheckpointStore.Identity legacy = dsBuild(DS_PRIOR);
            canonical.write(ROM, NATIVE);
            String pending = ".pending-00000000-0000-0000-0000-000000000011";
            switch (kind) {
                case "unrelated":
                case "checkpoint":
                case "torn-checkpoint":
                    CheckpointStore.Identity origin = new CheckpointStore.Identity("ds",
                            kind.equals("unrelated") ? repeat('e') : ROM, legacy.coreId, legacy.coreRevision,
                            legacy.coreFrontendRevision, DS_CANDIDATE, legacy.abi, legacy.libretroApi);
                    CheckpointStore.Record record = checkpoints.create(origin,
                            CheckpointStore.Capture.supported(1, MACHINE, NATIVE), CheckpointStore.Kind.MANUAL);
                    if (kind.equals("unrelated")) branches.create(checkpoints, record.id, origin);
                    if (kind.equals("torn-checkpoint"))
                        Files.write(slots.resolve("slot-" + record.id).resolve("manifest.pcm"), new byte[]{3});
                    break;
                case "pending-checkpoint": Files.createDirectories(slots.resolve(pending)); break;
                case "pending-branch": Files.createDirectories(journals.resolve(pending)); break;
                case "linked-checkpoints": Files.createSymbolicLink(slots, Files.createDirectory(root.resolve("other"))); break;
                case "unknown": Files.createDirectories(slots.resolve("unidentified")); break;
                case "promotion": Files.createDirectories(selectors.resolve("native-save-promotions/ds-" + ROM)); break;
                default: throw new AssertionError();
            }
            Map<String, String> before = contents(root);
            assertFalse(kind, store.resolveExisting(legacy, canonical, branches).mayLoad());
            assertFalse(kind, store.resolveCold(true, legacy, canonical, branches).mayLoad());
            assertThrows(kind, IOException.class, () -> store.inspectCanonicalRecovery(legacy, canonical));
            assertThrows(kind, IOException.class, () -> store.recoverCanonical(legacy, canonical));
            assertEquals(kind, before, contents(root));
            ActiveTimelineStore.Resolution boot = store.resolveCold(true, legacy, canonical, branches, checkpoints);
            if (kind.equals("unrelated")) {
                assertArrayEquals(NATIVE, boot.nativeSave);
                assertArrayEquals(NATIVE, store.inspectCanonicalRecovery(legacy, canonical).bytes);
            } else {
                assertFalse(kind, boot.mayLoad());
                assertFalse(kind, boot.potentialExactStateAvailable());
                assertEquals(kind, before, contents(root));
            }
        }
    }

    @Test public void orphanRecoveryArchiveDisprovesPreSelectorBattery() throws Exception {
        Path root = temporary.newFolder().toPath(), dir = root.resolve("timelines");
        var store = timelines(dir);
        var canonical = saves(root.resolve("native"));
        var branches = branches(root.resolve("branches"));
        var checkpoints = new CheckpointStore(root.resolve("checkpoints"));
        var candidate = dsBuild(DS_CANDIDATE);
        var legacy = dsBuild(DS_PRIOR);
        assertFalse(store.resolveExisting(candidate, canonical, branches).mayLoad());
        assertFalse(store.resolveCold(true, candidate, canonical, branches).mayLoad());
        assertTrue(store.resolveCold(true, candidate, canonical, branches, checkpoints,
                new SessionReceiptStore(root.resolve("receipts"))).mayLoad());
        canonical.write(ROM, NATIVE);
        store.recordDurableSave(candidate, null, canonical, NATIVE);
        assertTrue(store.recoverCanonical(candidate, canonical).committed);
        assertTrue(Files.isDirectory(dir.resolve("recovery-evidence")));
        for (int i = 0; i < 2; i++) Files.delete(dir.resolve("ds-" + ROM + "." + i + ".timeline"));
        // If an independent same-core canonical witness exists it must not be mistaken
        // for this test's orphan-only case.
        Files.deleteIfExists(dir.resolve("ds-" + ROM + ".canonical-owner"));
        Map<String, String> before = contents(root);
        assertFalse(store.resolveCold(true, legacy, canonical, branches, checkpoints).mayLoad());
        assertThrows(IOException.class, () -> store.inspectCanonicalRecovery(legacy, canonical));
        assertThrows(IOException.class, () -> store.inspectCanonicalRecovery(candidate, canonical));
        assertEquals(before, contents(root));
    }

    @Test public void corruptSlotAmongPreviousBuildEvidenceStillReportsCorruption() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path selector = root.resolve("timelines");
        GameSaveStore canonical = saves(root.resolve("canonical"));
        HistoricalBranchStore branches = branches(root.resolve("branches"));
        canonical.write(ROM, NATIVE);
        ActiveTimelineStore store = timelines(selector);
        assertTrue(coldWithInventory(store, ID, canonical, branches(root.resolve("branches")), root).mayLoad());
        Files.write(selector.resolve("gba-" + ROM + ".0.timeline"), new byte[]{9});
        Map<String, String> untouched = contents(root);
        CheckpointStore.Identity later = gbaBuild(repeat('c'));
        ActiveTimelineStore.Resolution blocked = store.resolveCold(true, later, canonical, branches);
        assertEquals(ActiveTimelineStore.Classification.CORRUPT_POINTER, blocked.classification);
        assertFalse(blocked.mayLoad());
        assertThrows(IOException.class, () -> store.recoverCanonical(later, canonical));
        assertEquals(untouched, contents(root));
    }

    @Test public void mixedHealthyRecordsAreNotProofOfACompletedForeignTransaction() throws Exception {
        Path root = temporary.newFolder().toPath(), selectors = root.resolve("timelines");
        GameSaveStore canonical = saves(root.resolve("canonical"));
        canonical.write(ROM, NATIVE);
        HistoricalBranchStore branches = branches(root.resolve("branches"));
        ActiveTimelineStore store = timelines(selectors);
        assertTrue(coldWithInventory(store, ID, canonical, branches(root.resolve("branches")), root).mayLoad());
        CheckpointStore.Identity later = gbaBuild(repeat('c'));
        Path second = root.resolve("other-selectors");
        // Produce a real transaction owned by the later build in a separate empty namespace.
        GameSaveStore otherBattery = saves(root.resolve("other-battery"));
        ActiveTimelineStore otherTimeline = timelines(second);
        assertTrue(coldWithInventory(otherTimeline, later, otherBattery, branches, root).mayLoad());
        otherBattery.write(ROM, NATIVE);
        assertTrue(otherTimeline.recordDurableSave(later, null, otherBattery, NATIVE).committed);
        String olderSlot = "gba-" + ROM + ".0.timeline";
        Files.copy(second.resolve(olderSlot), selectors.resolve(olderSlot),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        Map<String, String> untouched = contents(root);
        for (CheckpointStore.Identity identity : new CheckpointStore.Identity[]{ID, later}) {
            ActiveTimelineStore.Resolution mixed = store.resolveCold(true, identity, canonical, branches);
            assertEquals(ActiveTimelineStore.Classification.CORRUPT_POINTER, mixed.classification);
            assertFalse(mixed.mayLoad());
            assertThrows(IOException.class, () -> store.recoverCanonical(identity, canonical));
        }
        assertEquals(untouched, contents(root));
    }

    @Test public void interruptedRecoveryCannotRebindAlreadyArchivedPriorBuildSelectors() throws Exception {
        checkInterruptedRecovery(ID, gbaBuild(repeat('c')));
    }

    @Test public void priorDsRecoveryEvidenceCannotBeReboundAfterInterruption() throws Exception {
        checkInterruptedRecovery(dsBuild(DS_PRIOR), dsBuild(DS_CANDIDATE));
    }

    private void checkInterruptedRecovery(CheckpointStore.Identity original, CheckpointStore.Identity later) throws Exception {
        Path root = temporary.newFolder().toPath(), selectors = root.resolve("timelines");
        GameSaveStore canonical = saves(root.resolve("canonical"));
        canonical.write(ROM, NATIVE);
        assertTrue(timelines(selectors).resolveCold(true, original, canonical, branches(root.resolve("branches")),
                new CheckpointStore(root.resolve("checkpoints"))).mayLoad());
        ActiveTimelineStore cut = new ActiveTimelineStore(selectors, ActiveTimelineStoreTest::sync,
                point -> { if (point == ActiveTimelineStore.FaultPoint.BEFORE_PREPARE) throw new IOException("cut"); });
        assertThrows(IOException.class, () -> cut.recoverCanonical(original, canonical));
        assertFalse(Files.exists(selectors.resolve(original.console + "-" + ROM + ".0.timeline")));
        assertFalse(Files.exists(selectors.resolve(original.console + "-" + ROM + ".1.timeline")));
        assertTrue(Files.exists(selectors.resolve(original.console + "-" + ROM + ".recovery")));
        Map<String, String> untouched = contents(root);
        ActiveTimelineStore restarted = timelines(selectors);
        assertThrows(IOException.class, () -> restarted.inspectCanonicalRecovery(later, canonical));
        assertThrows(IOException.class, () -> restarted.recoverCanonical(later, canonical));
        assertEquals(untouched, contents(root));
        // Same-core interrupted recovery is not disabled. If the only intact
        // evidence becomes unreadable too, however, neither identity can claim it.
        Path archived;
        try (Stream<Path> files = Files.walk(selectors.resolve("recovery-evidence"))) {
            archived = files.filter(path -> path.getFileName().toString().endsWith(".timeline.evidence"))
                    .findFirst().orElseThrow(AssertionError::new).getParent();
        }
        Path hidden = root.resolve("temporarily-unavailable-evidence");
        Files.move(archived, hidden);
        Files.createDirectory(archived);
        Map<String, String> unverifiable = contents(root);
        assertThrows(IOException.class, () -> restarted.recoverCanonical(original, canonical));
        assertEquals(unverifiable, contents(root));
        Files.delete(archived);
        Files.move(hidden, archived);
        assertTrue(restarted.recoverCanonical(original, canonical).committed);
        assertArrayEquals(NATIVE, restarted.resolveCold(true, original, canonical,
                branches(root.resolve("branches"))).nativeSave);
    }

    @Test public void firstEmptyGameGetsCanonicalSelectorAndValidPointersReloadCold() throws Exception {
        Path root = temporary.newFolder().toPath();
        GameSaveStore canonical = saves(root.resolve("canonical"));
        HistoricalBranchStore branches = branches(root.resolve("branches"));
        ActiveTimelineStore store = timelines(root.resolve("timelines"));

        ActiveTimelineStore.Resolution first = coldWithInventory(store, ID, canonical, branches, root);
        assertEquals(ActiveTimelineStore.Classification.CANONICAL, first.classification);
        assertNull(first.nativeSave);
        ActiveTimelineStore.Resolution reopened = timelines(root.resolve("timelines"))
                .resolveCold(true, ID, canonical, branches);
        assertEquals(ActiveTimelineStore.Classification.CANONICAL, reopened.classification);

        store.assertWritable(ID, null, canonical);
        canonical.write(ROM, NATIVE);
        ActiveTimelineStore.SelectionResult saved = store.recordDurableSave(ID, null, canonical, NATIVE);
        assertTrue(saved.committed);
        assertEquals(1, saved.nativeGeneration);
        assertEquals(ActiveTimelineStore.sha256(NATIVE), saved.nativeSha256);
        ActiveTimelineStore.Resolution afterWrite = timelines(root.resolve("timelines"))
                .resolveCold(true, ID, canonical, branches);
        assertEquals(ActiveTimelineStore.Classification.CANONICAL, afterWrite.classification);
        assertArrayEquals(NATIVE, afterWrite.nativeSave);
        assertFalse(afterWrite.potentialExactStateAvailable());
    }

    @Test public void identicalNativeSkipRequiresExactCommittedJournalAndNeverCreatesGeneration()throws Exception {
        Path root=temporary.newFolder().toPath();
        GameSaveStore canonical=saves(root.resolve("canonical"));
        HistoricalBranchStore branches=branches(root.resolve("branches"));
        ActiveTimelineStore store=timelines(root.resolve("timelines"));
        assertTrue(coldWithInventory(store, ID, canonical, branches, root).mayLoad());
        assertFalse(store.matchesVerifiedNative(ID,null,canonical,NATIVE));
        canonical.write(ROM,NATIVE);
        assertTrue(store.recordDurableSave(ID,null,canonical,NATIVE).committed);
        assertTrue(store.matchesVerifiedNative(ID,null,canonical,NATIVE.clone()));
        byte[] changed=NATIVE.clone();changed[0]^=1;
        assertFalse(store.matchesVerifiedNative(ID,null,canonical,changed));
        assertEquals(1,canonical.load(ROM).generation);
        // A journal newer than its committed selector cannot be suppressed.
        canonical.write(ROM,NATIVE);
        assertThrows(IOException.class,()->store.matchesVerifiedNative(ID,null,canonical,NATIVE));
        assertEquals(2,canonical.load(ROM).generation);
    }

    @Test public void unchangedBytesMustNotPreventRepairingTheNativeHistoryReceipt() throws Exception {
        for (boolean damaged : new boolean[]{false, true}) {
            Path root = temporary.newFolder().toPath();
            GameSaveStore canonical = saves(root.resolve("canonical"));
            HistoricalBranchStore branches = branches(root.resolve("branches"));
            ActiveTimelineStore store = timelines(root.resolve("timelines"));
            assertTrue(coldWithInventory(store, ID, canonical, branches, root).mayLoad());
            canonical.write(ROM, NATIVE);
            assertTrue(store.recordDurableSave(ID, null, canonical, NATIVE).committed);
            Path receipt = canonical.storageDirectory().toPath().resolve(ROM + ".history");
            if (damaged) Files.write(receipt, new byte[]{0});
            else Files.delete(receipt);

            assertFalse(store.matchesVerifiedNative(ID, null, canonical, NATIVE));
            canonical.write(ROM, NATIVE);
            assertTrue(store.recordDurableSave(ID, null, canonical, NATIVE).committed);
            assertTrue(store.matchesVerifiedNative(ID, null, canonical, NATIVE));
            assertEquals(2, canonical.snapshotForPromotion(ROM).generation);
        }
    }

    @Test public void legacyV1CanonicalSaveWithoutBranchEvidenceGetsVerifiedSelector() throws Exception {
        Path root = temporary.newFolder().toPath();
        GameSaveStore canonical = saves(root.resolve("canonical"));
        canonical.write(ROM, NATIVE);
        ActiveTimelineStore store = timelines(root.resolve("timelines"));
        HistoricalBranchStore branches = branches(root.resolve("branches"));

        ActiveTimelineStore.Resolution legacy = coldWithInventory(store, ID, canonical, branches, root);
        assertEquals(ActiveTimelineStore.Classification.CANONICAL, legacy.classification);
        assertArrayEquals(NATIVE, legacy.nativeSave);
        ActiveTimelineStore.Resolution selected = timelines(root.resolve("timelines"))
                .resolveCold(true, ID, canonical, branches);
        assertEquals(ActiveTimelineStore.Classification.CANONICAL, selected.classification);
        assertArrayEquals(NATIVE, selected.nativeSave);
    }

    @Test public void unrelatedGamesBranchDoesNotBlockLegacyCanonicalSelectorBootstrap() throws Exception {
        Path root = temporary.newFolder().toPath();
        CheckpointStore.Identity other = new CheckpointStore.Identity("gba", repeat('c'),
                ID.coreId, ID.coreRevision, ID.coreFrontendRevision, ID.coreBinarySha256, ID.abi, ID.libretroApi);
        GameSaveStore canonical = saves(root.resolve("canonical"));
        canonical.write(ROM, NATIVE);
        CheckpointStore checkpoints = new CheckpointStore(root.resolve("checkpoints"));
        CheckpointStore.Record checkpoint = checkpoints.create(other,
                CheckpointStore.Capture.supported(1, MACHINE, NATIVE), CheckpointStore.Kind.MANUAL);
        HistoricalBranchStore branches = branches(root.resolve("branches"));
        branches.create(checkpoints, checkpoint.id, other);

        ActiveTimelineStore.Resolution result = coldWithInventory(timelines(root.resolve("timelines")),
                ID, canonical, branches, root);
        assertEquals(ActiveTimelineStore.Classification.CANONICAL, result.classification);
        assertArrayEquals(NATIVE, result.nativeSave);
    }

    @Test public void branchColdRecoveryIsExactOnlyWhileLatestPlsvMatchesSourcePair() throws Exception {
        Path root = temporary.newFolder().toPath();
        GameSaveStore canonical = saves(root.resolve("canonical"));
        canonical.write(ROM, bytes(256, 3));
        ActiveTimelineStore timeline = timelines(root.resolve("timelines"));
        HistoricalBranchStore branches = branches(root.resolve("branches"));
        CheckpointStore checkpoints = new CheckpointStore(root.resolve("checkpoints"));
        CheckpointStore.Record checkpoint = checkpoints.create(ID,
                CheckpointStore.Capture.supported(1, MACHINE, NATIVE), CheckpointStore.Kind.MANUAL);
        HistoricalBranchStore.Branch branch = branches.create(checkpoints, checkpoint.id, ID);

        ActiveTimelineStore.SelectionResult selected = timeline.selectBranch(ID, branches, branch);
        assertTrue(selected.committed);
        ActiveTimelineStore.Resolution exact = timelines(root.resolve("timelines"))
                .resolveCold(true, ID, canonical, branches);
        assertEquals(ActiveTimelineStore.Classification.POTENTIAL_EXACT_STATE, exact.classification);
        assertEquals(branch.id, exact.branch.id);
        assertArrayEquals(NATIVE, exact.nativeSave);

        timeline.assertWritable(ID, branch.id, branch.saves);
        byte[] advanced = bytes(256, 77);
        branch.saves.write(ROM, advanced);
        timeline.recordDurableSave(ID, branch.id, branch.saves, advanced);
        ActiveTimelineStore.Resolution nativeOnly = timelines(root.resolve("timelines"))
                .resolveCold(true, ID, canonical, branches);
        assertEquals(ActiveTimelineStore.Classification.BRANCH_NATIVE_ONLY, nativeOnly.classification);
        assertFalse(nativeOnly.potentialExactStateAvailable());
        assertArrayEquals(advanced, nativeOnly.nativeSave);
        assertArrayEquals("canonical native save remains independently preserved", bytes(256, 3),
                canonical.load(ROM).bytes);

        ActiveTimelineStore.SelectionResult reselected = timeline.selectBranch(ID, branches, branch);
        assertTrue(reselected.committed);
        ActiveTimelineStore.Resolution coldAfterReselection = timelines(root.resolve("timelines"))
                .resolveCold(true, ID, canonical, branches);
        assertEquals(ActiveTimelineStore.Classification.BRANCH_NATIVE_ONLY,
                coldAfterReselection.classification);
        assertFalse("advanced native generation cannot reuse S_state", coldAfterReselection.potentialExactStateAvailable());
        assertArrayEquals(advanced, coldAfterReselection.nativeSave);
    }

    @Test public void preparedSelectionAndUnreadablePointerNeverDefaultToCanonical() throws Exception {
        Path root = temporary.newFolder().toPath();
        GameSaveStore canonical = saves(root.resolve("canonical"));
        canonical.write(ROM, NATIVE);
        HistoricalBranchStore branches = branches(root.resolve("branches"));
        CheckpointStore checkpoints = new CheckpointStore(root.resolve("checkpoints"));
        Path timelinePath = root.resolve("timelines");
        assertTrue(coldWithInventory(timelines(timelinePath), ID, canonical, branches, root).mayLoad());
        CheckpointStore.Record checkpoint = checkpoints.create(ID,
                CheckpointStore.Capture.supported(1, MACHINE, NATIVE), CheckpointStore.Kind.MANUAL);
        HistoricalBranchStore.Branch branch = branches.create(checkpoints, checkpoint.id, ID);
        ActiveTimelineStore store = new ActiveTimelineStore(timelinePath, ActiveTimelineStoreTest::sync,
                point -> { if (point == ActiveTimelineStore.FaultPoint.AFTER_PREPARE) throw new IOException("halt point"); });
        try { store.selectBranch(ID, branches, branch); fail("prepare failpoint must interrupt before commit"); }
        catch (IOException expected) { assertTrue(expected.getMessage().contains("halt point")); }
        assertEquals(ActiveTimelineStore.Classification.AMBIGUOUS,
                timelines(timelinePath).resolveCold(true, ID, canonical, branches).classification);
        assertEquals(ActiveTimelineStore.Classification.ROM_UNAVAILABLE,
                timelines(timelinePath).resolveCold(false, ID, canonical, branches).classification);

        Path slot = timelinePath.resolve("gba-" + ROM + ".0.timeline");
        if (Files.exists(slot)) Files.write(slot, new byte[]{1, 2, 3});
        assertEquals(ActiveTimelineStore.Classification.CORRUPT_POINTER,
                timelines(timelinePath).resolveCold(true, ID, canonical, branches).classification);
        byte[] damagedPointer = Files.readAllBytes(slot);
        try {
            timelines(timelinePath).selectCanonical(ID, canonical);
            fail("Normal selection must not overwrite corrupt-present metadata");
        } catch (IOException expected) { }
        assertArrayEquals("corrupt selector remains available as evidence", damagedPointer, Files.readAllBytes(slot));
        assertTrue(timelines(timelinePath).recoverCanonical(ID, canonical).committed);
        ActiveTimelineStore.Resolution recovered = timelines(timelinePath)
                .resolveCold(true, ID, canonical, branches);
        assertEquals(ActiveTimelineStore.Classification.CANONICAL, recovered.classification);
        assertArrayEquals(damagedPointer, readRecoveryEvidence(timelinePath, damagedPointer));
    }

    @Test public void wrongIdentityAndNativeGenerationMismatchRequireExplicitRecovery() throws Exception {
        Path root = temporary.newFolder().toPath();
        GameSaveStore canonical = saves(root.resolve("canonical"));
        canonical.write(ROM, NATIVE);
        ActiveTimelineStore store = timelines(root.resolve("timelines"));
        assertTrue(coldWithInventory(store, ID, canonical, branches(root.resolve("branches")), root).mayLoad());
        byte[] newer = bytes(256, 98);
        canonical.write(ROM, newer); // Simulates a crash after durable PLSV publication but before selector update.
        assertEquals(ActiveTimelineStore.Classification.INVALID_TARGET,
                timelines(root.resolve("timelines")).resolveCold(true, ID, canonical,
                        branches(root.resolve("branches"))).classification);

        CheckpointStore.Identity wrongAbi = new CheckpointStore.Identity("gba", ROM, ID.coreId,
                ID.coreRevision, ID.coreFrontendRevision, ID.coreBinarySha256, "x86_64", 1);
        assertEquals(ActiveTimelineStore.Classification.CORRUPT_POINTER,
                timelines(root.resolve("timelines")).resolveCold(true, wrongAbi, canonical,
                        branches(root.resolve("branches"))).classification);
    }

    @Test public void branchEvidenceForSameRomBlocksLegacyCanonicalInference() throws Exception {
        Path root = temporary.newFolder().toPath();
        GameSaveStore canonical = saves(root.resolve("canonical"));
        canonical.write(ROM, NATIVE);
        HistoricalBranchStore branches = branches(root.resolve("branches"));
        CheckpointStore checkpoints = new CheckpointStore(root.resolve("checkpoints"));
        CheckpointStore.Record checkpoint = checkpoints.create(ID,
                CheckpointStore.Capture.supported(1, MACHINE, NATIVE), CheckpointStore.Kind.MANUAL);
        branches.create(checkpoints, checkpoint.id, ID);

        ActiveTimelineStore.Resolution result = timelines(root.resolve("timelines"))
                .resolveCold(true, ID, canonical, branches);
        assertEquals("a same-ROM orphan branch requires an explicit history choice",
                ActiveTimelineStore.Classification.MISSING_POINTER, result.classification);
        assertFalse(Files.exists(root.resolve("timelines/gba-" + ROM + ".0.timeline")));
        assertArrayEquals(NATIVE, canonical.load(ROM).bytes);
    }

    @Test public void privateFrameworkAliasDoesNotHideOrRedirectTheGameSave() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path real = Files.createDirectories(root.resolve("data/app/files")).toRealPath();
        Path framework = Files.createSymbolicLink(root.resolve("user-zero"), real.getParent().getParent());
        Path data = framework.resolve("app");
        Path raw = data.resolve("files");
        GameSaveStore directSaves = saves(real.resolve("battery"));
        assertThrows(IOException.class, () -> timelines(raw.resolve("selectors")).promotions().assertUnblocked(ID));
        Path selected = PrivateFilesRoot.resolve(data, raw);
        ActiveTimelineStore route = timelines(selected.resolve("selectors"));
        GameSaveStore appSaves = saves(selected.resolve("battery"));
        assertTrue(coldWithInventory(route, ID, appSaves, branches(selected.resolve("branches")), selected).mayLoad());
        route.assertWritable(ID, null, appSaves);
        appSaves.write(ROM, NATIVE);
        assertTrue(route.recordDurableSave(ID, null, appSaves, NATIVE).committed);
        ActiveTimelineStore.Resolution reopen = timelines(real.resolve("selectors")).resolveCold(true, ID,
                directSaves, branches(real.resolve("branches")));
        assertTrue(reopen.mayLoad());
        assertEquals(1, reopen.nativeGeneration);
        assertArrayEquals(NATIVE, reopen.nativeSave);
        Path external = Files.createDirectory(root.resolve("external"));
        Path marker = Files.write(external.resolve("sentinel"), new byte[]{42});
        Files.createSymbolicLink(selected.resolve("linked-selectors"), external);
        assertFalse(coldWithInventory(timelines(selected.resolve("linked-selectors")), ID, appSaves,
                branches(selected.resolve("branches")), selected).mayLoad());
        assertArrayEquals(new byte[]{42}, Files.readAllBytes(marker));
        try (var children=Files.list(external)) { assertEquals(1,children.count()); }
    }

    @Test public void selectorAndNativeJournalSymlinkRootsFailClosed() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path realTimelineRoot = root.resolve("real-timeline");
        Files.createDirectory(realTimelineRoot);
        Path selectorRoot = root.resolve("timeline-link");
        try { Files.createSymbolicLink(selectorRoot, realTimelineRoot); }
        catch (UnsupportedOperationException | IOException unavailable) { return; }
        GameSaveStore canonical = saves(root.resolve("canonical"));
        canonical.write(ROM, NATIVE);
        ActiveTimelineStore linkedTimeline = timelines(selectorRoot);
        assertEquals(ActiveTimelineStore.Classification.CORRUPT_POINTER,
                linkedTimeline.resolveCold(true, ID, canonical, branches(root.resolve("branches"))).classification);
        try {
            linkedTimeline.selectCanonical(ID, canonical);
            fail("selector publication must refuse a symlinked metadata root");
        } catch (IOException expected) { }
        assertEquals(0, Files.list(realTimelineRoot).count());

        Path realSaveRoot = root.resolve("real-save");
        Files.createDirectory(realSaveRoot);
        Path saveLink = root.resolve("save-link");
        Files.createSymbolicLink(saveLink, realSaveRoot);
        GameSaveStore linkedSave = new GameSaveStore(saveLink.toFile(), ActiveTimelineStoreTest::syncSave);
        assertTrue("save root symlink must be rejected before selection", linkedSave.hasUnsafePaths(ROM));
        assertEquals(ActiveTimelineStore.Classification.MISSING_POINTER,
                timelines(root.resolve("other-timelines"))
                        .resolveCold(true, ID, linkedSave, branches(root.resolve("other-branches"))).classification);
        assertEquals(0, Files.list(realSaveRoot).count());
    }

    @Test public void interruptedNativeJournalPublicationCannotAdvanceOrMisrouteSelector() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path canonicalRoot = root.resolve("canonical");
        GameSaveStore canonical = saves(canonicalRoot);
        canonical.write(ROM, NATIVE);
        ActiveTimelineStore timeline = timelines(root.resolve("timelines"));
        assertTrue(coldWithInventory(timeline, ID, canonical, branches(root.resolve("branches")), root).mayLoad());
        byte[] advanced = bytes(256, 111);

        GameSaveStore beforePublish = new GameSaveStore(canonicalRoot.toFile(), ActiveTimelineStoreTest::syncSave,
                point -> { if (point == GameSaveStore.WritePoint.RECORD_PARTIAL_WRITE) throw new IOException("partial journal"); });
        try { beforePublish.write(ROM, advanced); fail("partial temporary record must fail"); }
        catch (GameSaveStore.SaveFailure expected) { }
        ActiveTimelineStore.Resolution intact = timelines(root.resolve("timelines"))
                .resolveCold(true, ID, canonical, branches(root.resolve("branches")));
        assertEquals(ActiveTimelineStore.Classification.CANONICAL, intact.classification);
        assertEquals(1, intact.nativeGeneration);
        assertArrayEquals(NATIVE, intact.nativeSave);

        GameSaveStore afterPublish = new GameSaveStore(canonicalRoot.toFile(), ActiveTimelineStoreTest::syncSave,
                point -> { if (point == GameSaveStore.WritePoint.AFTER_RECORD_MOVE) throw new IOException("published before pointer"); });
        try { afterPublish.write(ROM, advanced); fail("post-rename failure must surface"); }
        catch (GameSaveStore.SaveFailure expected) { }
        ActiveTimelineStore.Resolution uncertain = timelines(root.resolve("timelines"))
                .resolveCold(true, ID, canonical, branches(root.resolve("branches")));
        assertEquals("new PLSV bytes without selector publication require explicit recovery",
                ActiveTimelineStore.Classification.INVALID_TARGET, uncertain.classification);
        try {
            timeline.assertWritable(ID, null, canonical);
            fail("a stale selector must block further canonical writes");
        } catch (IOException expected) { }
        assertArrayEquals("latest journal bytes remain available for explicit recovery", advanced,
                afterPublish.load(ROM).bytes);
    }

    @Test public void symlinkedTimelineAndPlsvAreRejectedWithoutFollowingThem() throws Exception {
        Path root = temporary.newFolder().toPath();
        GameSaveStore canonical = saves(root.resolve("canonical"));
        canonical.write(ROM, NATIVE);
        ActiveTimelineStore timeline = timelines(root.resolve("timelines"));
        assertTrue(coldWithInventory(timeline, ID, canonical, branches(root.resolve("branches")), root).mayLoad());
        Path external = root.resolve("external");
        byte[] sentinel = bytes(256, 4);
        Files.write(external, sentinel);
        Path activeSlot = root.resolve("timelines/gba-" + ROM + ".0.timeline");
        Files.deleteIfExists(activeSlot);
        try { Files.createSymbolicLink(activeSlot, external); }
        catch (UnsupportedOperationException | IOException unavailable) { return; }
        assertEquals(ActiveTimelineStore.Classification.CORRUPT_POINTER,
                timelines(root.resolve("timelines")).resolveCold(true, ID, canonical,
                        branches(root.resolve("branches"))).classification);
        assertArrayEquals(sentinel, Files.readAllBytes(external));
    }

    private static ActiveTimelineStore.Resolution coldWithInventory(ActiveTimelineStore timelines, CheckpointStore.Identity identity,
            GameSaveStore saves, HistoricalBranchStore branches, Path root) throws IOException {
        return timelines.resolveCold(true, identity, saves, branches, new CheckpointStore(root.resolve("checkpoints")),
                new SessionReceiptStore(root.resolve("receipts")));
    }

    private static GameSaveStore saves(Path path) throws IOException {
        return new GameSaveStore(path.toFile(), ActiveTimelineStoreTest::syncSave);
    }
    private static ActiveTimelineStore timelines(Path path) {
        return new ActiveTimelineStore(path, ActiveTimelineStoreTest::sync);
    }
    private static HistoricalBranchStore branches(Path path) {
        return new HistoricalBranchStore(path, ActiveTimelineStoreTest::sync,
                ignored -> Long.MAX_VALUE, ActiveTimelineStoreTest::syncSave, ignored -> { });
    }
    private static void sync(Path directory) throws IOException {
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
    }
    private static void syncSave(java.io.File directory) throws IOException { sync(directory.toPath()); }
    private static byte[] readRecoveryEvidence(Path root, byte[] expected) throws IOException {
        Path evidenceRoot = root.resolve("recovery-evidence");
        try (java.nio.file.DirectoryStream<Path> attempts = Files.newDirectoryStream(evidenceRoot)) {
            for (Path attempt : attempts) {
                try (java.nio.file.DirectoryStream<Path> files = Files.newDirectoryStream(attempt, "*.timeline.evidence")) {
                    for (Path file : files) {
                        byte[] candidate = Files.readAllBytes(file);
                        if (Arrays.equals(candidate, expected)) return candidate;
                    }
                }
            }
        }
        throw new IOException("Selector recovery evidence was not preserved");
    }
    private static byte[] bytes(int length, int seed) {
        byte[] result = new byte[length];
        for (int i = 0; i < result.length; i++) result[i] = (byte) (seed + i * 31);
        return result;
    }
    private static String repeat(char value) {
        char[] chars = new char[64];
        Arrays.fill(chars, value);
        return new String(chars);
    }

    @Test public void transientCurrentSlotReadFailureDuringWriteRescanCannotPublish() throws Exception {
        Path root = temporary.newFolder().toPath();
        Path nativeRoot = root.resolve("native");
        Path timelineRoot = root.resolve("timelines");
        CheckpointStore.Identity ds = dsBuild(DS_CANDIDATE);
        ActiveTimelineStore timeline = timelines(timelineRoot);
        HistoricalBranchStore history = branches(root.resolve("branches"));
        GameSaveStore normal = saves(nativeRoot);
        assertTrue(coldWithInventory(timeline, ds, normal, history, root).mayLoad());
        byte[] one = bytes(8192, 17), two = bytes(8192, 37), three = bytes(8192, 53);
        timeline.flushNativeIfChanged(ds, null, normal, one);
        timeline.flushNativeIfChanged(ds, null, normal, two);
        assertEquals(2, timeline.verifiedCanonical(ds, normal).generation);
        assertArrayEquals(two, timeline.verifiedCanonical(ds, normal).bytes);
        Map<String, String> before = contents(root);
        java.util.concurrent.atomic.AtomicBoolean arm = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.atomic.AtomicInteger fault = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger publication = new java.util.concurrent.atomic.AtomicInteger();
        GameSaveStore failing = new GameSaveStore(nativeRoot.toFile(), ActiveTimelineStoreTest::syncSave,
                point -> {
                    if (point == GameSaveStore.WritePoint.BEFORE_RECORD_MOVE) publication.incrementAndGet();
                }, false, slot -> {
                    if (slot.getName().equals(ROM + ".0.sav") && arm.compareAndSet(true, false)) {
                        fault.incrementAndGet();
                        throw new IOException("inert selected-slot read unavailable");
                    }
                    return new java.io.FileInputStream(slot);
                });
        assertThrows(ActiveTimelineStore.SaveReadRefused.class,
                () -> timeline.flushCanonicalNativeForWorker(ds, failing, three, () -> arm.set(true)));
        assertEquals("fault only in the second scan", 1, fault.get());
        assertEquals("unreadable is not disposable", 0, publication.get());
        assertEquals(before, contents(root));
        assertArrayEquals(two, timeline.verifiedCanonical(ds, normal).bytes);
        assertTrue(timeline.needsManualSaveReadRetry(ds, failing));
        assertThrows(ActiveTimelineStore.SaveReadRefused.class,
                () -> timeline.flushCanonicalNativeForWorker(ds, failing, three, () -> fail("no automatic retry")));
        assertThrows(ActiveTimelineStore.SaveReadRefused.class,
                () -> timeline.flushNativeIfChanged(ds, null, failing, three));
        assertThrows(ActiveTimelineStore.SaveReadRefused.class,
                () -> timeline.flushNativeIfChanged(ds, null, normal, three, true));
        assertEquals(before, contents(root));
        assertEquals(0,publication.get());

        timeline.flushNativeIfChanged(ds,null,failing,three,true);
        assertEquals(1,publication.get());
        assertFalse(timeline.needsManualSaveReadRetry(ds,failing));
        var fresh = timelines(timelineRoot).resolveExisting(ds,normal,history);
        assertTrue(fresh.mayLoad());
        assertArrayEquals(three,fresh.nativeSave);
        assertEquals(3,fresh.nativeGeneration);
        assertEquals(before.get("native/"+ROM+".0.sav"),contents(root).get("native/"+ROM+".0.sav"));
    }

    @Test public void manualReadRetryRefusesAChangedVerifiedBindingAndPostPublicationFault() throws Exception {
        for (boolean beforePublication : new boolean[]{true,false}) {
            Path root = temporary.newFolder().toPath();
            Path bat = root.resolve("native");
            Path sels = root.resolve("timelines");
            var ds = dsBuild(DS_CANDIDATE);
            var timeline = timelines(sels);
            var history = branches(root.resolve("branches"));
            var normal = saves(bat);
            assertTrue(coldWithInventory(timeline,ds,normal,history,root).mayLoad());
            timeline.flushNativeIfChanged(ds,null,normal,bytes(8192,7));
            timeline.flushNativeIfChanged(ds,null,normal,bytes(8192,9));
            var arm = new java.util.concurrent.atomic.AtomicBoolean();
            var fault = new java.util.concurrent.atomic.AtomicInteger();
            var moves = new java.util.concurrent.atomic.AtomicInteger();
            var failing = new GameSaveStore(bat.toFile(), ActiveTimelineStoreTest::syncSave, point -> {
                if (point==GameSaveStore.WritePoint.BEFORE_RECORD_MOVE) moves.incrementAndGet();
                if (!beforePublication && point==GameSaveStore.WritePoint.AFTER_RECORD_MOVE) arm.set(true);
            }, false, slot -> {
                if (arm.compareAndSet(true,false)) {
                    fault.incrementAndGet();
                    throw new IOException("inert selected-slot read unavailable");
                }
                return new java.io.FileInputStream(slot);
            });
            byte[] advance=bytes(8192,11);
            assertThrows(IOException.class, () -> timeline.flushCanonicalNativeForWorker(ds,failing,advance,
                    () -> { if (beforePublication) arm.set(true); }));
            assertEquals(1,fault.get());
            assertEquals(beforePublication ? 0 : 1,moves.get());
            assertEquals(beforePublication,timeline.needsManualSaveReadRetry(ds,failing));
            if (beforePublication) {
                // Independent synthetic generation/selector advance before the caller's manual retry.
                timelines(sels).flushNativeIfChanged(ds,null,normal,bytes(8192,13));
                assertEquals(3,timelines(sels).verifiedCanonical(ds,normal).generation);
            } else {
                assertFalse(timelines(sels).resolveExisting(ds,normal,history).mayLoad());
            }
            var unchanged = contents(root);
            assertThrows(IOException.class, () -> timeline.flushNativeIfChanged(ds,null,failing,advance,true));
            assertEquals(unchanged,contents(root));
            assertEquals(beforePublication ? 0 : 1,moves.get());
        }
    }

    @Test public void lastBindingIsRecheckedAgainInManualWriteScan() throws Exception {
        Path root=temporary.newFolder().toPath(), shadow=temporary.newFolder().toPath();
        Path bat=root.resolve("native"), sels=root.resolve("timelines");
        var ds=dsBuild(DS_CANDIDATE);
        var timeline=timelines(sels);
        var history=branches(root.resolve("branches"));
        var normal=saves(bat);
        assertTrue(coldWithInventory(timeline,ds,normal,history,root).mayLoad());
        timeline.flushNativeIfChanged(ds,null,normal,bytes(8192,1));
        timeline.flushNativeIfChanged(ds,null,normal,bytes(8192,2));
        var other=saves(shadow);
        other.write(ROM,bytes(8192,1));
        other.write(ROM,bytes(8192,99));
        byte[] alternateValidGenTwo=Files.readAllBytes(shadow.resolve(ROM+".0.sav"));
        var arm=new java.util.concurrent.atomic.AtomicBoolean();
        var substitute=new java.util.concurrent.atomic.AtomicInteger();
        var moves=new java.util.concurrent.atomic.AtomicInteger();
        var failing=new GameSaveStore(bat.toFile(),ActiveTimelineStoreTest::syncSave,point->{
            if(point==GameSaveStore.WritePoint.BEFORE_RECORD_MOVE) moves.incrementAndGet();
        },false,slot->{
            if(slot.getName().equals(ROM+".0.sav")){
                if(arm.compareAndSet(true,false)) throw new IOException("inert initial read error");
                if(substitute.get()>0 && substitute.decrementAndGet()==0)
                    return new java.io.ByteArrayInputStream(alternateValidGenTwo);
            }
            return new java.io.FileInputStream(slot);
        });
        byte[] advance=bytes(8192,3);
        assertThrows(ActiveTimelineStore.SaveReadRefused.class,
                ()->timeline.flushCanonicalNativeForWorker(ds,failing,advance,()->arm.set(true)));
        var unchanged=contents(root);
        substitute.set(2); // Exact precheck first; different but valid same-generation data only in rescan.
        GameSaveStore.SaveFailure refusal=assertThrows(GameSaveStore.SaveFailure.class,
                ()->timeline.flushNativeIfChanged(ds,null,failing,advance,true));
        assertTrue(refusal.isUnpublishedBindingChange());
        assertEquals(0,moves.get());
        assertEquals(unchanged,contents(root));
        assertTrue(timeline.needsManualSaveReadRetry(ds,failing));
    }

    private record UncertainReadRetry(Path root, ActiveTimelineStore owner,
            HistoricalBranchStore branches, GameSaveStore normal, GameSaveStore sameJournal,
            CheckpointStore.Identity ds, byte[] advance, java.util.concurrent.atomic.AtomicInteger moves) {}

    private UncertainReadRetry readRetryThenPublicationFailure(boolean markerUnavailable,
            GameSaveStore.WritePoint faultPoint) throws Exception {
        Path root=temporary.newFolder().toPath();
        Path journal=root.resolve("native"), selectors=root.resolve("timelines");
        var blockMarker=new java.util.concurrent.atomic.AtomicBoolean();
        var markerAttempts=new java.util.concurrent.atomic.AtomicInteger();
        var timeline=new ActiveTimelineStore(selectors, ActiveTimelineStoreTest::sync, point->{
            if (point==ActiveTimelineStore.FaultPoint.BEFORE_TEMP_WRITE && blockMarker.get()) {
                markerAttempts.incrementAndGet();
                throw new IOException("synthetic ambiguity marker could not persist");
            }
        });
        var history=branches(root.resolve("branches"));
        var ds=dsBuild(DS_CANDIDATE);
        var normal=saves(journal);
        assertTrue(coldWithInventory(timeline,ds,normal,history,root).mayLoad());
        timeline.flushNativeIfChanged(ds,null,normal,bytes(8192,1));
        timeline.flushNativeIfChanged(ds,null,normal,bytes(8192,2));
        var readFault=new java.util.concurrent.atomic.AtomicBoolean();
        var writeFault=new java.util.concurrent.atomic.AtomicBoolean();
        var moves=new java.util.concurrent.atomic.AtomicInteger();
        var sameJournal=new GameSaveStore(journal.toFile(),ActiveTimelineStoreTest::syncSave,point->{
            if(point==GameSaveStore.WritePoint.BEFORE_RECORD_MOVE) moves.incrementAndGet();
            if(point==faultPoint && writeFault.compareAndSet(true,false)) {
                blockMarker.set(markerUnavailable);
                throw new IOException("synthetic publication outcome unresolved");
            }
        },false,file->{
            if(file.getName().equals(ROM+".0.sav") && readFault.compareAndSet(true,false))
                throw new IOException("synthetic one-shot prior-slot read error");
            return new java.io.FileInputStream(file);
        });
        byte[] advance=bytes(8192,3);
        var initial=contents(root);
        assertThrows(ActiveTimelineStore.SaveReadRefused.class,()->timeline.flushCanonicalNativeForWorker(
                ds,sameJournal,advance,()->readFault.set(true)));
        assertTrue(timeline.needsManualSaveReadRetry(ds,sameJournal));
        assertEquals(initial,contents(root));
        assertEquals(0,moves.get());
        writeFault.set(true);
        var uncertain=assertThrows(ActiveTimelineStore.SavePublicationUnresolved.class,
                ()->timeline.flushNativeIfChanged(ds,null,sameJournal,advance,true));
        assertFalse(uncertain.getMessage().contains("not written"));
        assertEquals(1,moves.get());
        assertEquals(markerUnavailable ? 1 : 0,markerAttempts.get());
        blockMarker.set(false); // The original failed publication must still fence later calls.
        return new UncertainReadRetry(root,timeline,history,normal,sameJournal,ds,advance,moves);
    }

    @Test public void oldReadRetryCannotSurviveAnActualRenameWithDurableAmbiguity() throws Exception {
        var f=readRetryThenPublicationFailure(false,GameSaveStore.WritePoint.AFTER_RECORD_MOVE);
        assertEquals(3,f.normal.load(ROM).generation);
        assertArrayEquals(f.advance,f.normal.load(ROM).bytes);
        assertEquals(ActiveTimelineStore.Classification.AMBIGUOUS,
                f.owner.resolveExisting(f.ds,f.normal,f.branches).classification);
        var retained=contents(f.root);
        assertThrows(ActiveTimelineStore.SavePublicationUnresolved.class,
                ()->f.owner.flushNativeIfChanged(f.ds,null,f.sameJournal,f.advance,true));
        assertThrows(ActiveTimelineStore.SavePublicationUnresolved.class,
                ()->f.owner.assertNoNativeSave(f.ds,null,f.sameJournal));
        assertEquals(retained,contents(f.root));
        assertEquals(1,f.moves.get());
        assertFalse("possibly published must not surface as definitely unwritten",
                f.owner.needsManualSaveReadRetry(f.ds,f.sameJournal));
    }

    @Test public void oldReadRetryCannotRunAgainWhenAmbiguityCouldNotPersist() throws Exception {
        var f=readRetryThenPublicationFailure(true,GameSaveStore.WritePoint.BEFORE_RECORD_MOVE);
        assertEquals(2,f.normal.load(ROM).generation);
        assertTrue("durable marker injection leaves prior disk binding seemingly unchanged",
                f.owner.resolveExisting(f.ds,f.normal,f.branches).mayLoad());
        var retained=contents(f.root);
        assertThrows("uncertain publication must never reuse earlier pre-write Retry",
                ActiveTimelineStore.SavePublicationUnresolved.class,
                ()->f.owner.flushNativeIfChanged(f.ds,null,f.sameJournal,f.advance,true));
        assertThrows(ActiveTimelineStore.SavePublicationUnresolved.class,
                ()->f.owner.flushNativeIfChanged(f.ds,null,f.sameJournal,f.advance));
        assertEquals(1,f.moves.get());
        assertEquals(retained,contents(f.root));
        assertFalse(f.owner.needsManualSaveReadRetry(f.ds,f.sameJournal));
    }

    @Test public void zeroSaveReadFaultDoesNotPermitLifecycleWrite() throws Exception {
        Path root=temporary.newFolder().toPath(), journal=root.resolve("native"), selectors=root.resolve("timelines");
        var timeline=timelines(selectors);
        var history=branches(root.resolve("branches"));
        var ds=dsBuild(DS_CANDIDATE);
        var normal=saves(journal);
        assertTrue(coldWithInventory(timeline,ds,normal,history,root).mayLoad());
        timeline.flushNativeIfChanged(ds,null,normal,bytes(8192,1));
        timeline.flushNativeIfChanged(ds,null,normal,bytes(8192,2));
        var readFault=new java.util.concurrent.atomic.AtomicBoolean(true);
        var moves=new java.util.concurrent.atomic.AtomicInteger();
        var reads=new java.util.concurrent.atomic.AtomicInteger();
        var journalWithReadFault=new GameSaveStore(journal.toFile(),ActiveTimelineStoreTest::syncSave,point->{
            if (point==GameSaveStore.WritePoint.BEFORE_RECORD_MOVE) moves.incrementAndGet();
        },false,file->{
            if (file.getName().equals(ROM+".0.sav") && readFault.compareAndSet(true,false)) {
                reads.incrementAndGet();
                throw new IOException("synthetic read failure while native SRAM is unavailable");
            }
            return new java.io.FileInputStream(file);
        });
        var run=new java.util.concurrent.atomic.AtomicLong();
        var unloads=new java.util.concurrent.atomic.AtomicInteger();
        var snapshotAvailable=new java.util.concurrent.atomic.AtomicBoolean();
        byte[] laterSnapshot=bytes(8192,3);
        var owner=new EmulatorSessionOwner();
        var token=owner.attach(EmulatorSessionOwner.Console.DS,new EmulatorSessionOwner.Host() {
            @Override public boolean initializeCore() { return true; }
            @Override public boolean startLoops(long id) { run.set(id); return true; }
            @Override public boolean stopAndSave() { return stopAndSaveResult(false).permitsRetirement(); }
            @Override public EmulatorSessionOwner.StopResult stopAndSaveResult(boolean explicitRetry) {
                try {
                    if (snapshotAvailable.get())
                        timeline.flushNativeIfChanged(ds,null,journalWithReadFault,laterSnapshot,explicitRetry);
                    else timeline.assertNoNativeSave(ds,null,journalWithReadFault);
                    return EmulatorSessionOwner.StopResult.legacy(true);
                } catch (ActiveTimelineStore.SaveReadRefused blocked) {
                    return EmulatorSessionOwner.StopResult.SAVE_READ_UNAVAILABLE;
                } catch (ActiveTimelineStore.SavePublicationUnresolved blocked) {
                    return EmulatorSessionOwner.StopResult.SAVE_PUBLICATION_UNCERTAIN;
                } catch (IOException blocked) {
                    return EmulatorSessionOwner.StopResult.legacy(false);
                }
            }
            @Override public void unloadGame() { unloads.incrementAndGet(); }
            @Override public void shutdownCore() {}
        },new SessionReceiptStore(root.resolve("receipts")));
        assertTrue(owner.initialize(token));
        assertTrue(owner.open(token,SessionReceiptStore.Console.DS,ROM,new EmulatorSessionOwner.GameLoader() {
            @Override public String loadAndRestore() { return null; }
            @Override public void discardFailedLoad() { fail("fixture load should not have failed"); }
        }).opened);
        assertTrue(owner.resume(token));
        // Actual stock zero-SRAM storage verification and callback ownership; no JNI.
        assertThrows(IOException.class,()->timeline.assertNoNativeSave(ds,null,journalWithReadFault));
        assertEquals(1,reads.get());
        assertTrue(owner.noteSaveFailure(token,run.get(),timeline.needsManualSaveReadRetry(ds,journalWithReadFault)));
        var before=contents(root);
        // No usable SRAM cannot become a success even via Retry. Later reappearance is not authority.
        assertFalse(owner.pauseFromButton(token).saved());
        snapshotAvailable.set(true);
        assertFalse("background stop must not retry after a zero-SRAM read fault",
                owner.pauseWithDetails(token,"background").saved());
        assertFalse(owner.closeHost(token));
        assertEquals(0,moves.get());
        assertEquals(0,unloads.get());
        assertEquals(before,contents(root));
        assertTrue(owner.pauseFromButton(token).saved());
        assertEquals(1,moves.get());
        assertEquals(3,timeline.verifiedCanonical(ds,normal).generation);
        assertEquals(before.get("native/"+ROM+".0.sav"),contents(root).get("native/"+ROM+".0.sav"));
    }

    @Test public void publishedRecordWithFailedSelectorWriteFencesTheEarlierReadRetry() throws Exception {
        Path root=temporary.newFolder().toPath(), journal=root.resolve("native"), selectors=root.resolve("timelines");
        var blockSelector=new java.util.concurrent.atomic.AtomicBoolean();
        var selectorFailures=new java.util.concurrent.atomic.AtomicInteger();
        var timeline=new ActiveTimelineStore(selectors,ActiveTimelineStoreTest::sync,point->{
            if (blockSelector.get() && point==ActiveTimelineStore.FaultPoint.BEFORE_TEMP_WRITE) {
                selectorFailures.incrementAndGet();
                throw new IOException("synthetic journal selector write failure");
            }
        });
        var history=branches(root.resolve("branches"));
        var ds=dsBuild(DS_CANDIDATE);
        var normal=saves(journal);
        assertTrue(coldWithInventory(timeline,ds,normal,history,root).mayLoad());
        timeline.flushNativeIfChanged(ds,null,normal,bytes(8192,1));
        timeline.flushNativeIfChanged(ds,null,normal,bytes(8192,2));
        var armed=new java.util.concurrent.atomic.AtomicBoolean();
        var moves=new java.util.concurrent.atomic.AtomicInteger();
        var same=new GameSaveStore(journal.toFile(),ActiveTimelineStoreTest::syncSave,point->{
            if (point==GameSaveStore.WritePoint.BEFORE_RECORD_MOVE) moves.incrementAndGet();
            if (point==GameSaveStore.WritePoint.AFTER_RECORD_MOVE) blockSelector.set(true);
        },false,file->{
            if(file.getName().equals(ROM+".0.sav") && armed.compareAndSet(true,false))
                throw new IOException("synthetic initial read error");
            return new java.io.FileInputStream(file);
        });
        byte[] advance=bytes(8192,3);
        assertThrows(ActiveTimelineStore.SaveReadRefused.class,
                ()->timeline.flushCanonicalNativeForWorker(ds,same,advance,()->armed.set(true)));
        assertTrue(timeline.needsManualSaveReadRetry(ds,same));
        assertThrows(ActiveTimelineStore.SavePublicationUnresolved.class,
                ()->timeline.flushNativeIfChanged(ds,null,same,advance,true));
        assertTrue(selectorFailures.get()>=1);
        assertEquals(3,normal.load(ROM).generation);
        assertArrayEquals(advance,normal.load(ROM).bytes);
        blockSelector.set(false);
        var uncertainContents=contents(root);
        assertFalse(timeline.needsManualSaveReadRetry(ds,same));
        assertThrows(ActiveTimelineStore.SavePublicationUnresolved.class,
                ()->timeline.flushNativeIfChanged(ds,null,same,advance,true));
        assertEquals(1,moves.get());
        assertEquals(uncertainContents,contents(root));
    }

    @Test public void verifiedUnpublishedEnospcKeepsOnlyTheExistingManualReadRetry() throws Exception {
        Path root=temporary.newFolder().toPath(), journal=root.resolve("native"), selectors=root.resolve("timelines");
        var timeline=timelines(selectors);
        var history=branches(root.resolve("branches"));
        var ds=dsBuild(DS_CANDIDATE);
        var normal=saves(journal);
        assertTrue(coldWithInventory(timeline,ds,normal,history,root).mayLoad());
        timeline.flushNativeIfChanged(ds,null,normal,bytes(8192,1));
        timeline.flushNativeIfChanged(ds,null,normal,bytes(8192,2));
        var armed=new java.util.concurrent.atomic.AtomicBoolean();
        var diskFull=new java.util.concurrent.atomic.AtomicBoolean();
        var same=new GameSaveStore(journal.toFile(),ActiveTimelineStoreTest::syncSave,point->{
            if (point==GameSaveStore.WritePoint.RECORD_PARTIAL_WRITE && diskFull.compareAndSet(true,false))
                throw new IOException("ENOSPC");
        },false,file->{
            if(file.getName().equals(ROM+".0.sav") && armed.compareAndSet(true,false))
                throw new IOException("synthetic initial read error");
            return new java.io.FileInputStream(file);
        });
        byte[] advance=bytes(8192,3);
        assertThrows(ActiveTimelineStore.SaveReadRefused.class,
                ()->timeline.flushCanonicalNativeForWorker(ds,same,advance,()->armed.set(true)));
        diskFull.set(true);
        var before=contents(root);
        var full=assertThrows(GameSaveStore.SaveFailure.class,()->timeline.flushNativeIfChanged(ds,null,same,advance,true));
        assertTrue(full.isUnpublishedSpaceFailure());
        assertTrue(timeline.needsManualSaveReadRetry(ds,same));
        assertEquals(before,contents(root));
        assertThrows(ActiveTimelineStore.SaveReadRefused.class,
                ()->timeline.flushNativeIfChanged(ds,null,same,advance));
        timeline.flushNativeIfChanged(ds,null,same,advance,true);
        assertEquals(3,timeline.verifiedCanonical(ds,normal).generation);
        assertEquals(before.get("native/"+ROM+".0.sav"),contents(root).get("native/"+ROM+".0.sav"));
    }

    @Test public void gbaPauseRetryRequiresTheSameVerifiedSave() throws Exception {
        gbaPauseReadRefusal(false);
    }

    @Test public void gbaPauseRetryDoesNotWriteWhenTheJournalBindingChanged() throws Exception {
        gbaPauseReadRefusal(true);
    }

    private void gbaPauseReadRefusal(boolean changedBinding) throws Exception {
        Path root = temporary.newFolder().toPath();
        Path journal = root.resolve("native"), selectors = root.resolve("timelines");
        var timeline = timelines(selectors);
        var normal = saves(journal);
        var history = branches(root.resolve("branches"));
        assertTrue(coldWithInventory(timeline, ID, normal, history, root).mayLoad());
        byte[] first = bytes(32768, 11), second = bytes(32768, 22), snapshot = bytes(32768, 33);
        timeline.flushNativeIfChanged(ID, null, normal, first);
        timeline.flushNativeIfChanged(ID, null, normal, second);
        assertEquals(2, timeline.verifiedCanonical(ID, normal).generation);
        assertArrayEquals(second, timeline.verifiedCanonical(ID, normal).bytes);

        String committedLeaf = ROM + ".0.sav";
        var currentSlotScans = new java.util.concurrent.atomic.AtomicInteger();
        var moves = new java.util.concurrent.atomic.AtomicInteger();
        var failing = new GameSaveStore(journal.toFile(), ActiveTimelineStoreTest::syncSave,
                point -> {
                    if (point == GameSaveStore.WritePoint.BEFORE_RECORD_MOVE) moves.incrementAndGet();
                }, false, slot -> {
                    if (slot.getName().equals(committedLeaf) && currentSlotScans.incrementAndGet() == 2)
                        throw new IOException("synthetic prepublication GBA rescan refusal");
                    return new java.io.FileInputStream(slot);
                });
        var stopAuthority = new java.util.ArrayList<Boolean>();
        var receipts = new SessionReceiptStore(root.resolve("receipts"));
        var owner = new EmulatorSessionOwner();
        var token = owner.attach(EmulatorSessionOwner.Console.GBA, new EmulatorSessionOwner.Host() {
            @Override public boolean initializeCore() { return true; }
            @Override public boolean startLoops(long run) { return true; }
            @Override public boolean stopAndSave() { return stopAndSaveResult(false).permitsRetirement(); }
            @Override public EmulatorSessionOwner.StopResult stopAndSaveResult(boolean explicitRetry) {
                // The GBA host's normal save boundary, with synthetic SRAM instead of a JNI core.
                stopAuthority.add(explicitRetry);
                try {
                    timeline.checkSaveAdmission(ID, failing, explicitRetry);
                    timeline.flushNativeIfChanged(ID, null, failing, snapshot, explicitRetry);
                    return EmulatorSessionOwner.StopResult.legacy(true);
                } catch (ActiveTimelineStore.SaveReadRefused blocked) {
                    return EmulatorSessionOwner.StopResult.SAVE_READ_UNAVAILABLE;
                } catch (ActiveTimelineStore.SavePublicationUnresolved blocked) {
                    return EmulatorSessionOwner.StopResult.SAVE_PUBLICATION_UNCERTAIN;
                } catch (IOException blocked) {
                    return EmulatorSessionOwner.StopResult.legacy(false);
                }
            }
            @Override public void unloadGame() { fail("a refused GBA stop must not unload"); }
            @Override public void shutdownCore() { fail("a refused GBA stop must not shut down"); }
        }, receipts);
        assertTrue(owner.initialize(token));
        var gba = SessionReceiptStore.Console.GBA;
        assertTrue(owner.open(token, gba, ROM, new EmulatorSessionOwner.GameLoader() {
            @Override public String loadAndRestore() { return null; }
            @Override public void discardFailedLoad() { fail("fixture load should not have failed"); }
        }).opened);
        assertTrue(owner.resume(token));
        var initial = contents(root);
        var refused = owner.pauseFromButton(token);
        assertFalse(refused.saved());
        assertEquals(EmulatorSessionOwner.StopWarning.SAVE_READ_UNAVAILABLE, owner.takePauseWarning(refused));
        assertEquals(2, currentSlotScans.get()); // a valid precheck, then the failed write rescan
        assertTrue(owner.needsPauseRetry(token));
        assertFalse(owner.pause(token)); // MainActivity.onPause
        assertFalse(owner.closeHost(token)); // MainActivity.onDestroy
        assertEquals(java.util.List.of(false, false, false), stopAuthority);
        assertEquals(2, currentSlotScans.get());
        assertEquals(0, moves.get());
        assertEquals(initial, contents(root));
        assertEquals(SessionReceiptStore.State.RUNNING, receipts.read(gba, ROM).state);

        if (changedBinding) {
            // Model an independently changed on-disk journal without changing the committed selector.
            normal.write(ROM, bytes(32768, 44));
            assertEquals(3, normal.load(ROM).generation);
            var changed = contents(root);
            assertFalse(owner.pauseFromButton(token).saved());
            assertEquals(java.util.List.of(false, false, false, true), stopAuthority);
            assertEquals(0, moves.get());
            assertEquals(changed, contents(root));
            assertEquals(SessionReceiptStore.State.RUNNING, receipts.read(gba, ROM).state);
        } else {
            assertTrue(owner.pauseFromButton(token).saved());
            assertEquals(java.util.List.of(false, false, false, true), stopAuthority);
            assertFalse(owner.needsPauseRetry(token));
            assertEquals(1, moves.get());
            assertEquals(SessionReceiptStore.State.PAUSED, receipts.read(gba, ROM).state);
            var reopened = timelines(selectors).resolveExisting(ID, normal, history);
            assertTrue(reopened.mayLoad());
            assertEquals(3, reopened.nativeGeneration);
            assertArrayEquals(snapshot, reopened.nativeSave);
            assertEquals(initial.get("native/" + committedLeaf), contents(root).get("native/" + committedLeaf));
        }
    }
}
