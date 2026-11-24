package dev.plump.emulator;

import org.junit.Test;

import static org.junit.Assert.*;

/** E4A device-cap admission must not count its newly created inode twice. */
public final class E4SdImageBudgetTest {
    @Test public void capIncludesExistingGenerationsQuarantineAndSeed() {
        assertTrue(E4SdBridge.permitsImageCount(9, true));
        assertTrue(E4SdBridge.permitsImageCount(10, false));
        assertFalse(E4SdBridge.permitsImageCount(10, true));
        assertFalse(E4SdBridge.permitsImageCount(11, false));
    }

    @Test public void newEmptyInodeCountsExactlyOnceAcrossAdmissionAndAllocation() {
        int alreadyPresent = 9;
        assertTrue(E4SdBridge.permitsImageCount(alreadyPresent, true));
        int openedByCreateNew = alreadyPresent + 1;
        assertTrue(E4SdBridge.permitsImageCount(openedByCreateNew, false));
        assertFalse(E4SdBridge.permitsImageCount(openedByCreateNew, true));
    }

    @Test public void negativeImageCountsAreNotPermitted() {
        assertFalse(E4SdBridge.permitsImageCount(-1, false));
        assertFalse(E4SdBridge.permitsImageCount(-1, true));
    }

    @Test public void onlyExactDisposablePackagePairIsAllowed() {
        assertTrue(E4SdBridge.allowlistedPackage(E4SdBridge.E4K_PACKAGE,
                E4SdBridge.E4K_PACKAGE,true,true,true,true,true,true,true,true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4K_PACKAGE,
                E4SdBridge.E4K_PACKAGE,true,true,true,true,true,true,false,true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4J_PACKAGE,
                E4SdBridge.E4J_PACKAGE,true,true,true,true,true,true,true,true));
        assertFalse(E4SdBridge.allowlistedPackage("dev.plump.emulator",
                "dev.plump.emulator",true,true,true,true,true,true,true,true));
        assertTrue(E4SdBridge.allowlistedPackage(E4SdBridge.E4J_PACKAGE,
                E4SdBridge.E4J_PACKAGE,true,true,true,true,true,true,true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4H_PACKAGE,
                E4SdBridge.E4H_PACKAGE,true,true,true,true,true,true,true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4J_PACKAGE,
                E4SdBridge.E4J_PACKAGE,true,true,true,true,true,true,false));
        assertFalse(E4SdBridge.allowlistedPackage("dev.plump.emulator",
                "dev.plump.emulator",true,true,true,true,true,true,true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4J_PACKAGE,
                E4SdBridge.E4J_PACKAGE,true,true,true,true,true,false,true));
        assertTrue(E4SdBridge.allowlistedPackage(E4SdBridge.E4G_PACKAGE,
                E4SdBridge.E4G_PACKAGE, true, true, true, true, true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4G_PACKAGE,
                E4SdBridge.E4G_PACKAGE, true, true, true, true, false));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4E_PACKAGE,
                E4SdBridge.E4E_PACKAGE, true, true, true, true, true));
        assertFalse(E4SdBridge.allowlistedPackage("dev.plump.emulator",
                "dev.plump.emulator", true, true, true, true, true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4G_PACKAGE,
                E4SdBridge.E4E_PACKAGE, true, true, true, true, true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4G_PACKAGE,
                E4SdBridge.E4G_PACKAGE, false, true, true, true, true));
        assertTrue(E4SdBridge.allowlistedPackage(E4SdBridge.E4A_PACKAGE,
                E4SdBridge.E4A_PACKAGE, false));
        assertTrue(E4SdBridge.allowlistedPackage(E4SdBridge.E4B_PACKAGE,
                E4SdBridge.E4B_PACKAGE, true));
        assertFalse(E4SdBridge.allowlistedPackage("dev.plump.emulator",
                "dev.plump.emulator", true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4A_PACKAGE,
                E4SdBridge.E4B_PACKAGE, true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4B_PACKAGE,
                E4SdBridge.E4B_PACKAGE, false));
        assertTrue(E4SdBridge.allowlistedPackage(E4SdBridge.E4C_PACKAGE,
                E4SdBridge.E4C_PACKAGE, true, true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4C_PACKAGE,
                E4SdBridge.E4C_PACKAGE, true, false));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4B_PACKAGE,
                E4SdBridge.E4C_PACKAGE, true, true));
        assertFalse(E4SdBridge.allowlistedPackage("dev.plump.emulator",
                "dev.plump.emulator", true, true));
        assertTrue(E4SdBridge.allowlistedPackage(E4SdBridge.E4D_EXPORT_PACKAGE,
                E4SdBridge.E4D_EXPORT_PACKAGE, true, true, true));
        assertTrue(E4SdBridge.allowlistedPackage(E4SdBridge.E4D_RECOVER_PACKAGE,
                E4SdBridge.E4D_RECOVER_PACKAGE, true, true, true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4D_EXPORT_PACKAGE,
                E4SdBridge.E4D_EXPORT_PACKAGE, true, true, false));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4D_RECOVER_PACKAGE,
                E4SdBridge.E4D_RECOVER_PACKAGE, false, true, true));
        assertFalse(E4SdBridge.allowlistedPackage(E4SdBridge.E4D_EXPORT_PACKAGE,
                E4SdBridge.E4D_RECOVER_PACKAGE, true, true, true));
        assertFalse(E4SdBridge.allowlistedPackage("dev.plump.emulator",
                "dev.plump.emulator", true, true, true));
        assertTrue(E4SdBridge.permitsImageCount(15, true, 16));
        assertFalse(E4SdBridge.permitsImageCount(16, true, 16));
    }
}
