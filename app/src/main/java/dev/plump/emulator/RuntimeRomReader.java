package dev.plump.emulator;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.function.BooleanSupplier;

/** Length limits bound the read, not the identity. Native classification still checks the bytes. */
final class RuntimeRomReader {
    private static final int MIB = 1024 * 1024;

    enum Cartridge {
        GAME_BOY(192, 32 * MIB),
        DS(512, 64 * MIB);

        final int minimum;
        final int limit;

        Cartridge(int minimum, int limit) {
            this.minimum = minimum;
            this.limit = limit;
        }
    }

    interface Document {
        InputStream open() throws IOException;
    }

    private RuntimeRomReader() {}

    /** Only pass these messages to the UI, not provider paths or exceptions. */
    static byte[] readSelected(Cartridge cartridge, Document document) throws IOException {
        return readSelected(cartridge, document, () -> false);
    }

    static byte[] readSelected(Cartridge cartridge, Document document, BooleanSupplier cancelled)
            throws IOException {
        try {
            byte[] bytes;
            check(cancelled);
            try (InputStream input = document.open()) {
                if (input == null) throw new IOException("Missing document stream");
                bytes = readChunks(input, cartridge.minimum, cartridge.limit, cancelled);
            }
            check(cancelled);
            return bytes;
        } catch (OutOfMemoryError limited) {
            // Preserve the paused game. Report allocation failure here, after
            // the reader has unwound and its temporary chunks can be reclaimed.
            throw new IOException("Not enough memory to open this cartridge. Close other apps and try again.", limited);
        } catch (SecurityException denied) {
            throw new IOException("File access was denied. Choose the file again.", denied);
        } catch (IOException | IllegalArgumentException failure) {
            throw new IOException("Could not read the cartridge. Choose a complete local file up to "
                    + cartridge.limit / MIB + " MiB.", failure);
        }
    }

    /** The experimental DS path owns its descriptor and has a stricter size floor. */
    static byte[] read(InputStream input, long declared, BooleanSupplier cancelled) throws IOException {
        check(cancelled);
        if (declared < 0) return readChunks(input, 4096, E4MAdmission.MAX, cancelled);
        if (declared > E4MAdmission.MAX || declared < 4096)
            throw new IOException("ROM size outside bounded DS scope");
        byte[] result = new byte[(int) declared];
        if (fill(input, result, cancelled) != result.length || !atEnd(input, cancelled))
            throw new IOException("Document length changed during import");
        return result;
    }

    private static byte[] readChunks(InputStream input, int minimum, int limit,
                                     BooleanSupplier cancelled) throws IOException {
        ArrayList<byte[]> chunks = new ArrayList<>();
        int total = 0;
        while (total < limit) {
            byte[] chunk = new byte[Math.min(256 * 1024, limit - total)];
            int count = fill(input, chunk, cancelled);
            if (count > 0) chunks.add(chunk);
            total += count;
            if (count < chunk.length) break;
        }
        if (total == limit && !atEnd(input, cancelled))
            throw new IOException("ROM exceeds " + limit / MIB + " MiB");
        check(cancelled);
        if (total < minimum) throw new IOException("Incomplete ROM");
        byte[] result = new byte[total];
        int position = 0;
        for (byte[] chunk : chunks) {
            check(cancelled);
            int count = Math.min(chunk.length, total - position);
            System.arraycopy(chunk, 0, result, position, count);
            position += count;
        }
        return result;
    }

    private static int fill(InputStream input, byte[] buffer, BooleanSupplier cancelled) throws IOException {
        int position = 0;
        while (position < buffer.length) {
            check(cancelled);
            int requested = Math.min(65536, buffer.length - position);
            int count = input.read(buffer, position, requested);
            if (count == -1) break;
            if (count <= 0 || count > requested) throw new IOException("Document stream made no valid progress");
            position += count;
        }
        check(cancelled);
        return position;
    }

    private static boolean atEnd(InputStream input, BooleanSupplier cancelled) throws IOException {
        return fill(input, new byte[1], cancelled) == 0;
    }

    private static void check(BooleanSupplier cancelled) throws IOException {
        if (cancelled.getAsBoolean()) throw new IOException("ROM import canceled");
    }
}
