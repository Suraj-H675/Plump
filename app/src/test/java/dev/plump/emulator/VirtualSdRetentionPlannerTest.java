package dev.plump.emulator;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.UUID;

import static org.junit.Assert.*;

public final class VirtualSdRetentionPlannerTest {
    private static final long BYTES = 1024 * 1024;
    private static final CheckpointStore.Identity ID = new CheckpointStore.Identity(
            "ds", "a".repeat(64), "melondsds-libretro", "c".repeat(40),
            "d".repeat(40), "b".repeat(64), "x86_64", 1);
    @Rule public final TemporaryFolder temp = new TemporaryFolder();

    @Test public void canonicalAndForkedAncestryAreProtectedWithoutAnyDeletion() throws Exception {
        Path game = temp.newFolder().toPath();
        VirtualSdGenerationStore canonical = store(game.resolve("canonical"), "canonical");
        VirtualSdGenerationStore.Generation original = canonical.initialize(image(temp.newFile().toPath()));
        VirtualSdGenerationStore.Generation advanced = advance(canonical);
        String branchId = UUID.randomUUID().toString();
        VirtualSdGenerationStore branch = store(game.resolve("branches/branch-" + branchId), branchId);
        branch.initialize(advanced.imageFile, "canonical", advanced.id);
        advance(branch);
        VirtualSdRetentionPlanner.Plan plan = VirtualSdRetentionPlanner.inspect(game);
        assertEquals(2, plan.branches);
        assertEquals(4, plan.generations);
        assertEquals(3, plan.parents);
        assertEquals(0, plan.unresolvedDependencies);
        assertFalse(plan.busy);
        assertFalse(plan.deletionAllowed);
        assertEquals(0, plan.deletions);
        assertTrue(Files.exists(original.imageFile));
        assertEquals(2, canonical.currentForWrite().sequence);
    }

    @Test public void pendingQuarantineAndActiveWriterBlockPruningInDryRun() throws Exception {
        Path game = temp.newFolder().toPath();
        VirtualSdGenerationStore canonical = store(game.resolve("canonical"), "canonical");
        canonical.initialize(image(temp.newFile().toPath()));
        VirtualSdGenerationStore.WorkingSession session = canonical.openSession();
        VirtualSdRetentionPlanner.Plan active = VirtualSdRetentionPlanner.inspect(game);
        assertTrue(active.busy);
        assertTrue(active.unresolvedDependencies >= 1);
        assertEquals(0, active.deletions);
        session.close();
        Path pending = game.resolve("canonical/PENDING_TRANSACTION.vsd");
        Files.write(pending, new byte[]{1});
        Path quarantine = game.resolve("canonical/quarantine/undecided-history");
        Files.createDirectory(quarantine);
        VirtualSdRetentionPlanner.Plan uncertain = VirtualSdRetentionPlanner.inspect(game);
        assertFalse(uncertain.busy);
        assertTrue(uncertain.unresolvedDependencies >= 2);
        assertFalse(uncertain.deletionAllowed);
        assertEquals(0, uncertain.deletions);
        assertTrue(Files.isDirectory(game.resolve("canonical/generations")));
    }

    @Test public void orphanParentAndUnknownRootEntriesFailClosed() throws Exception {
        Path game = temp.newFolder().toPath();
        VirtualSdGenerationStore canonical = store(game.resolve("canonical"), "canonical");
        canonical.initialize(image(temp.newFile().toPath()));
        Path forkRoot = game.resolve("branches/branch-" + UUID.randomUUID());
        String id = forkRoot.getFileName().toString().substring(7);
        VirtualSdGenerationStore fork = store(forkRoot, id);
        fork.initialize(canonical.currentForWrite().imageFile, "canonical", UUID.randomUUID().toString());
        VirtualSdRetentionPlanner.Plan dangling = VirtualSdRetentionPlanner.inspect(game);
        assertTrue(dangling.unresolvedDependencies >= 1);
        assertEquals(0, dangling.deletions);
        Files.write(game.resolve("mystery"), new byte[]{1});
        VirtualSdRetentionPlanner.Plan unknown = VirtualSdRetentionPlanner.inspect(game);
        assertTrue(unknown.unresolvedDependencies > dangling.unresolvedDependencies);
        Path link = game.resolve("unexpected-symlink");
        Files.createSymbolicLink(link, canonical.currentForWrite().imageFile);
        assertThrows(IOException.class, () -> VirtualSdRetentionPlanner.inspect(game));
    }

    private static VirtualSdGenerationStore store(Path root, String branch) {
        return new VirtualSdGenerationStore(root, ID, branch, BYTES, VirtualSdRetentionPlannerTest::sync,
                VirtualSdRetentionPlannerTest::validate, point -> { });
    }
    private static Path image(Path target) throws IOException {
        byte[] data = new byte[(int) BYTES];
        System.arraycopy("PLUMPFAT".getBytes(java.nio.charset.StandardCharsets.US_ASCII),
                0, data, 0, 8);
        for (int i = 512; i < data.length; i++) data[i] = (byte)i;
        return Files.write(target, data);
    }
    private static void validate(Path path) throws IOException {
        if (Files.size(path) != BYTES ||
                !Arrays.equals(Arrays.copyOf(Files.readAllBytes(path), 8),
                        "PLUMPFAT".getBytes(java.nio.charset.StandardCharsets.US_ASCII)))
            throw new IOException("Invalid FAT stub");
    }
    private static void sync(Path path) throws IOException {
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ)) {
            channel.force(true);
        }
    }
    private static VirtualSdGenerationStore.Generation advance(VirtualSdGenerationStore store)
            throws IOException {
        VirtualSdGenerationStore.WorkingSession working = store.openSession();
        try (FileChannel out = FileChannel.open(working.imageFile, StandardOpenOption.WRITE)) {
            out.position(4096);
            out.write(ByteBuffer.wrap(new byte[]{19}));
            out.force(true);
        }
        return store.commit(working, new VirtualSdGenerationStore.CoreCloseReceipt(1,4,0,0,
                BYTES,0,0,0,0,false,false,true,true,true,true,true,true));
    }
}
