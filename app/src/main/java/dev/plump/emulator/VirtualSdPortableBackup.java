package dev.plump.emulator;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Single-document, offline ZIP envelope around the authoritative E4C v1 manifest.
 * The ZIP is transport only; VirtualSdBackupStore still determines game/native
 * authority and publishes a fresh branch through VirtualSdGenerationStore.
 * This class has no Android dependencies, so SAF failure behavior is host-testable.
 */
final class VirtualSdPortableBackup {
    static final String MANIFEST = "backup.vsdb";
    static final String IMAGE = VirtualSdGenerationStore.IMAGE_RELATIVE;
    static final long MAX_IMAGE = VirtualSdFat16Validator.IMAGE_BYTES;
    static final long MAX_ZIP = MAX_IMAGE + 4L * 1024 * 1024;
    private static final int CHUNK = 64 * 1024;

    interface OutputTarget { OutputStream open() throws IOException; }
    interface InputSource { InputStream open() throws IOException; }
    interface Fault { void hit(String stage) throws IOException; }
    static final Fault NO_FAULT = stage -> { };

    enum Readback { VERIFIED_AFTER_CLEAN_WRITE, READABLE_AFTER_WRITE_ERROR }

    static final class Verified {
        final VirtualSdBackupStore.Snapshot snapshot;
        final String archiveSha256;
        final long archiveBytes;
        Verified(VirtualSdBackupStore.Snapshot snapshot, String archiveSha256, long archiveBytes) {
            this.snapshot = snapshot;
            this.archiveSha256 = archiveSha256;
            this.archiveBytes = archiveBytes;
        }
    }

    static final class Export {
        final Verified verified;
        final Readback status;
        final IOException writeError;
        Export(Verified verified, Readback status, IOException writeError) {
            this.verified = verified;
            this.status = status;
            this.writeError = writeError;
        }
    }

    /**
     * SAF output is a newly user-selected document. A provider may lack atomic
     * publication/fsync; verified means bytes are readable through its own URI,
     * not that provider durability after power loss was demonstrated.
     */
    static Export export(OutputTarget destination, InputSource reopen,
                         VirtualSdBackupStore backups, VirtualSdBackupStore.Snapshot source,
                         CheckpointStore.Identity identity, Path privateWork,
                         Fault fault) throws IOException {
        if (destination == null || reopen == null || backups == null || source == null ||
                identity == null || privateWork == null || fault == null)
            throw new IOException("Portable export input unavailable");
        backups.requireProspective(2*MAX_ZIP+MAX_IMAGE);
        backups.requireScratch(privateWork);
        VirtualSdBackupStore.Snapshot original = backups.verify(source.directory, identity);
        if (!sameSource(original, source)) throw new IOException("Export source changed");
        // A provider can truncate on open; touch it only after local capacity,
        // scratch and exact source checks have all succeeded.
        OutputStream output = destination.open();
        if (output == null) throw new IOException("Selected portable document is not writable");
        IOException writing = null;
        // Zip close can fail while finishing the central directory, before it
        // closes the delegate. The outer scope always closes the provider once.
        try (OutputStream closeable = output;
             ZipOutputStream zip = new ZipOutputStream(new FilterOutputStream(closeable) {
                 @Override public void write(byte[] bytes, int offset, int length) throws IOException {
                     out.write(bytes, offset, length);
                 }
                 @Override public void close() { /* Outer scope owns the provider. */ }
             })) {
            zip.setLevel(1);
            writeEntry(zip, MANIFEST, original.directory.resolve(MANIFEST),
                    VirtualSdBackupStore.MAX_METADATA_BYTES, fault);
            writeEntry(zip, IMAGE, original.image, original.imageBytes, fault);
            fault.hit("BEFORE_FINAL_ZIP");
            zip.finish();
        } catch (IOException | RuntimeException failure) {
            writing = failure instanceof IOException ? (IOException) failure :
                    new IOException("Portable provider write failed", failure);
        }
        try (InputStream actualProvider = reopen.open()) {
            if (actualProvider == null) throw new IOException("Selected provider cannot be read back");
            Verified checked = receive(actualProvider, backups, identity, privateWork, false, fault);
            if (!sameSource(original, checked.snapshot))
                throw new IOException("Selected SAF provider returned a different native save");
            return new Export(checked, writing == null ? Readback.VERIFIED_AFTER_CLEAN_WRITE :
                    Readback.READABLE_AFTER_WRITE_ERROR, writing);
        } catch (IOException | RuntimeException readback) {
            if (writing != null) readback.addSuppressed(writing);
            throw new IOException("Portable export is NOT VERIFIED through the selected " +
                    "provider; keep the document for inspection but do not rely on it", readback);
        }
    }

