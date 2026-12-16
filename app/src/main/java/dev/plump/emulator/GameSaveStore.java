package dev.plump.emulator;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Two independently checksummed generations of *native cartridge SRAM*.
 * No save states, no file format conversion, and no destructive fallback.
 * Each write targets the older generation and is published only after fsync.
 */
public final class GameSaveStore {
    private static final int MAGIC = 0x504C5356; // PLSV
    private static final int FORMAT = 1;
    private static final int HEADER_LENGTH = 84;
    private static final int MAX_LENGTH = 1024 * 1024;
    private static final int HISTORY_MAGIC = 0x504C4852; // PLHR
    private static final int HISTORY_FORMAT = 1;
    private static final int HISTORY_LENGTH = 72;

    public interface DirectorySync { void sync(File directory) throws IOException; }
    public interface FailureInjector { void at(WritePoint point) throws IOException; }

    public enum Status { AVAILABLE, KNOWN_MISSING, UNKNOWN, CORRUPT, UNREADABLE }
    public enum WritePoint {
        RECORD_PARTIAL_WRITE,
        RECORD_FILE_SYNC,
        BEFORE_RECORD_MOVE,
        AFTER_RECORD_MOVE,
        DIRECTORY_SYNC,
        RECEIPT_PARTIAL_WRITE,
        RECEIPT_FILE_SYNC,
        BEFORE_RECEIPT_MOVE,
        AFTER_RECEIPT_MOVE
    }
    public enum FailureReason {
        INVALID_LENGTH,
        RECOVERY_REQUIRED,
        KNOWN_HISTORY_MISSING,
        SLOT_UNREADABLE,
        WRITE_BINDING_CHANGED,
        GENERATION_EXHAUSTED,
        INTERRUPTED,
        STORAGE_FULL,
        STORAGE_IO,
        ATOMIC_PUBLICATION,
        DURABILITY_SYNC
    }

    public static final class SaveFailure extends IOException {
        private static final long serialVersionUID = 1L;
        public final FailureReason reason;
        private final boolean unpublishedRecord;

        SaveFailure(FailureReason reason, String message) {
            this(reason, message, null);
        }

        SaveFailure(FailureReason reason, String message, IOException cause) {
            this(reason, message, cause, false);
        }

        private SaveFailure(FailureReason reason, String message, IOException cause,
                            boolean unpublishedRecord) {
            super(message, cause);
            this.reason = reason;
            this.unpublishedRecord = unpublishedRecord;
        }

        boolean isUnpublishedSlotReadFailure() {
            return unpublishedRecord && reason == FailureReason.SLOT_UNREADABLE;
        }

        boolean isUnpublishedBindingChange() {
            return unpublishedRecord && reason == FailureReason.WRITE_BINDING_CHANGED;
        }

        boolean isUnpublishedSpaceFailure() {
            // A cleanup failure is attached to the exception before it escapes.
            return unpublishedRecord && reason == FailureReason.STORAGE_FULL &&
                    getSuppressed().length == 0;
        }
    }

    public static final class Recovery {
        public final byte[] bytes;
        public final String warning;
        public final long generation;
        public final Status status;

        Recovery(byte[] bytes, String warning, long generation, Status status) {
            this.bytes = bytes;
            this.warning = warning;
            this.generation = generation;
            this.status = status;
        }
    }

    /** Exact raw PLSV file set used only by the explicit native-save promotion anchor. */
    static final class PromotionImage {
        final byte[] nativeBytes;
        final long generation;
        final String nativeSha256;
        final Map<String, byte[]> files;

        PromotionImage(byte[] nativeBytes, long generation, String nativeSha256,
                       Map<String, byte[]> files) {
            this.nativeBytes = nativeBytes.clone();
            this.generation = generation;
            this.nativeSha256 = nativeSha256;
            LinkedHashMap<String, byte[]> copy = new LinkedHashMap<>();
            for (Map.Entry<String, byte[]> entry : files.entrySet())
                copy.put(entry.getKey(), entry.getValue() == null ? null : entry.getValue().clone());
            this.files = Collections.unmodifiableMap(copy);
        }
    }

    private static final class Record {
        final int slot;
        final long generation;
        final byte[] bytes;

        Record(int slot, long generation, byte[] bytes) {
            this.slot = slot;
            this.generation = generation;
            this.bytes = bytes;
        }
    }

