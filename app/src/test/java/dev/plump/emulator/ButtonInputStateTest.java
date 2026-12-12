package dev.plump.emulator;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;

public final class ButtonInputStateTest {
    private static final int A = 1 << 8;
    private static final int B = 1;
    private static final int UP = 1 << 4;
    private static final int L = 1 << 10;

    @Test public void pointerIdsSurviveReorderingButLiftedFingersAreExcluded() {
        ButtonInputState state = new ButtonInputState(() -> true);
        state.press(2);
        state.press(9);
        state.beginFrame();
        state.sample(2, A);
        state.sample(9, L | UP);
        assertEquals(A | L | UP, state.mask());
        state.lift(2);
        state.beginFrame();
        state.sample(9, L | UP);
        state.sample(2, A); // POINTER_UP still includes the lifted pointer.
        assertEquals(L | UP, state.mask());
        state.lift(9);
        state.beginFrame();
        state.sample(9, L);
        assertEquals(0, state.mask());
    }

    @Test public void staleMovesAfterReleaseCannotResurrectButtons() {
        ButtonInputState state = new ButtonInputState(() -> true);
        state.press(12);
        state.press(7);
        state.beginFrame();
        state.sample(12, A);
        state.sample(7, B);
        assertEquals(A | B, state.mask());
        state.clear(); // Cancel, pause, loss of focus or a change in geometry.
        assertEquals(0, state.mask());
        state.beginFrame();
        state.sample(12, UP);
        state.sample(7, B);
        assertEquals(0, state.mask());

        state.press(3);
        state.beginFrame();
        state.sample(12, A);
        state.sample(3, L);
        assertEquals(L, state.mask());
        state.press(12); // A new down event may reuse an old ID.
        state.beginFrame();
        state.sample(12, UP);
        state.sample(3, L);
        assertEquals(UP | L, state.mask());
    }

    @Test public void liftingOneOfTwoFingersOnTheSameButtonKeepsItPressed() {
        ButtonInputState state = new ButtonInputState(() -> true);
        state.press(0);
        state.press(31);
        state.beginFrame();
        state.sample(31, A);
        state.sample(0, A);
        assertEquals(A, state.mask());
        state.lift(0);
        state.beginFrame();
        state.sample(31, A);
        state.sample(0, B);
        assertEquals(A, state.mask());
        state.lift(31);
        state.beginFrame();
        state.sample(31, A);
        assertEquals(0, state.mask());
    }

    @Test public void aPressBegunDuringPauseCannotSlideOrJoinAnotherPressOnResume() {
        AtomicBoolean running = new AtomicBoolean(false);
        ButtonInputState left = new ButtonInputState(running::get);
        ButtonInputState right = new ButtonInputState(running::get);
        left.press(2);
        left.beginFrame();
        left.sample(2, UP);
        running.set(true);
        right.press(3);
        right.beginFrame();
        right.sample(3, A);
        assertEquals(A, left.mask() | right.mask());
        left.beginFrame();
        left.sample(2, L);
        assertEquals(A, left.mask() | right.mask());
        left.press(5);
        left.beginFrame();
        left.sample(2, UP);
        left.sample(5, L);
        assertEquals(A | L, left.mask() | right.mask());
    }

    @Test public void slideOffAndBackDoesNotRequireAnotherPress() {
        ButtonInputState state = new ButtonInputState(() -> true);
        state.press(4);
        state.beginFrame();
        state.sample(4, A);
        assertEquals(A, state.mask());
        state.beginFrame();
        state.sample(4, 0);
        assertEquals(0, state.mask());
        state.beginFrame();
        state.sample(4, B);
        assertEquals(B, state.mask());
    }
}
