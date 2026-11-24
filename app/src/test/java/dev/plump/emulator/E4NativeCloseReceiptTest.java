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

    @Test public void e4hProvisioningRequiresExactZeroGuestIoAndCleanDirtyClose() throws Exception {
        long[] fields = clean();
        fields[7] = 260;
        fields[16] = fields[17] = 1;
        E4HProvisioning.requireReceipt(fields);
        for (int index : new int[]{0,1,2,3,4,5,7,8,9,10,11,12,13,14,15,16,17,18,19,20,21}) {
            long[] bad = fields.clone();
            bad[index] = bad[index] == 0 ? 1 : 0;
            assertThrows("receipt field " + index, IOException.class,
                    () -> E4HProvisioning.requireReceipt(bad));
        }
        fields[20] = 2;
        assertThrows(IOException.class, () -> E4HProvisioning.requireReceipt(fields));
        assertThrows(IOException.class, () -> E4HProvisioning.requireReceipt(null));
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

    @Test public void e4gNeverMislabelsFreshInjectionAsCleanOrGuestSave() throws Exception {
        long[] clean = clean();
        assertTrue(E4SdBridge.verifiedNoWriteReceipt(
                NativeDs.e3Receipt(clean), clean, IMAGE));
        E4SdBridge.requireE4gNoUnclassifiedInjection(true, true, 0);

        long[] firstBoot = clean();
        firstBoot[7] = 260;
        firstBoot[16] = 1;
        firstBoot[17] = 1;
        assertTrue(E4SdBridge.verifiedNoWriteReceipt(
                NativeDs.e3Receipt(firstBoot), firstBoot, IMAGE));
        IOException refused = assertThrows(IOException.class, () ->
                E4SdBridge.requireE4gNoUnclassifiedInjection(true, true, firstBoot[7]));
        assertTrue(refused.getMessage().contains("NOT_COMMITTED"));
        assertTrue(refused.getMessage().contains("provisioning"));
        // E4E remains an independent, accepted timestamp-only policy.
        E4SdBridge.requireE4gNoUnclassifiedInjection(false, true, firstBoot[7]);

        long[] genuineGuest = clean();
        genuineGuest[7] = 532;
        genuineGuest[11] = 14;
        genuineGuest[16] = 1;
        genuineGuest[17] = 1;
        assertFalse(E4SdBridge.verifiedNoWriteReceipt(
                NativeDs.e3Receipt(genuineGuest), genuineGuest, IMAGE));
        E4SdBridge.requireE4gNoUnclassifiedInjection(true, false, genuineGuest[7]);

        firstBoot[20] = 0;
        assertThrows(IOException.class, () -> E4SdBridge.verifiedNoWriteReceipt(
                NativeDs.e3Receipt(firstBoot), firstBoot, IMAGE));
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