    private record SlotRead(Record record, boolean present, IOException unreadable) {
        private static final SlotRead ABSENT = new SlotRead(null, false, null);
        private static final SlotRead INVALID = new SlotRead(null, true, null);
    }

    private static final class Scan {
        final SlotRead firstRead;
        final SlotRead secondRead;
        final Record first;
        final Record second;

        Scan(SlotRead first, SlotRead second) {
            firstRead = first;
            secondRead = second;
            this.first = first.record;
            this.second = second.record;
        }

        boolean hasFiles() { return firstRead.present || secondRead.present; }
        IOException unreadable() { return firstRead.unreadable != null ? firstRead.unreadable : secondRead.unreadable; }
        boolean hasInvalidFile() {
            return (firstRead.present && first == null) || (secondRead.present && second == null);
        }
        Record newest() throws SaveFailure {
            if (first == null) return second;
            if (second == null) return first;
            // PLSV v1 checksums the payload, not the generation. Neither slot wins a disputed tie.
            if (first.generation == second.generation && !Arrays.equals(first.bytes, second.bytes))
                throw new SaveFailure(FailureReason.RECOVERY_REQUIRED,
                        "Two different native saves have the same generation. Both copies were preserved.");
            return first.generation >= second.generation ? first : second;
        }
    }

    private final File directory;
    private final DirectorySync directorySync;
    interface SlotReader { java.io.InputStream open(File slot) throws IOException; }
    private final SlotReader slotReader;
    private final FailureInjector failureInjector;
    private final ThreadLocal<FailureInjector> writeObserver = new ThreadLocal<>();

    public GameSaveStore(File directory, DirectorySync directorySync) throws IOException {
        this(directory, directorySync, ignored -> {});
    }

    public GameSaveStore(File directory, DirectorySync directorySync,
                         FailureInjector failureInjector) throws IOException {
        this(directory, directorySync, failureInjector, true);
    }

    /** A recovered branch must already own its journal. Inspection must never recreate it. */
    static GameSaveStore openExisting(File directory, DirectorySync sync) throws IOException {
        return new GameSaveStore(directory, sync, ignored -> {}, false);
    }

    private GameSaveStore(File directory, DirectorySync directorySync, FailureInjector failureInjector,
                          boolean create) throws IOException {
        this(directory, directorySync, failureInjector, create,
                slot -> Files.newInputStream(slot.toPath(), LinkOption.NOFOLLOW_LINKS));
    }

