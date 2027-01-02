package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * RTC-only journal adapter. Caller must maintain an exclusive owner throughout
 * admission and publication; this class does not establish a cross-process lease.
 * Any failed publication freezes this instance for explicit recovery by its owner.
 */
final class RtcSaveJournal {
    interface OwnerGuard { void require() throws IOException; }
    private final Path root, directory;
    private final String core, rom;
    private final OwnerGuard owner;
    private final GameSaveStore store;
    private long generation;
    private String digest = "-";
    private byte[] pair;
    private boolean frozen;

    private RtcSaveJournal(Path root, Path directory, String core, String rom,
                           OwnerGuard owner, GameSaveStore store) {
        this.root=root; this.directory=directory; this.core=core;
        this.rom=rom; this.owner=owner; this.store=store;
    }

    static RtcSaveJournal open(Path root, String core, String rom, boolean freshConsent,
                               OwnerGuard owner, GameSaveStore.DirectorySync sync,
                               GameSaveStore.FailureInjector faults) throws IOException {
        RtcSavePair.identity(core); RtcSavePair.identity(rom);
        if (root==null || owner==null || sync==null || faults==null)
            throw new IOException("RTC save owner or storage unavailable");
        owner.require();
        NativeStorePaths.requireAnchor(root);
        Path parent=root.resolve("rtc-native-saves"), directory=parent.resolve(core);
        ensureDirectory(parent,freshConsent,owner,sync);
        ensureDirectory(directory,freshConsent,owner,sync);
        requireNamespace(root,directory);
        GameSaveStore store=new GameSaveStore(directory.toFile(),sync,faults,false,
                slot->Files.newInputStream(slot.toPath(),LinkOption.NOFOLLOW_LINKS));
        RtcSaveJournal journal=new RtcSaveJournal(root,directory,core,rom,owner,store);
        journal.adopt(journal.readBound(freshConsent));
        return journal;
    }

    private static BasicFileAttributes attributes(Path path) throws IOException {
        try { return Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS); }
        catch (NoSuchFileException absent) { return null; }
    }

    private static void ensureDirectory(Path path, boolean create, OwnerGuard owner,
                                        GameSaveStore.DirectorySync sync) throws IOException {
        BasicFileAttributes info=attributes(path);
        if (info==null) {
            if (!create) throw new IOException("RTC save namespace is absent; fresh consent required");
            owner.require();
            NativeStorePaths.requireAnchor(path.getParent());
            Files.createDirectory(path);
            sync.sync(path.getParent().toFile());
            info=attributes(path);
        }
        if (info==null || !info.isDirectory() || info.isSymbolicLink())
            throw new IOException("RTC save namespace is not a verified directory");
    }

    private static void requireNamespace(Path root, Path directory) throws IOException {
        NativeStorePaths.requireAnchor(root);
        if (!directory.getParent().equals(root.resolve("rtc-native-saves")) ||
                !directory.equals(directory.normalize()))
            throw new IOException("Unexpected RTC save namespace");
        NativeStorePaths.requireAnchor(directory);
    }

    private boolean checkPaths() throws IOException {
        requireNamespace(root,directory);
        boolean absent=true;
        for (String suffix:new String[]{".0.sav",".1.sav",".history"}) {
            BasicFileAttributes info=attributes(directory.resolve(rom+suffix));
            if (info==null) continue;
            if (!info.isRegularFile() || info.isSymbolicLink())
                throw new IOException("RTC save path is not a verified regular file");
            absent=false;
        }
        // Interrupted first publication is not proof of a genuinely fresh save.
        try (DirectoryStream<Path> pending=Files.newDirectoryStream(directory,rom+".*.pending")) {
            if (pending.iterator().hasNext()) throw new IOException("Unresolved RTC publication evidence exists");
        }
        return absent;
    }

    private static final class Bound {
        final long generation;
        final String digest;
        final byte[] pair;
        Bound(long generation,String digest,byte[] pair) {
            this.generation=generation; this.digest=digest; this.pair=pair;
        }
    }

    private Bound readBound(boolean freshConsent) throws IOException {
        owner.require();
        boolean absent=checkPaths();
        GameSaveStore.Recovery recovery=store.load(rom);
        if (recovery.status==GameSaveStore.Status.AVAILABLE) {
            if (absent || recovery.warning!=null || !store.hasValidHistoryReceipt(rom) ||
                    recovery.generation<=0)
                throw new IOException("RTC save history needs explicit recovery");
            byte[] decoded=RtcSavePair.decode(core,rom,recovery.bytes);
            return new Bound(recovery.generation,sha(recovery.bytes),decoded);
        }
        if (recovery.status==GameSaveStore.Status.UNKNOWN && recovery.warning==null &&
                freshConsent && absent && checkPaths())
            return new Bound(0,"-",null);
        throw new IOException("RTC save cannot be safely loaded; existing recovery evidence retained");
    }

    private void adopt(Bound bound) {
        generation=bound.generation; digest=bound.digest;
        pair=bound.pair==null?null:bound.pair.clone();
    }

    synchronized void publish(byte[] rawPair) throws IOException {
        if (frozen) throw new IOException("RTC save owner is frozen pending explicit recovery");
        try {
            byte[] encoded=RtcSavePair.encode(core,rom,rawPair);
            Bound current=readBound(generation==0);
            if (current.generation!=generation || !current.digest.equals(digest))
                throw new IOException("RTC save binding changed before publication");
            owner.require();
            store.writeBound(rom,encoded,generation,digest);
            Bound after=readBound(false);
            if (after.generation!=generation+1 || !after.digest.equals(sha(encoded)) ||
                    !MessageDigest.isEqual(after.pair,RtcSavePair.decode(core,rom,encoded)))
                throw new IOException("RTC save publication readback mismatch");
            adopt(after);
        } catch (IOException | RuntimeException failure) {
            frozen=true;
            throw failure;
        }
    }

    synchronized long generation() { return generation; }
    synchronized byte[] currentPair() { return pair==null?null:pair.clone(); }
    synchronized boolean frozen() { return frozen; }

    private static String sha(byte[] bytes) {
        try {
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder hex=new StringBuilder(64);
            for(byte b:digest) hex.append(Character.forDigit((b>>>4)&15,16)).append(Character.forDigit(b&15,16));
            return hex.toString();
        } catch(NoSuchAlgorithmException unavailable) { throw new AssertionError(unavailable); }
    }
}
