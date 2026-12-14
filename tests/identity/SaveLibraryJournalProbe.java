package dev.plump.emulator;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

public final class SaveLibraryJournalProbe {
    private static final String TAG = "dev.plump.syntheticjournal";
    private static final long INSTALL = 10L, UPDATED = 20L;
    private static final String[] CORES = {"mgba-libretro", "melonds-libretro-ds"};

    private static void need(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }

    private static void sync(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private static String pin(int i) throws IOException {
        return PinnedCheckpointIdentity.packagedDigestForVariant(CORES[i], false);
    }

    private static FreshSaveLibrary library(Path root, long installed, long updated, String gba, String ds)
            throws IOException {
        return new FreshSaveLibrary(root.resolve("files"), root.resolve("no_backup"),
                TAG, installed, updated, gba, ds, SaveLibraryJournalProbe::sync);
    }

    private static byte[] image(boolean ds, int generation) {
        byte[] result = new byte[ds ? 8192 : 32768];
        for (int i=0; i<result.length; i++)
            result[i] = (byte)(i * (ds ? 19 : 31) + generation * 47);
        return result;
    }

    private static void journal(Path root, boolean ds, boolean write) throws Exception {
        String rom = (ds ? "d" : "a").repeat(64);
        CheckpointStore.Identity id = ds
                ? new CheckpointStore.Identity("ds", rom, CORES[1], PinnedCheckpointIdentity.MELONDS_CORE_REVISION,
                        PinnedCheckpointIdentity.MELONDS_FRONTEND_REVISION, pin(1), "arm64-v8a", 1)
                : new CheckpointStore.Identity("gba", rom, CORES[0], PinnedCheckpointIdentity.MGBA_REVISION,
                        "none", pin(0), "arm64-v8a", 1);
        Path nativeRoot = root.resolve(ds ? "nds-native-saves" : "native-saves");
        GameSaveStore.DirectorySync syncNative = file -> sync(file.toPath());
        GameSaveStore journal = write ? new GameSaveStore(nativeRoot.toFile(), syncNative)
                : GameSaveStore.openExisting(nativeRoot.toFile(), syncNative);
        ActiveTimelineStore timelines = new ActiveTimelineStore(root.resolve("active-timelines"), SaveLibraryJournalProbe::sync);
        HistoricalBranchStore branches = new HistoricalBranchStore(root.resolve("historical-branches"),
                SaveLibraryJournalProbe::sync, dir -> Long.MAX_VALUE, syncNative, ignored -> {});
        CheckpointStore checkpoints = new CheckpointStore(root.resolve("checkpoints"));
        SessionReceiptStore receipts = new SessionReceiptStore(root.resolve("session-receipts"),
                SessionReceiptStore.NO_FAULTS, null, root);
        SessionReceiptStore.Console console = ds ? SessionReceiptStore.Console.DS : SessionReceiptStore.Console.GBA;
        var cold = timelines.resolveCold(true, id, journal, branches, checkpoints, receipts);
        need(cold.mayLoad(), "no verified cartridge timeline: " + id.console + " " + cold.detail);
        if (write) {
            need(cold.nativeGeneration == 0 && cold.nativeSave == null, "fresh journal not empty");
            receipts.publish(console, rom, SessionReceiptStore.State.RUNNING);
            for (int generation=1; generation<=2; generation++) {
                byte[] next = image(ds, generation);
                if (ds) {
                    need(timelines.flushCanonicalNativeForWorker(id, journal, next, () -> {})
                            == ActiveTimelineStore.NativeFlushResult.VERIFIED, "DS worker flush not verified");
                } else {
                    timelines.flushNativeIfChanged(id, null, journal, next);
                }
            }
            receipts.publish(console, rom, SessionReceiptStore.State.PAUSED);
        } else {
            need(cold.nativeGeneration == 2 && Arrays.equals(cold.nativeSave, image(ds, 2)),
                    "fresh JVM read did not return exact latest save: " + id.console);
            var saved = receipts.read(console, rom);
            need(saved.state == SessionReceiptStore.State.PAUSED && !saved.corrupt
                    && saved.receipt.generation == 2, "fresh JVM read did not return exact PAUSED state");
        }
        System.out.println("PASS " + (write ? "write" : "cold-same-pin") + " " + id.console
                + " journal gen2, PAUSED receipt gen2, pid=" + ProcessHandle.current().pid());
    }

    private static void refuse(FreshSaveLibrary gate, boolean create) throws Exception {
        try {
            if (create) gate.create(); else gate.open();
        } catch (FreshSaveLibrary.NewLibrary notAnUpdate) {
            throw new AssertionError("Must not offer replacement library", notAnUpdate);
        } catch (IOException refusal) {
            need(refusal.getMessage().equals("The save library belongs to a different installation or core set."),
                    "unexpected refusal: " + refusal.getMessage());
            return;
        }
        throw new AssertionError("Changed identity opened the owned library");
    }

    public static void main(String[] args) throws Exception {
        need(args.length == 2, "phase and synthetic fixture root required");
        Path root = Path.of(args[1]).toAbsolutePath().normalize();
        need(root.getFileName().toString().equals("synthetic-app") && Files.isDirectory(root), "unverified fixture");
        switch (args[0]) {
            case "write" -> {
                Files.createDirectory(root.resolve("files"));
                Files.createDirectory(root.resolve("no_backup"));
                FreshSaveLibrary gate = library(root, INSTALL, INSTALL, pin(0), pin(1));
                try {
                    gate.open();
                    throw new AssertionError("No consent gate");
                } catch (FreshSaveLibrary.NewLibrary expected) {
                    try (var dir=Files.list(root.resolve("no_backup"))) {
                        need(dir.findAny().isEmpty(), "offer wrote data");
                    }
                }
                Path saves = gate.create();
                journal(saves, false, true);
                journal(saves, true, true);
            }
            case "same" -> {
                Path saves = library(root, INSTALL, UPDATED, pin(0), pin(1)).open();
                journal(saves, false, false);
                journal(saves, true, false);
            }
            case "changed" -> {
                String notAPin = "0".repeat(64);
                FreshSaveLibrary[] candidates = {
                    library(root, INSTALL, UPDATED, notAPin, pin(1)),
                    library(root, INSTALL, UPDATED, pin(0), notAPin),
                    library(root, UPDATED, UPDATED, pin(0), pin(1)),
                };
                for (int i=0; i<candidates.length; i++) {
                    refuse(candidates[i], false);
                    refuse(candidates[i], true);
                    System.out.println("PASS refuse open/create: " + new String[]{"changed GBA pin", "changed DS pin",
                            "foreign install time"}[i] + ", pid=" + ProcessHandle.current().pid());
                }
            }
            default -> throw new AssertionError("unknown phase");
        }
    }
}
