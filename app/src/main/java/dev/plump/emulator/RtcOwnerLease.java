package dev.plump.emulator;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.HashSet;
import java.util.Set;

/**
 * Cooperative RTC writers share this stable app-private lock. Path file keys
 * are checked before/open/after; Java does not prove handle identity against
 * a hostile same-user directory swap. Unknown identity fails closed.
 */
final class RtcOwnerLease implements RtcAdmissionController.Lease {
    // On POSIX, closing a second descriptor for the same inode can release
    // a process's fcntl lock. Cooperative RTC acquisition must claim first.
    private static final Set<Object> LOCAL_ROOTS=new HashSet<>(),LOCAL_FILES=new HashSet<>();
    private static synchronized void claimRoot(Object root) throws Busy {
        if(!LOCAL_ROOTS.add(root))throw new Busy(true);
    }
    private static synchronized void claimFile(Object key) throws Busy {
        if(!LOCAL_FILES.add(key))throw new Busy(true);
    }
    private static synchronized void unclaim(Object root,Object key) {
        LOCAL_ROOTS.remove(root);LOCAL_FILES.remove(key);
    }
    static final class Busy extends IOException {
        final boolean sameProcess;
        Busy(boolean sameProcess) {
            super(sameProcess ? "RTC owner already held in this process" : "RTC owner held by another process");
            this.sameProcess=sameProcess;
        }
    }
    private final Path root,path;
    private final Object rootKey,pathKey;
    private final FileChannel channel;
    private final FileLock lock;
    private RtcAdmissionController.Binding binding;
    private boolean frozen,released;

    private RtcOwnerLease(Path root,Path path,Object rootKey,Object pathKey,
                          FileChannel channel,FileLock lock,RtcAdmissionController.Binding binding) {
        this.root=root;this.path=path;this.rootKey=rootKey;this.pathKey=pathKey;
        this.channel=channel;this.lock=lock;this.binding=binding;
    }

    private static BasicFileAttributes attrs(Path path) throws IOException {
        return Files.readAttributes(path,BasicFileAttributes.class,LinkOption.NOFOLLOW_LINKS);
    }
    private static Object rootKey(Path root) throws IOException {
        NativeStorePaths.requireAnchor(root);
        BasicFileAttributes a=attrs(root);
        if(!a.isDirectory() || a.isSymbolicLink() || a.fileKey()==null)
            throw new IOException("RTC lock root has no verified stable file identity");
        return a.fileKey();
    }
    private static Object lockKey(Path path) throws IOException {
        BasicFileAttributes a=attrs(path);
        if(!a.isRegularFile() || a.isSymbolicLink() || a.size()!=0 || a.fileKey()==null)
            throw new IOException("RTC lock is not a verified stable empty regular file");
        return a.fileKey();
    }
    static RtcOwnerLease acquire(Path root,RtcAdmissionController.Binding binding,
                                 RtcSaveJournal.OwnerGuard reservation) throws IOException {
        if(binding==null || reservation==null)throw new IOException("RTC reservation missing");
        reservation.require();
        Object rootIdentity=rootKey(root); // refuse unsupported identity before creating anything
        Path path=root.resolve("rtc-session.lock");
        claimRoot(rootIdentity); // even a missing/replaced lock path cannot mutate a held root
        Object before=null;
        boolean fileClaimed=false;
        FileChannel channel=null;
        FileLock lock=null;
        boolean accepted=false;
        try {
            try { before=lockKey(path); }
            catch(NoSuchFileException absent) {
                reservation.require();
                if(!rootIdentity.equals(rootKey(root)))throw new IOException("RTC lock root replaced");
                try { Files.createFile(path); }
                catch(FileAlreadyExistsException competing) { /* cooperative creator won; verify below */ }
                before=lockKey(path);
            }
            claimFile(before);
            fileClaimed=true;
            channel=FileChannel.open(path,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS);
            if(!rootIdentity.equals(rootKey(root)) || !before.equals(lockKey(path)))
                throw new IOException("RTC lock path replaced before acquisition");
            try { lock=channel.tryLock(); }
            catch(OverlappingFileLockException overlap) { throw new Busy(true); }
            if(lock==null)throw new Busy(false);
            reservation.require();
            if(!rootIdentity.equals(rootKey(root)) || !before.equals(lockKey(path)))
                throw new IOException("RTC lock path replaced during acquisition");
            RtcOwnerLease lease=new RtcOwnerLease(root,path,rootIdentity,before,channel,lock,binding);
            accepted=true;
            return lease;
        } finally {
            if(!accepted) {
                // Do not clear the claim if actual channel cleanup is uncertain.
                try { if(lock!=null)lock.release(); }
                finally { if(channel!=null)channel.close(); }
                unclaim(rootIdentity,fileClaimed?before:null);
            }
        }
    }

    @Override public synchronized void require(RtcAdmissionController.Binding expected,
                                                RtcSaveJournal.OwnerGuard owner) throws IOException {
        if(released || frozen || !binding.same(expected))throw new IOException("RTC lease binding unavailable");
        try {
            owner.require();
            if(!channel.isOpen() || !lock.isValid() || !rootKey.equals(rootKey(root)) ||
                    !pathKey.equals(lockKey(path)))throw new IOException("RTC lease identity changed");
        } catch(IOException | RuntimeException failure) {
            frozen=true;
            throw failure;
        }
    }
    @Override public synchronized void rebind(RtcAdmissionController.Binding expected,
                                               RtcAdmissionController.Binding incoming,
                                               RtcSaveJournal.OwnerGuard oldOwner,
                                               RtcSaveJournal.OwnerGuard newOwner) throws IOException {
        require(expected,oldOwner);
        newOwner.require();
        binding=incoming;
    }
    @Override public synchronized void release(RtcAdmissionController.Binding expected,
                                                RtcSaveJournal.OwnerGuard owner) throws IOException {
        require(expected,owner);
        try {
            lock.release();
            released=true; // a later close failure cannot be described as held custody
            channel.close();
            unclaim(rootKey,pathKey);
        } catch(IOException | RuntimeException failure) { frozen=true; throw failure; }
        // Never delete, rename or truncate the stable lock file.
    }
    @Override public synchronized void freeze() { frozen=true; }
}
