package dev.plump.emulator;

import org.junit.Test;
import static org.junit.Assert.*;

public final class E4JourneyStatusTest {
    @Test public void onlyCompleteCommitClaimsSaved() {
        for (VirtualSdGenerationStore.Outcome outcome : VirtualSdGenerationStore.Outcome.values()) {
            for (boolean cleanup : new boolean[]{false, true}) {
                E4JourneyStatus result = E4JourneyStatus.fromOutcome("Alpha", 2, 1, outcome, cleanup, null);
                assertEquals(outcome == VirtualSdGenerationStore.Outcome.COMMITTED && cleanup,
                        result.confirmedSaved());
                if (!result.confirmedSaved()) assertFalse(result.display().contains(" — SAVED"));
            }
        }
    }

    @Test public void pausesAndRecoveryAreNotDurableSaves() {
        for (E4JourneyStatus.State state : new E4JourneyStatus.State[]{
                E4JourneyStatus.State.UNSAVED, E4JourneyStatus.State.PAUSED_UNSAVED,
                E4JourneyStatus.State.COLD_RECOVERED, E4JourneyStatus.State.SAVING,
                E4JourneyStatus.State.RECOVERY_REQUIRED}) {
            assertFalse(new E4JourneyStatus(state, "Beta", 2, 1, null).confirmedSaved());
        }
        assertTrue(new E4JourneyStatus(E4JourneyStatus.State.COLD_RECOVERED,
                "Beta", 2, 1, null).display().contains("last verified save"));
    }

    @Test public void incompleteCleanupOverridesCommittedGenerationResult() {
        E4JourneyStatus status = E4JourneyStatus.fromOutcome("Beta", 3, 2,
                VirtualSdGenerationStore.Outcome.COMMITTED, false, null);
        assertEquals(E4JourneyStatus.State.CLEANUP_UNRESOLVED, status.state);
        assertFalse(status.confirmedSaved());
    }

    @Test public void unchangedClosureNeverClaimsANewSave() {
        E4JourneyStatus status = new E4JourneyStatus(E4JourneyStatus.State.UNCHANGED,
                "Alpha", 3, 2, null);
        assertFalse(status.confirmedSaved());
        assertTrue(status.display().contains("last verified save preserved"));
        assertTrue(status.display().contains("No new save"));
        assertFalse(status.display().contains(" — SAVED"));
    }
}
