package dev.plump.emulator;

/** Player-facing, explicitly non-production E4 storage disposition. */
final class E4JourneyStatus {
    enum State {
        NO_GAME, UNSAVED, PAUSED_UNSAVED, SAVING, COMMITTED, UNCHANGED,
        NOT_COMMITTED, CLEANUP_UNRESOLVED, RECOVERY_REQUIRED, COLD_RECOVERED
    }

    final State state;
    final String game;
    final long sequence;
    final long counter;
    final String detail;

    E4JourneyStatus(State state, String game, long sequence, long counter, String detail) {
        if (state == null) throw new IllegalArgumentException("State required");
        this.state = state;
        this.game = game == null ? "DS" : game;
        this.sequence = sequence;
        this.counter = counter;
        this.detail = detail;
    }

    boolean confirmedSaved() { return state == State.COMMITTED; }

    String display() {
        switch (state) {
            case UNSAVED:
                return game + " — playing. SD changes are NOT SAVED. Save & restart to keep them.";
            case PAUSED_UNSAVED:
                return game + " — paused. SD changes are NOT SAVED; Resume keeps this session.";
            case SAVING:
                return game + " — closing DS disk and checking save. Do not switch yet.";
            case COMMITTED:
                if (counter<0) return game + " — verified filesystem generation " + sequence + " saved.";
                return game + " — SAVED to verified generation " + sequence +
                        " (in-game count " + counter + ").";
            case UNCHANGED:
                if (counter<0) return game + " — unchanged filesystem; verified generation " + sequence + " retained.";
                if (BuildConfig.E4H_PROVISIONING && counter == 0)
                    return game + " — Closed — verified initial storage retained. No game save was created.";
                return game + " — Closed — last verified save preserved (generation " +
                        sequence + ", in-game count " + counter + "). No new save was created.";
            case NOT_COMMITTED:
                return game + " — save NOT confirmed; prior saved progress is protected. " +
                        safeDetail(detail);
            case CLEANUP_UNRESOLVED:
                return game + " — storage cleanup incomplete. Game switching blocked;" +
                        " restart and verify last saved progress. " + safeDetail(detail);
            case RECOVERY_REQUIRED:
                return game + " — recovery required; save not confirmed and switching blocked. " +
                        safeDetail(detail);
            case COLD_RECOVERED:
                if (counter<0) return game + " — reopened verified filesystem generation " + sequence + ". New changes are NOT SAVED.";
                return game + " — restored last verified save: generation " + sequence +
                        ", in-game count " + counter + ". New changes are NOT SAVED.";
            default:
                return "No DS game loaded. Choose a licensed CC0 fixture.";
        }
    }

    static E4JourneyStatus fromOutcome(String game, long sequence, long counter,
             VirtualSdGenerationStore.Outcome outcome, boolean cleanupResolved, String detail) {
        if (!cleanupResolved)
            return new E4JourneyStatus(State.CLEANUP_UNRESOLVED, game, sequence, counter, detail);
        if (outcome == VirtualSdGenerationStore.Outcome.COMMITTED)
            return new E4JourneyStatus(State.COMMITTED, game, sequence, counter, detail);
        if (outcome == VirtualSdGenerationStore.Outcome.NOT_COMMITTED)
            return new E4JourneyStatus(State.NOT_COMMITTED, game, sequence, counter, detail);
        return new E4JourneyStatus(State.RECOVERY_REQUIRED, game, sequence, counter, detail);
    }

    private static String safeDetail(String detail) {
        if (detail == null || detail.isEmpty()) return "No automatic data deletion was performed.";
        // Never display absolute filesystem paths or raw exception traces in gameplay.
        return detail.replaceAll("[/\\\\][^\\s]+", "[private path]");
    }
}