    /**
     * Read a SAF stream into a bounded private ZIP, validate central directory
     * and CRCs, extract to a private .stage-UUID directory, validate the exact
     * E4C manifest + native image, then optionally publish a new private backup.
     * No canonical or branch HEAD is changed by import.
     */
    static Verified receive(InputStream provider, VirtualSdBackupStore backups,
                            CheckpointStore.Identity identity, Path privateWork,
                            boolean publish, Fault fault) throws IOException {
        if (provider == null || backups == null || identity == null ||
                privateWork == null || fault == null)
            throw new IOException("Portable input unavailable");
        backups.requireProspective(MAX_ZIP+MAX_IMAGE);
        backups.requireScratch(privateWork);
        if (Files.isSymbolicLink(privateWork)) throw new IOException("Linked import scratch directory");
        Files.createDirectories(privateWork);
        Path zipFile = privateWork.resolve("portable-" + UUID.randomUUID() + ".zip");
        Path exclusiveUnpublishedStage = null;
        boolean publicationAttempted = false;
        String zipSha;
        long zipBytes = 0;
        try {
            MessageDigest digest = digest();
            try (FileChannel file = FileChannel.open(zipFile,
                    StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                byte[] bytes = new byte[CHUNK];
                for (int n; (n = provider.read(bytes)) != -1;) {
                    if (n <= 0 || n > bytes.length)
                        throw new IOException("Portable provider stream made no valid progress");
                    zipBytes += n;
                    if (zipBytes > MAX_ZIP) throw new IOException("Portable ZIP exceeds bounded size");
                    fault.hit("DURING_PROVIDER_COPY");
                    digest.update(bytes, 0, n);
                    ByteBuffer buffer = ByteBuffer.wrap(bytes, 0, n);
                    while (buffer.hasRemaining()) file.write(buffer);
                }
                file.force(true);
            }
            zipSha = hex(digest.digest());
            fault.hit("AFTER_PROVIDER_COPY");
            if (zipBytes < 22) throw new IOException("Truncated portable ZIP");
            try (ZipFile archive = openStrict(zipFile)) {
                ZipEntry manifest = archive.getEntry(MANIFEST);
                byte[] metadata = readMetadata(archive, manifest);
                String id = VirtualSdBackupStore.manifestBackupId(metadata);
                Path exportRoot = backups.rootDirectory();
                if (Files.isSymbolicLink(exportRoot))
                    throw new IOException("Linked private backup root");
                boolean existed = Files.isDirectory(exportRoot, LinkOption.NOFOLLOW_LINKS);
                Files.createDirectories(exportRoot);
                if (!existed) backups.syncDirectory().sync(exportRoot.getParent());
                Path stage = exportRoot.resolve(".stage-" + id);
                Path published = exportRoot.resolve("backup-" + id);
                if (Files.exists(stage, LinkOption.NOFOLLOW_LINKS) ||
                        (publish && Files.exists(published, LinkOption.NOFOLLOW_LINKS)))
                    throw new IOException("Backup UUID already exists or has unfinished staging; do not overwrite");
                Files.createDirectory(stage);
                exclusiveUnpublishedStage = stage; // CREATE_NEW-like exclusive ownership proven.
                backups.syncDirectory().sync(exportRoot);
                Path stageImage = stage.resolve(IMAGE);
                Files.createDirectories(stageImage.getParent());
                writeFile(stage.resolve(MANIFEST), metadata);
                copyVerifiedEntry(archive, archive.getEntry(IMAGE), stageImage, MAX_IMAGE, fault);
                backups.syncDirectory().sync(stageImage.getParent());
                backups.syncDirectory().sync(stage);
                fault.hit("BEFORE_STAGE_VERIFY");
                VirtualSdBackupStore.Snapshot staged = backups.verifyStaged(stage, identity);
                fault.hit("AFTER_STAGE_VERIFY");
                if (!publish) {
                    // This staging is owned by this single provider verification:
                    // it was NEVER a backup authority and can be removed safely.
                    Files.delete(stageImage);
                    Files.delete(stageImage.getParent());
                    Files.delete(stage.resolve(MANIFEST));
                    Files.delete(stage);
                    backups.syncDirectory().sync(exportRoot);
                    return new Verified(staged, zipSha, zipBytes);
                }
                fault.hit("BEFORE_IMPORT_PUBLISH");
                publicationAttempted = true;
                try {
                    Files.move(stage, published, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
                    throw new IOException("Private backup publish requires atomic rename", unsupported);
                }
                backups.syncDirectory().sync(exportRoot);
                fault.hit("AFTER_IMPORT_PUBLISH");
                VirtualSdBackupStore.Snapshot imported = backups.verify(published, identity);
                if (!sameSource(staged, imported)) throw new IOException("Imported backup changed at publication");
                return new Verified(imported, zipSha, zipBytes);
            }
        } catch (IOException | RuntimeException unexpected) {
            IOException failure = unexpected instanceof IOException ? (IOException) unexpected :
                    new IOException("Invalid portable backup archive", unexpected);
            // The failed wrong-ROM E4D import left an entire 128 MiB
            // .stage-UUID image. Deletion is safe ONLY if this invocation
            // exclusively created it and NEVER attempted publication.
            // A rename/sync/after-publish failure is intentionally preserved.
            if (exclusiveUnpublishedStage != null && !publicationAttempted) {
                try {
                    discardExactNeverPublishedStage(exclusiveUnpublishedStage,
                            backups.rootDirectory(), backups.syncDirectory());
                } catch (IOException cleanupError) {
                    // One injectable DirectorySync may throw the *same*
                    // IOException instance during original staging and retry
                    // cleanup. Throwable.addSuppressed(this) throws an
                    // IllegalArgumentException and masks our true failure.
                    // Never suppress an exception into itself.
                    if (cleanupError != failure) failure.addSuppressed(cleanupError);
                }
            }
            throw failure;
        } finally {
            Files.deleteIfExists(zipFile); // Only our uniquely generated scratch ZIP.
        }
    }

    private static void discardExactNeverPublishedStage(Path stage, Path root,
            VirtualSdGenerationStore.DirectorySync sync) throws IOException {
        if (!stage.getParent().equals(root) ||
                !stage.getFileName().toString().matches("[.]stage-[0-9a-f-]{36}") ||
                Files.exists(root.resolve("backup-" +
                        stage.getFileName().toString().substring(7)), LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Uncertain import stage ownership; preserve for recovery");
        if (Files.isSymbolicLink(stage) ||
                !Files.isDirectory(stage, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Unsafe import stage directory; preserve for recovery");
        Path metadata = stage.resolve(MANIFEST);
        Path folder = stage.resolve("melonDS DS");
        Path image = stage.resolve(IMAGE);
        // Validate the *whole* expected shape before deleting any file.
        try (var entries = Files.newDirectoryStream(stage)) {
            for (Path p : entries)
                if (Files.isSymbolicLink(p) || (!p.equals(metadata) && !p.equals(folder)))
                    throw new IOException("Unexpected import stage child; preserve for recovery");
        }
        if (Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(folder) ||
                    !Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Unexpected image directory; preserve for recovery");
            try (var entries = Files.newDirectoryStream(folder)) {
                for (Path p : entries)
                    if (Files.isSymbolicLink(p) || !p.equals(image))
                        throw new IOException("Unexpected image entry; preserve for recovery");
            }
        }
        for (Path p : new Path[]{metadata, image}) {
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS) &&
                    (Files.isSymbolicLink(p) || !Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)))
                throw new IOException("Unexpected import stage file; preserve for recovery");
        }
        Files.deleteIfExists(image);
        Files.deleteIfExists(metadata);
        if (Files.exists(folder, LinkOption.NOFOLLOW_LINKS)) Files.delete(folder);
        Files.delete(stage);
        sync.sync(root);
    }

    private static boolean sameSource(VirtualSdBackupStore.Snapshot left,
                                      VirtualSdBackupStore.Snapshot right) {
        return left.id.equals(right.id) &&
                left.sourceBranchId.equals(right.sourceBranchId) &&
                left.sourceSequence == right.sourceSequence &&
                left.sourceGenerationId.equals(right.sourceGenerationId) &&
                left.sourceManifestSha256.equals(right.sourceManifestSha256) &&
                left.imageBytes == right.imageBytes &&
                left.imageSha256.equals(right.imageSha256);
    }

    private static void writeEntry(ZipOutputStream zip, String name, Path source,
                                   long maximum, Fault fault) throws IOException {
        if (Files.isSymbolicLink(source) ||
                !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) ||
                Files.size(source) > maximum)
            throw new IOException("Invalid portable source " + name);
        zip.putNextEntry(new ZipEntry(name));
        try (InputStream input = Files.newInputStream(source)) {
            byte[] bytes = new byte[CHUNK];
            long total = 0;
            for (int n; (n = input.read(bytes)) != -1;) {
                total += n;
                if (total > maximum) throw new IOException("Portable source grew while streaming");
                fault.hit("DURING_PROVIDER_WRITE");
                zip.write(bytes, 0, n);
            }
            if (total != Files.size(source))
                throw new IOException("Portable input length changed while reading");
        }
        zip.closeEntry();
    }

    private static ZipFile openStrict(Path file) throws IOException {
        long size = Files.size(file);
        if (size < 22 || size > MAX_ZIP)
            throw new IOException("Portable ZIP length is out of bounds");
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            ByteBuffer first = ByteBuffer.allocate(4);
            channel.read(first, 0);
            if (!java.util.Arrays.equals(first.array(), new byte[]{'P','K',3,4}))
                throw new IOException("Unexpected ZIP prefix");
            ByteBuffer end = ByteBuffer.allocate(22);
            if (channel.read(end, size - 22) != 22 ||
                    end.array()[0] != 'P' || end.array()[1] != 'K' ||
                    end.array()[2] != 5 || end.array()[3] != 6 ||
                    end.array()[20] != 0 || end.array()[21] != 0)
                throw new IOException("Portable ZIP has an incomplete footer or trailing data");
        }
        ZipFile zip = new ZipFile(file.toFile());
        boolean good = false;
        try {
            Enumeration<? extends ZipEntry> files = zip.entries();
            Set<String> names = new HashSet<>();
            while (files.hasMoreElements()) {
                ZipEntry entry = files.nextElement();
                if (entry.isDirectory() || !names.add(entry.getName()) ||
                        !(MANIFEST.equals(entry.getName()) || IMAGE.equals(entry.getName())) ||
                        entry.getSize() < 0 || entry.getCompressedSize() < 0 ||
                        (MANIFEST.equals(entry.getName()) ?
                                entry.getSize() > VirtualSdBackupStore.MAX_METADATA_BYTES :
                                entry.getSize() > MAX_IMAGE))
                    throw new IOException("Portable archive has unsafe, duplicate or oversized entry");
            }
            if (names.size() != 2 || !names.contains(MANIFEST) || !names.contains(IMAGE))
                throw new IOException("Portable archive must contain exactly the two approved entries");
            good = true;
            return zip;
        } finally {
            if (!good) zip.close();
        }
    }

    private static byte[] readMetadata(ZipFile archive, ZipEntry entry) throws IOException {
        if (entry.getSize() > VirtualSdBackupStore.MAX_METADATA_BYTES)
            throw new IOException("Backup manifest too large");
        try (InputStream input = archive.getInputStream(entry)) {
            java.io.ByteArrayOutputStream memory = new java.io.ByteArrayOutputStream();
            byte[] bytes = new byte[4096];
            CRC32 crc = new CRC32();
            int n;
            while ((n = input.read(bytes)) != -1) {
                if (memory.size() + n > VirtualSdBackupStore.MAX_METADATA_BYTES)
                    throw new IOException("Manifest expanded beyond its declared limit");
                memory.write(bytes, 0, n);
                crc.update(bytes, 0, n);
            }
            if (memory.size() != entry.getSize() || crc.getValue() != entry.getCrc())
                throw new IOException("Portable manifest ZIP CRC/size mismatch");
            return memory.toByteArray();
        }
    }

    private static void writeFile(Path path, byte[] bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(path,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(bytes);
            while (buffer.hasRemaining()) channel.write(buffer);
            channel.force(true);
        }
    }

    private static void copyVerifiedEntry(ZipFile zip, ZipEntry entry, Path path,
                                          long maxBytes, Fault fault) throws IOException {
        CRC32 crc = new CRC32();
        long total = 0;
        try (InputStream input = zip.getInputStream(entry);
             FileChannel out = FileChannel.open(path,
                     StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            byte[] bytes = new byte[CHUNK];
            for (int n; (n = input.read(bytes)) != -1;) {
                total += n;
                if (total > maxBytes) throw new IOException("Portable ZIP image decompressed beyond limit");
                fault.hit("DURING_IMAGE_EXTRACT");
                crc.update(bytes, 0, n);
                ByteBuffer buffer = ByteBuffer.wrap(bytes, 0, n);
                while (buffer.hasRemaining()) out.write(buffer);
            }
            out.force(true);
        }
        if (total != entry.getSize() || crc.getValue() != entry.getCrc())
            throw new IOException("Portable image ZIP CRC/length mismatch");
    }

    private static MessageDigest digest() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder(bytes.length * 2);
        for (byte value : bytes)
            result.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return result.toString();
    }
}
