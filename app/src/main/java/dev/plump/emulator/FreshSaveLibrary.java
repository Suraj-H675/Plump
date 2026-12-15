package dev.plump.emulator;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/** A save namespace for the rebuilt cores, never a migration or proof of battery ownership. */
final class FreshSaveLibrary {
    private static final String COHORT = "plump-library-v1", STORE = "data", MARKER = "created";
    interface Sync {
        void directory(Path directory) throws IOException;
        default void file(FileChannel file) throws IOException { file.force(true); }
    }
    static final class NewLibrary extends IOException {
        NewLibrary() { super("Create a new local save library before opening a game."); }
    }

    private final Path legacy, noBackup;
    private final byte[] record;
    private final boolean looksNew;
    private final Sync sync;

    FreshSaveLibrary(Path legacy, Path noBackup, String application, long installed, long updated,
                     String gba, String ds, Sync sync) throws IOException {
        if (legacy.getParent()==null || !legacy.isAbsolute() || !legacy.equals(legacy.normalize()) ||
                !legacy.getFileName().toString().equals("files") ||
                !noBackup.equals(legacy.resolveSibling("no_backup")) ||
                application==null || !application.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+") ||
                installed<=0 || updated<=0 ||
                gba==null || !gba.matches("[0-9a-f]{64}") || ds==null || !ds.matches("[0-9a-f]{64}"))
            throw new IOException("Cannot verify the local save location or installed core set.");
        // Android records both times using its wall clock. Its direction says
        // nothing about the existing marker; unequal times still forbid enrollment.
        this.legacy=legacy; this.noBackup=noBackup; this.sync=sync; this.looksNew=installed==updated;
        record=("Plump local save library v1\n"+application+"\n"+installed+"\n"+gba+"\n"+ds+"\n")
                .getBytes(StandardCharsets.US_ASCII);
    }

    private void checkRoots() throws IOException {
        if(!directory(legacy) || !directory(noBackup))
            throw new IOException("Cannot verify the local save location.");
        if(!only(legacy) || !only(noBackup,COHORT))
            throw new IOException("Existing local data was found. This build left it untouched.");
    }

    Path open() throws IOException {
        checkRoots();
        Path cohort=noBackup.resolve(COHORT), data=cohort.resolve(STORE), marker=cohort.resolve(MARKER);
        if(Files.notExists(cohort,LinkOption.NOFOLLOW_LINKS)) {
            if(!looksNew) throw new IOException("This is an update without a verified save library. No saves were changed.");
            throw new NewLibrary();
        }
        if(!directory(cohort) || !only(cohort,STORE,MARKER) || !directory(data) ||
                !Files.isRegularFile(marker,LinkOption.NOFOLLOW_LINKS))
            throw new IOException("The local save library is incomplete. Its files were left untouched.");
        // Use a fixed read bound. Never treat unknown data, a prefix, or a link as enrollment.
        try(FileChannel f=FileChannel.open(marker,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)) {
            ByteBuffer b=ByteBuffer.allocate(record.length+1);
            while(b.hasRemaining() && f.read(b)>0) { }
            if(b.position()!=record.length || !Arrays.equals(Arrays.copyOf(b.array(),record.length),record))
                throw new IOException("The save library belongs to a different installation or core set.");
        }
        // A previous creator may have reported a failed final directory sync. A readable
        // marker alone is not evidence that its entry and the store survived publication.
        sync.directory(cohort);
        sync.directory(noBackup);
        return data;
    }

    /** Only called after the user chooses a new library. An unexpected file is never replaced. */
    Path create() throws IOException {
        try { return open(); } catch(NewLibrary affirmativeChoiceRequired) { /* fresh empty roots */ }
        Path cohort=noBackup.resolve(COHORT);
        Files.createDirectory(cohort); // Atomic exclusive reservation; competing writers fail without alteration.
        sync.directory(noBackup);
        Files.createDirectory(cohort.resolve(STORE));
        // Do not expose an enrollment record until its contents have reached storage.
        // If interrupted, the pending file remains unrecognized; do not repair or adopt it.
        Path pending=cohort.resolve("created.pending"), marker=cohort.resolve(MARKER);
        try(FileChannel f=FileChannel.open(pending,StandardOpenOption.WRITE,StandardOpenOption.CREATE_NEW)) {
            ByteBuffer b=ByteBuffer.wrap(record);
            while(b.hasRemaining()) f.write(b);
            sync.file(f);
        }
        Files.move(pending,marker,StandardCopyOption.ATOMIC_MOVE);
        return open();
    }

    private static boolean directory(Path dir) { return Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS); }
    private static boolean only(Path dir,String... allowed) throws IOException {
        try(DirectoryStream<Path> entries=Files.newDirectoryStream(dir)) {
            for(Path entry:entries) if(!Arrays.asList(allowed).contains(entry.getFileName().toString())) return false;
        }
        return true;
    }
}
