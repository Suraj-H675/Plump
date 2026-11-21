package dev.plump.emulator;

import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.*;

/** Exact JNI ABI predicates, without a mocked emulator or invented write receipt. */
public final class E4NativeCloseReceiptTest {
    private static final long IMAGE = 128L * 1024 * 1024;

    private static long[] clean() {
        long[] fields = new long[22];
        fields[0] = 1;       // DLDI status version
        fields[1] = 4;       // CLOSED
        fields[5] = IMAGE;
        fields[18] = 1;      // flush succeeded (when attempted)
        fields[19] = 1;      // close attempted
        fields[20] = 1;      // close succeeded
        fields[21] = 1;      // native close returned
        return fields;
    }

    @Test public void reproducesE4DLegacyZeroWriteRefusalButNowClassifiesClean() throws Exception {
        long[] fields = clean();
        assertTrue("E4D old positive-write gate rejected unchanged sessions",
                fields[7] <= 0 || fields[11] <= 0);
        VirtualSdGenerationStore.CoreCloseReceipt receipt = NativeDs.e3Receipt(fields);
        assertTrue(receipt.permitsCommit(IMAGE));
        assertTrue(E4SdBridge.verifiedNoWriteReceipt(receipt, fields, IMAGE));
    }

    @Test public void legitimateGuestWritesRequireFullNewGeneration() throws Exception {
        long[] fields = clean();
        fields[7] = 532;
        fields[11] = 14;
        fields[16] = 1;
        fields[17] = 1;
        assertFalse(E4SdBridge.verifiedNoWriteReceipt(NativeDs.e3Receipt(fields), fields, IMAGE));
    }

    @Test public void coreInjectedRomHousekeepingRequiresStrictByteLevelNormalization() throws Exception {
        long[] fields = clean();
        fields[7] = 518; // Underlying FAT16 housekeeping, not guest DLDI calls.
        fields[16] = 1;  // Native reported dirty, with successful flush.
        fields[17] = 1;
        assertTrue(E4SdBridge.verifiedNoWriteReceipt(NativeDs.e3Receipt(fields), fields, IMAGE));
        // The policy ONLY selects the candidate path. The whole-image and
        // injected-ROM timestamp-only verifier remains mandatory before retire.
        fields[18] = 0;
        assertThrows(IOException.class, () ->
                E4SdBridge.verifiedNoWriteReceipt(NativeDs.e3Receipt(fields), fields, IMAGE));
    }

    @Test public void contradictoryCountsCannotMasqueradeAsNoChange() {
        for (int index : new int[]{7, 11}) {
            long[] fields = clean();
            fields[index] = 1;
            assertThrows(IOException.class, () ->
                    E4SdBridge.verifiedNoWriteReceipt(NativeDs.e3Receipt(fields), fields, IMAGE));
        }
    }

    @Test public void failedNativeWriteFlushCloseDirtyAndFatStatusFailClosed() {
        for (int broken : new int[]{2,3,4,8,9,12,13,14,15,16,19,20,21}) {
            long[] fields = clean();
            if (broken == 19 || broken == 20 || broken == 21) fields[broken] = 0;
            else if (broken == 16) fields[broken] = 1;
            else fields[broken] = 1;
            assertThrows("Broken receipt field " + broken, IOException.class, () ->
                    E4SdBridge.verifiedNoWriteReceipt(NativeDs.e3Receipt(fields), fields, IMAGE));
        }
        long[] badSize = clean();
        badSize[5]--;
        assertThrows(IOException.class, () ->
                E4SdBridge.verifiedNoWriteReceipt(NativeDs.e3Receipt(badSize), badSize, IMAGE));
        long[] impossible = clean();
        impossible[7] = -1;
        assertThrows(IllegalArgumentException.class, () -> NativeDs.e3Receipt(impossible));
    }
}
