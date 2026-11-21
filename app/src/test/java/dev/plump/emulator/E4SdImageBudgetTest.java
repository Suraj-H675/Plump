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
}
