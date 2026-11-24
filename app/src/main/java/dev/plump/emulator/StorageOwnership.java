package dev.plump.emulator;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Set;

/**
 * Cooperative namespace/admission lease, NOT a save journal or disk reservation.
 * The permanent lock inode is never removed. Hold across admission AND allocation,
 * not across gameplay. Existing branch locks remain the save authority.
 */
final class StorageOwnership {
    static final String LOCK_NAME = "E4K_STORAGE.lock";
    static final int MAX_OBJECTS = 50_000;
    interface Operation<T> { T run() throws IOException; }
    interface Allocation { long bytes(Path path) throws IOException; }
    static final class Admission {
        final long allocated,prospective,filesystem,platform;
        Admission(long allocated,long prospective,long filesystem,long platform) {
            this.allocated=allocated;this.prospective=prospective;
            this.filesystem=filesystem;this.platform=platform;
        }
    }
    private static final Set<Path> LOCAL_HELD = new HashSet<>();
    private final Path root;
    private final long budget, floor;
    private final StorageCapacity.Probe available, allocatable;
    private final Allocation allocation;
    private final ThreadLocal<Boolean> held = new ThreadLocal<>();

    StorageOwnership(Path root, long budget, long floor, StorageCapacity.Probe available,
                     StorageCapacity.Probe allocatable, Allocation allocation) throws IOException {
        this.root = root.toAbsolutePath().normalize();
        for (Path p = this.root; p != null; p = p.getParent())
            if (Files.isSymbolicLink(p)) throw new IOException("Linked storage ownership root");
        if (!Files.isDirectory(this.root, LinkOption.NOFOLLOW_LINKS) || budget <= 0 || floor < 0 ||
                available == null || allocatable == null || allocation == null)
            throw new IOException("Invalid storage ownership configuration");
        this.budget=budget; this.floor=floor;
        this.available=available; this.allocatable=allocatable; this.allocation=allocation;
    }

    <T> T run(VirtualSdGenerationStore.TransactionControl control, Operation<T> action) throws IOException {
        control.checkCancellation();
        // Only lexical nesting on this same coordinator/thread can reuse a lease.
        if (Boolean.TRUE.equals(held.get())) return action.run();
        Path lockPath=root.resolve(LOCK_NAME);
        // Do not open another descriptor for the same inode inside this JVM.
        // POSIX process-owned record locks can be affected by descriptor closure.
        synchronized (LOCAL_HELD) {
            if (!LOCAL_HELD.add(root)) throw new IOException("Storage ownership busy");
        }
        try {
            if (Files.isSymbolicLink(lockPath)) throw new IOException("Linked storage ownership lock");
            try (FileChannel channel=FileChannel.open(lockPath, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isRegularFile(lockPath, LinkOption.NOFOLLOW_LINKS) || channel.size()!=0)
                    throw new IOException("Invalid storage ownership lock");
                try (FileLock lease=channel.tryLock()) {
                    if (lease==null) throw new IOException("Storage ownership busy");
                    held.set(true);
                    try {
                        control.checkCancellation();
                        return action.run();
                    } finally { held.remove(); }
                } catch (OverlappingFileLockException busy) {
                    throw new IOException("Storage ownership busy",busy);
                }
            }
        } finally {
            synchronized (LOCAL_HELD) { LOCAL_HELD.remove(root); }
        }
    }

    void requireHeld() throws IOException {
        if (!Boolean.TRUE.equals(held.get())) throw new IOException("Storage operation lacks ownership");
    }

    void requirePath(Path path) {
        Path normalized=path.toAbsolutePath().normalize();
        if (!normalized.startsWith(root) || normalized.equals(root))
            throw new IllegalArgumentException("Storage target outside ownership root");
    }

    /** Includes directory/metadata blocks and all unresolved private objects. */
    long allocatedBytes() throws IOException {
        requireHeld();
        long total=0;
        int count=0;
        try (var paths=Files.walk(root)) {
            for (Path p:(Iterable<Path>)paths::iterator) {
                if (++count>MAX_OBJECTS || root.relativize(p).getNameCount()>32)
                    throw new IOException("Storage accounting scope exceeds bounded inventory");
                if (Files.isSymbolicLink(p) || !(Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS) ||
                        Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)))
                    throw new IOException("Untrusted object in storage accounting");
                long bytes=allocation.bytes(p);
                if (bytes<0) throw new IOException("Invalid allocated byte count");
                total=Math.addExact(total,bytes);
            }
        } catch (ArithmeticException | java.io.UncheckedIOException error) {
            throw new IOException("Storage allocation accounting failed",error);
        }
        return total;
    }

    /**
     * Prospective bytes are all simultaneous remaining allocations, not their
     * likely sparse sizes. One caller owns the admission/allocation interval.
     * Already materialized bytes are counted by the next live scan.
     */
    Admission require(long prospective) throws IOException {
        requireHeld();
        if (prospective<0) throw new IOException("Invalid prospective allocation");
        try {
            long current=allocatedBytes();
            long required=Math.addExact(floor,prospective);
            long filesystem=available.bytes(root), platform=allocatable.bytes(root);
            if (Math.addExact(current,prospective)>budget ||
                    filesystem<required || platform<required)
                throw new IOException("Coordinated storage capacity denied: allocated="+current+
                        " prospective="+prospective+" budget="+budget);
            return new Admission(current,prospective,filesystem,platform);
        } catch (RuntimeException error) {
            throw new IOException("Storage admission probe failed",error);
        }
    }
}
