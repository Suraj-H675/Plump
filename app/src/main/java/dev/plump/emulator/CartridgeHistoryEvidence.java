package dev.plump.emulator;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A negative inventory for cold cartridge bootstrap. A manifest can veto adoption,
 * never grant ownership; negative evidence need not open machine or save bytes. */
final class CartridgeHistoryEvidence {
    private static final String UUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final Pattern CHECKPOINT = Pattern.compile("(?:slot-|[.]pending-)" + UUID);
    private static final Pattern BRANCH = Pattern.compile("(?:branch-|quarantine-|[.]pending-)" + UUID);
    private static final Pattern BATTERY_FILE = Pattern.compile(
            "([0-9a-f]{64})[.]([01][.]sav|history|[^.]{1,128}[.]pending)");
    private static final Pattern SESSION_FILE = Pattern.compile(
            "(ds|gba|gb|gbc)-([0-9a-f]{64})[.][01](?:[.]tmp-[0-9]{1,20})?");
    private static final Pattern SELECTOR_ENTRY = Pattern.compile(
            "(?:(ds|gba|gb|gbc)-([0-9a-f]{64})[.](?:[01][.]timeline|recovery|canonical-owner)"
                    + "(?:[.]tmp-" + UUID + ")?|(native-save-promotions|recovery-evidence))");
    private static final Pattern PROMOTION_GAME = Pattern.compile("(ds|gba|gb|gbc)-([0-9a-f]{64})");
    // Cold bootstrap only. Never perform an unbounded listing to infer absence.
    private static final int MAX_JOURNAL_ENTRIES = 65536;

    private CartridgeHistoryEvidence() { }

    private static boolean matchingHistory(String requested, String found) {
        // Prior builds could mislabel a GB/GBC ROM as GBA. A prior receipt or
        // selector for the same ROM can veto first admission, never assign ownership.
        return requested.equals(found) || "gb".equals(requested) || "gbc".equals(requested);
    }

    static void requireSettledBatteryJournal(Path root, String rom) throws IOException {
        inspectJournalNames(root, BATTERY_FILE, file ->
                rom.equals(file.group(1)) && file.group(2).endsWith(".pending"), file -> false);
    }

    static void requireNoSession(Path root, String console, String rom) throws IOException {
        inspectJournalNames(root, SESSION_FILE, file ->
                matchingHistory(console, file.group(1)) && rom.equals(file.group(2)), file -> false);
    }

    static void requireNoSelectorEntry(Path root, CheckpointStore.Identity game) throws IOException {
        inspectJournalNames(root, SELECTOR_ENTRY,
                file -> matchingHistory(game.console, file.group(1)) && game.romSha256.equals(file.group(2)),
                file -> file.group(3) != null);
    }

    static void requireNoPromotion(Path root, CheckpointStore.Identity game) throws IOException {
        inspectJournalNames(root, PROMOTION_GAME,
                file -> matchingHistory(game.console, file.group(1)) && game.romSha256.equals(file.group(2)),
                file -> true);
    }

    // Unknown names cannot prove that an unpublished save belongs to a different
    // title. Payloads are never opened or cleaned up, including other games' saves.
    private static void inspectJournalNames(Path root, Pattern known, Predicate<Matcher> conflicts,
                                            Predicate<Matcher> directory) throws IOException {
        for (Path p = root.toAbsolutePath().normalize(); p != null; p = p.getParent())
            if (Files.isSymbolicLink(p)) throw unresolved();
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw unresolved();
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            int scanned = 0;
            for (Path child : children) {
                Matcher file = known.matcher(child.getFileName().toString());
                if (++scanned > MAX_JOURNAL_ENTRIES || !file.matches() || conflicts.test(file))
                    throw unresolved();
                boolean expectedType = directory.test(file) ? Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)
                        : Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS);
                if (!expectedType) throw unresolved();
            }
        } catch (DirectoryIteratorException failure) {
            throw failure.getCause();
        } catch (SecurityException invalid) {
            throw new IOException("Cartridge journal inventory is unavailable", invalid);
        }
    }

    static void requireAbsent(Path root, String rom, boolean checkpoints) throws IOException {
        if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw unresolved();
        Pattern names = checkpoints ? CHECKPOINT : BRANCH;
        try (DirectoryStream<Path> children = Files.newDirectoryStream(root)) {
            int scanned = 0;
            for (Path child : children) {
                if (++scanned > 2048 || !names.matcher(child.getFileName().toString()).matches() ||
                        !Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) throw unresolved();
                String recorded = checkpoints ? CheckpointStore.evidenceRom(child) : HistoricalBranchStore.evidenceRom(child);
                if (rom.equals(recorded)) throw new IOException("Saved game history exists without a proven canonical owner");
            }
        } catch (DirectoryIteratorException failure) {
            throw failure.getCause();
        } catch (SecurityException | IllegalArgumentException invalid) {
            throw new IOException("Cartridge history inventory is unavailable", invalid);
        }
    }

    private static IOException unresolved() { return new IOException("Cartridge history inventory could not rule out an earlier owner"); }
}
