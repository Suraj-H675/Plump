package dev.plump.emulator;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;

/** A permanent cooperative POSIX record-lock inode, with one descriptor per JVM.
 * All cooperating callers must use this gate, including read-only lock probes.
 * App-private lock files must never be renamed, unlinked or hard-linked.
 */
final class PermanentFileLease implements AutoCloseable {
    static final class Busy extends IOException {
        Busy() { super("Storage lock busy"); }
    }
    private static final class Identity {
        final long dev, ino;
        Identity(long dev, long ino) { this.dev=dev; this.ino=ino; }
        @Override public boolean equals(Object other) {
            return other instanceof Identity && ((Identity)other).dev==dev &&
                    ((Identity)other).ino==ino;
        }
        @Override public int hashCode() { return Long.hashCode(dev)*31+Long.hashCode(ino); }
    }
    private static final Map<Path,Identity> LOCAL = new HashMap<>();
    private final Path path;
    private final Identity identity;
    private final FileChannel channel;
    private final FileLock lock;
    private boolean closed;

    private PermanentFileLease(Path path, Identity identity, FileChannel channel, FileLock lock) {
        this.path=path; this.identity=identity; this.channel=channel; this.lock=lock;
    }

    private static Identity identity(Path path) throws IOException {
        if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Lock is not a regular file");
        try {
            Map<String,Object> a=Files.readAttributes(path,"unix:dev,ino,nlink,size",
                    LinkOption.NOFOLLOW_LINKS);
            if (((Number)a.get("nlink")).longValue()!=1 ||
                    ((Number)a.get("size")).longValue()!=0)
                throw new IOException("Lock must be empty and singly linked");
            return new Identity(((Number)a.get("dev")).longValue(),((Number)a.get("ino")).longValue());
        } catch (UnsupportedOperationException | IllegalArgumentException unsupported) {
            // Keep Android-only linkage out of the ordinary host JVM path.
            try { return AndroidIdentity.read(path); }
            catch (LinkageError error) { throw new IOException("Lock identity unavailable",error); }
        }
    }

    private static final class AndroidIdentity {
        static Identity read(Path path) throws IOException {
            try {
                android.system.StructStat s=android.system.Os.lstat(path.toString());
                if (!android.system.OsConstants.S_ISREG(s.st_mode) || s.st_nlink!=1 || s.st_size!=0)
                    throw new IOException("Lock must be empty and singly linked");
                return new Identity(s.st_dev,s.st_ino);
            } catch (android.system.ErrnoException error) {
                throw new IOException("Lock identity unavailable",error);
            }
        }
    }

    static PermanentFileLease acquire(Path requested, boolean create, boolean wait) throws IOException {
        Path absolute=requested.toAbsolutePath().normalize();
        Path path=absolute.getParent().toRealPath().resolve(absolute.getFileName());
        Identity id;
        FileChannel channel;
        synchronized (LOCAL) {
            // Check canonical name BEFORE creating/opening any descriptor.
            if (LOCAL.containsKey(path)) throw new Busy();
            if (create && Files.notExists(path,LinkOption.NOFOLLOW_LINKS)) {
                try { Files.createFile(path); }
                catch (FileAlreadyExistsException raced) { /* Another process created it. */ }
            }
            id=identity(path);
            if (LOCAL.containsValue(id)) throw new Busy();
            LOCAL.put(path,id);
            try {
                channel=FileChannel.open(path,StandardOpenOption.READ,StandardOpenOption.WRITE,
                        LinkOption.NOFOLLOW_LINKS);
            } catch (IOException | RuntimeException failure) {
                LOCAL.remove(path);
                throw failure;
            }
        }
        try {
            if (!id.equals(identity(path))) throw new IOException("Lock inode changed during acquisition");
            FileLock lock=wait ? channel.lock() : channel.tryLock();
            if (lock==null) throw new Busy();
            if (!id.equals(identity(path))) throw new IOException("Lock inode changed during acquisition");
            return new PermanentFileLease(path,id,channel,lock);
        } catch (IOException | RuntimeException failure) {
            try { channel.close(); } catch (IOException close) { failure.addSuppressed(close); }
            finally { synchronized (LOCAL) { if (!channel.isOpen()) LOCAL.remove(path,id); } }
            if (failure instanceof OverlappingFileLockException) throw new Busy();
            throw failure;
        }
    }

    void requireValid() throws IOException {
        synchronized (LOCAL) {
            if (closed || !identity.equals(LOCAL.get(path)) || !lock.isValid() ||
                    !identity.equals(identity(path)))
                throw new IOException("Storage lock identity or ownership changed");
        }
    }

    @Override public void close() throws IOException {
        synchronized (LOCAL) {
            if (closed) return;
            closed=true;
            // Keep the registry entry until the descriptor is actually closed.
            IOException failure=null;
            try { lock.release(); } catch (IOException e) { failure=e; }
            try { channel.close(); } catch (IOException e) {
                if (failure==null) failure=e; else failure.addSuppressed(e);
            } finally { if (!channel.isOpen()) LOCAL.remove(path,identity); }
            if (failure!=null) throw failure;
        }
    }
}