    GameSaveStore(File directory, DirectorySync directorySync, FailureInjector failureInjector,
                  boolean create, SlotReader slotReader) throws IOException {
        this.slotReader = slotReader;
        this.directory = directory;
        this.directorySync = directorySync;
        this.failureInjector = failureInjector;
        if (create) Files.createDirectories(directory.toPath());
        else if (!Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Existing native-save journal is unavailable");
    }

    private static void validateGameId(String id) {
        if (id == null || !id.matches("[0-9a-f]{64}"))
            throw new IllegalArgumentException("Game identity must be a SHA-256 hex digest");
    }

    private File slot(String gameId, int index) {
        return new File(directory, gameId + "." + index + ".sav");
    }

    private File historyReceipt(String gameId) {
        return new File(directory, gameId + ".history");
    }

    File storageDirectory() { return directory.toPath().toAbsolutePath().normalize().toFile(); }

    /**
     * Captures the current fully verified native generation and every PLSV v1 file byte-for-byte.
     * This stricter view rejects damaged/absent receipts and invalid present slots; it is not used
     * by ordinary game loading, whose older-good-generation recovery behavior is unchanged.
     */
    synchronized PromotionImage snapshotForPromotion(String gameId) throws IOException {
        validateGameId(gameId);
        if (hasUnsafePaths(gameId) || hasSymlinkComponent(directory.toPath().toAbsolutePath().normalize()))
            throw new IOException("Canonical PLSV contains an unsafe path");
        Scan scan = scan(gameId);
        if (scan.hasInvalidFile())
            throw new IOException("Canonical PLSV contains an invalid generation; promotion refused");
        if (!hasValidHistoryReceipt(gameId))
            throw new IOException("Canonical PLSV history receipt is unavailable or invalid");
        Record newest = scan.newest();
        if (newest == null)
            throw new IOException("Canonical native save is not available for promotion");
        LinkedHashMap<String, byte[]> files = new LinkedHashMap<>();
        for (int index = 0; index < 2; index++) {
            File file = slot(gameId, index);
            files.put(file.getName(), file.exists() ? readNoFollow(file.toPath(), MAX_LENGTH + HEADER_LENGTH) : null);
        }
        File receipt = historyReceipt(gameId);
        files.put(receipt.getName(), receipt.exists() ? readNoFollow(receipt.toPath(), HISTORY_LENGTH) : null);
        if (files.get(receipt.getName()) == null)
            throw new IOException("Canonical PLSV history receipt is missing");
        return new PromotionImage(newest.bytes, newest.generation,
                hex(sha256(newest.bytes)), files);
    }

    private static boolean hasSymlinkComponent(Path path) {
        Path current = path.getRoot();
        if (current == null) return false;
        for (Path component : path) {
            current = current.resolve(component);
            if (Files.isSymbolicLink(current)) return true;
        }
        return false;
    }

    private static byte[] readNoFollow(Path path, int limit) throws IOException {
        if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("PLSV promotion file is not a safe regular file");
        long size = Files.size(path);
        if (size < 0 || size > limit || size > Integer.MAX_VALUE)
            throw new IOException("PLSV promotion file exceeds its size bound");
        ByteBuffer data = ByteBuffer.allocate((int) size);
        try (FileChannel channel = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            while (data.hasRemaining()) {
                int count = channel.read(data);
                if (count < 0) throw new IOException("PLSV promotion file was truncated during readback");
            }
            if (channel.read(ByteBuffer.allocate(1)) != -1 || Files.size(path) != size)
                throw new IOException("PLSV promotion file changed during readback");
        }
        return data.array();
    }

    synchronized boolean matchesPromotionImage(String gameId, PromotionImage expected) throws IOException {
        if (expected == null) return false;
        PromotionImage actual;
        try { actual = snapshotForPromotion(gameId); }
        catch (IOException invalid) { return false; }
        if (actual.generation != expected.generation || !actual.nativeSha256.equals(expected.nativeSha256) ||
                !Arrays.equals(actual.nativeBytes, expected.nativeBytes) ||
                !actual.files.keySet().equals(expected.files.keySet())) return false;
        for (String name : actual.files.keySet())
            if (!Arrays.equals(actual.files.get(name), expected.files.get(name))) return false;
        return true;
    }

    /** Rejects paths that would make PLSV validation follow substituted or non-regular files. */
    synchronized boolean hasUnsafePaths(String gameId) {
        validateGameId(gameId);
        Path root = directory.toPath();
        if (Files.isSymbolicLink(root) ||
                (Files.exists(root, LinkOption.NOFOLLOW_LINKS) &&
                        !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS))) return true;
        for (Path path : new Path[]{slot(gameId, 0).toPath(), slot(gameId, 1).toPath(),
                historyReceipt(gameId).toPath()}) {
            if (Files.isSymbolicLink(path)) return true;
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS) &&
                    !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return true;
        }
        return false;
    }

    private static byte[] sha256(byte[] bytes) {
        try { return MessageDigest.getInstance("SHA-256").digest(bytes); }
        catch (NoSuchAlgorithmException exception) { throw new AssertionError(exception); }
    }

    private static String hex(byte[] bytes) {
        StringBuilder output = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) output.append(String.format(Locale.ROOT, "%02x", value & 255));
        return output.toString();
    }

    private static byte[] gameDigest(String gameId) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; ++i)
            out[i] = (byte) Integer.parseInt(gameId.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    private Scan scan(String gameId) {
        return new Scan(readRecord(slot(gameId, 0), gameId, 0), readRecord(slot(gameId, 1), gameId, 1));
    }

    private SlotRead readRecord(File file, String gameId, int index) {
        final BasicFileAttributes attributes;
        try {
            attributes = Files.readAttributes(file.toPath(), BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return SlotRead.ABSENT;
        } catch (IOException unavailable) {
            return new SlotRead(null, true, unavailable);
        }
        long extent = attributes.size();
        if (!attributes.isRegularFile() || extent < HEADER_LENGTH + 1 || extent > MAX_LENGTH + HEADER_LENGTH)
            return SlotRead.INVALID;
        try (DataInputStream stream = new DataInputStream(new BufferedInputStream(slotReader.open(file)))) {
            if (stream.readInt() != MAGIC || stream.readInt() != FORMAT) return SlotRead.INVALID;
            long generation = stream.readLong();
            int length = stream.readInt();
            if (generation <= 0 || length <= 0 || length > MAX_LENGTH || HEADER_LENGTH + length != extent)
                return SlotRead.INVALID;
            byte[] embeddedIdentity = new byte[32];
            stream.readFully(embeddedIdentity);
            if (!MessageDigest.isEqual(embeddedIdentity, gameDigest(gameId))) return SlotRead.INVALID;
            byte[] expected = new byte[32];
            stream.readFully(expected);
            byte[] payload = new byte[length];
            stream.readFully(payload);
            if (stream.read() != -1 || !MessageDigest.isEqual(expected, sha256(payload))) return SlotRead.INVALID;
            return new SlotRead(new Record(index, generation, payload), true, null);
        } catch (IOException unavailable) {
            // An existing slot we could not read is not a verified bad slot or an empty destination.
            return new SlotRead(null, true, unavailable);
        }
    }

    boolean hasValidHistoryReceipt(String gameId) {
        validateGameId(gameId);
        File receipt = historyReceipt(gameId);
        try {
            byte[] bytes = readNoFollow(receipt.toPath(), HISTORY_LENGTH);
            if (bytes.length != HISTORY_LENGTH) return false;
            ByteBuffer input = ByteBuffer.wrap(bytes);
            if (input.getInt() != HISTORY_MAGIC || input.getInt() != HISTORY_FORMAT) return false;
            byte[] embeddedIdentity = new byte[32];
            input.get(embeddedIdentity);
            if (!MessageDigest.isEqual(embeddedIdentity, gameDigest(gameId))) return false;
            byte[] expected = new byte[32];
            input.get(expected);
            return MessageDigest.isEqual(expected, sha256(Arrays.copyOf(bytes, HISTORY_LENGTH - 32)));
        } catch (IOException exception) {
            return false;
        }
    }

    private static byte[] encodeHistoryReceipt(String gameId) {
        ByteBuffer output = ByteBuffer.allocate(HISTORY_LENGTH);
        output.putInt(HISTORY_MAGIC);
        output.putInt(HISTORY_FORMAT);
        output.put(gameDigest(gameId));
        byte[] header = Arrays.copyOf(output.array(), HISTORY_LENGTH - 32);
        output.put(sha256(header));
        return output.array();
    }

    public synchronized Recovery load(String gameId) {
        validateGameId(gameId);
        Scan scan = scan(gameId);
        if (scan.unreadable() != null)
            return new Recovery(null, "An existing native-save generation could not be verified.",
                    0, Status.UNREADABLE);
        Record selected;
        try {
            selected = scan.newest();
        } catch (SaveFailure conflict) {
            return new Recovery(null, conflict.getMessage(), 0, Status.CORRUPT);
        }
        boolean rejected = scan.hasInvalidFile();
        if (selected != null) {
            String warning = rejected ?
                    "A damaged native-save generation was rejected; an older valid copy was retained." : null;
            return new Recovery(Arrays.copyOf(selected.bytes, selected.bytes.length), warning,
                    selected.generation, Status.AVAILABLE);
        }
        if (scan.hasFiles()) {
            return new Recovery(null, "No valid native-save generation could be loaded; recovery evidence was retained.",
                    0, Status.CORRUPT);
        }
        File receipt = historyReceipt(gameId);
        if (hasValidHistoryReceipt(gameId)) {
            return new Recovery(null, "A previously saved native save is missing.", 0, Status.KNOWN_MISSING);
        }
        String warning = receipt.exists() ?
                "The native-save history receipt is invalid; save history is unknown." : null;
        return new Recovery(null, warning, 0, Status.UNKNOWN);
    }

    public synchronized void write(String gameId, byte[] bytes) throws IOException {
        write(gameId, bytes, null, null);
    }

    synchronized void writeBound(String gameId, byte[] bytes, long generation, String digest) throws IOException {
        if (generation < 0 || digest == null) throw new IllegalArgumentException("Expected save binding is missing");
        write(gameId, bytes, generation, digest);
    }

    private void write(String gameId, byte[] bytes, Long expectedGeneration, String expectedDigest) throws IOException {
        validateGameId(gameId);
        if (hasUnsafePaths(gameId))
            throw new SaveFailure(FailureReason.RECOVERY_REQUIRED,
                    "Native-save storage contains a symlink or non-regular path; refusing to write");
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_LENGTH)
            throw new SaveFailure(FailureReason.INVALID_LENGTH, "Core returned invalid SRAM length");

        Scan scan = scan(gameId);
        IOException unavailable = scan.unreadable();
        if (unavailable != null)
            throw new SaveFailure(FailureReason.SLOT_UNREADABLE,
                    "An existing native save could not be read; neither copy was overwritten.", unavailable, true);
        Record newest = scan.newest();
        boolean receiptExists = historyReceipt(gameId).exists();
        boolean validReceipt = hasValidHistoryReceipt(gameId);
        if (newest == null && scan.hasFiles())
            throw new SaveFailure(FailureReason.RECOVERY_REQUIRED,
                    "Both existing native-save slots are invalid; refusing to overwrite recovery evidence");
        if (newest == null && receiptExists) {
            if (validReceipt)
                throw new SaveFailure(FailureReason.KNOWN_HISTORY_MISSING,
                        "A prior native save is known to be missing; refusing to publish new data over that history");
            throw new SaveFailure(FailureReason.RECOVERY_REQUIRED,
                    "The native-save history receipt is invalid; refusing to overwrite recovery evidence");
        }
        long previousGeneration = newest == null ? 0 : newest.generation;
        if (expectedGeneration != null && (previousGeneration != expectedGeneration ||
                !expectedDigest.equals(newest == null ? "-" : hex(sha256(newest.bytes)))))
            throw new SaveFailure(FailureReason.WRITE_BINDING_CHANGED,
                    "Existing cartridge save changed before publication; neither copy was overwritten", null, true);
        if (previousGeneration == Long.MAX_VALUE)
            throw new SaveFailure(FailureReason.GENERATION_EXHAUSTED, "Save generation number exhausted");

        long generation = previousGeneration + 1;
        int targetSlot = chooseTargetSlot(scan, generation);
        publishRecord(gameId, generation, targetSlot, bytes);
        if (!validReceipt) publishHistoryReceipt(gameId);
    }

    /** Promotion-only observation point; it does not change the PLSV v1 write protocol. */
    synchronized void writeForPromotion(String gameId, byte[] bytes, FailureInjector observer)
            throws IOException {
        if (observer == null) throw new IOException("Promotion PLSV observer is unavailable");
        if (writeObserver.get() != null) throw new IOException("Nested promotion PLSV write is unsupported");
        writeObserver.set(observer);
        try { write(gameId, bytes); }
        finally { writeObserver.remove(); }
    }

    private static int chooseTargetSlot(Scan scan, long generation) {
        if (scan.first != null && scan.second != null)
            return scan.first.generation <= scan.second.generation ? scan.first.slot : scan.second.slot;
        if (scan.first != null) return 1 - scan.first.slot;
        if (scan.second != null) return 1 - scan.second.slot;
        return (int) (generation % 2);
    }

    private void publishRecord(String gameId, long generation, int targetSlot, byte[] bytes)
            throws IOException {
        Path temp = null;
        SaveFailure failure = null;
        boolean publicationAttempted = false;
        try {
            temp = Files.createTempFile(directory.toPath(), gameId + ".", ".pending");
            try (FileOutputStream raw = new FileOutputStream(temp.toFile());
                 DataOutputStream stream = new DataOutputStream(new BufferedOutputStream(raw))) {
                stream.writeInt(MAGIC);
                stream.writeInt(FORMAT);
                stream.writeLong(generation);
                stream.writeInt(bytes.length);
                stream.write(gameDigest(gameId));
                stream.write(sha256(bytes));
                int partialLength = Math.max(1, bytes.length / 2);
                stream.write(bytes, 0, partialLength);
                stream.flush();
                inject(WritePoint.RECORD_PARTIAL_WRITE, FailureReason.STORAGE_IO);
                stream.write(bytes, partialLength, bytes.length - partialLength);
                stream.flush();
                inject(WritePoint.RECORD_FILE_SYNC, FailureReason.DURABILITY_SYNC);
                // BufferedOutputStream flushes before fd sync; no success before durability.
                try {
                    raw.getFD().sync();
                } catch (IOException exception) {
                    throw asFailure(exception, FailureReason.DURABILITY_SYNC);
                }
            }
            Path target = slot(gameId, targetSlot).toPath();
            publicationAttempted = true;
            moveAtomically(temp, target, WritePoint.BEFORE_RECORD_MOVE,
                    WritePoint.AFTER_RECORD_MOVE);
            syncDirectory();
        } catch (IOException exception) {
            failure = asFailure(exception, FailureReason.STORAGE_IO);
            if (!publicationAttempted && failure.reason == FailureReason.STORAGE_FULL)
                failure = new SaveFailure(failure.reason, failure.getMessage(), exception, true);
            throw failure;
        } finally {
            cleanupTemp(temp, failure);
        }
    }

    private void publishHistoryReceipt(String gameId) throws IOException {
        Path temp = null;
        SaveFailure failure = null;
        try {
            temp = Files.createTempFile(directory.toPath(), gameId + ".", ".pending");
            byte[] receipt = encodeHistoryReceipt(gameId);
            try (FileOutputStream raw = new FileOutputStream(temp.toFile());
                 DataOutputStream stream = new DataOutputStream(new BufferedOutputStream(raw))) {
                stream.writeInt(HISTORY_MAGIC);
                stream.writeInt(HISTORY_FORMAT);
                stream.write(gameDigest(gameId));
                stream.flush();
                inject(WritePoint.RECEIPT_PARTIAL_WRITE, FailureReason.STORAGE_IO);
                stream.write(receipt, HISTORY_LENGTH - 32, 32);
                stream.flush();
                inject(WritePoint.RECEIPT_FILE_SYNC, FailureReason.DURABILITY_SYNC);
                try {
                    raw.getFD().sync();
                } catch (IOException exception) {
                    throw asFailure(exception, FailureReason.DURABILITY_SYNC);
                }
            }
            moveAtomically(temp, historyReceipt(gameId).toPath(),
                    WritePoint.BEFORE_RECEIPT_MOVE, WritePoint.AFTER_RECEIPT_MOVE);
            syncDirectory();
        } catch (IOException exception) {
            failure = asFailure(exception, FailureReason.STORAGE_IO);
            throw failure;
        } finally {
            cleanupTemp(temp, failure);
        }
    }

    private void moveAtomically(Path temp, Path target, WritePoint before, WritePoint after)
            throws IOException {
        inject(before, FailureReason.ATOMIC_PUBLICATION);
        try {
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            throw new SaveFailure(FailureReason.ATOMIC_PUBLICATION,
                    "Atomic native-save publication is unsupported", exception);
        } catch (IOException exception) {
            throw asFailure(exception, FailureReason.ATOMIC_PUBLICATION);
        }
        inject(after, FailureReason.ATOMIC_PUBLICATION);
    }

    private void syncDirectory() throws IOException {
        inject(WritePoint.DIRECTORY_SYNC, FailureReason.DURABILITY_SYNC);
        try {
            directorySync.sync(directory);
        } catch (IOException exception) {
            throw asFailure(exception, FailureReason.DURABILITY_SYNC);
        }
    }

    private void inject(WritePoint point, FailureReason fallback) throws SaveFailure {
        try {
            failureInjector.at(point);
            FailureInjector observer = writeObserver.get();
            if (observer != null) observer.at(point);
        } catch (IOException exception) {
            throw asFailure(exception, fallback);
        }
    }

    private static void cleanupTemp(Path temp, SaveFailure failure) throws IOException {
        if (temp == null) return;
        try {
            Files.deleteIfExists(temp);
        } catch (IOException exception) {
            if (failure != null) failure.addSuppressed(exception);
            else throw asFailure(exception, FailureReason.STORAGE_IO);
        }
    }

    private static SaveFailure asFailure(IOException exception, FailureReason fallback) {
        if (exception instanceof SaveFailure saveFailure) return saveFailure;
        if (exception instanceof InterruptedIOException)
            return new SaveFailure(FailureReason.INTERRUPTED,
                    "Native-save write was interrupted", exception);
        String message = exception.getMessage();
        String reason = exception instanceof FileSystemException fileSystemException ?
                fileSystemException.getReason() : null;
        String details = ((reason == null ? "" : reason + " ") +
                (message == null ? "" : message)).toLowerCase(Locale.ROOT);
        if (details.contains("enospc") || details.contains("no space left"))
            return new SaveFailure(FailureReason.STORAGE_FULL, "Native-save storage is full", exception);
        if (details.contains("eio") || details.contains("input/output error") ||
                details.contains("i/o error"))
            return new SaveFailure(FailureReason.STORAGE_IO, "Native-save storage I/O failed", exception);
        return new SaveFailure(fallback, exception.getMessage() == null ?
                "Native-save operation failed" : exception.getMessage(), exception);
    }
}
