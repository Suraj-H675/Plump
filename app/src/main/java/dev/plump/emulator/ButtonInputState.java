package dev.plump.emulator;

import java.util.BitSet;
import java.util.function.BooleanSupplier;

/** A pointer belongs to these controls only after its own down event. */
final class ButtonInputState {
    private final BitSet pressed = new BitSet();
    private final BooleanSupplier acceptsInput;
    private int mask;

    ButtonInputState(BooleanSupplier acceptsInput) {
        this.acceptsInput = acceptsInput;
    }

    void clear() {
        pressed.clear();
        mask = 0;
    }

    // Filtering only the final mask lets touches begun while paused leak into
    // the next run, either by sliding or through another simultaneous press.
    void press(int pointerId) { pressed.set(pointerId, acceptsInput.getAsBoolean()); }
    void lift(int pointerId) { pressed.clear(pointerId); }

    // Each event reports all current positions, including the finger being lifted.
    // Rebuild the mask, but never re-enroll a held finger after a pause or relayout.
    void beginFrame() { mask = 0; }
    void sample(int pointerId, int heldButtons) {
        if (pressed.get(pointerId)) mask |= heldButtons;
    }

    int mask() { return mask; }
}
