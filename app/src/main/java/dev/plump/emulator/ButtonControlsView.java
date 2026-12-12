package dev.plump.emulator;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;

import java.util.function.BooleanSupplier;

/** Shared gesture lifetime for the one-screen and DS virtual buttons. */
abstract class ButtonControlsView extends View {
    private final ButtonInputState pointers;
    private int mask;

    ButtonControlsView(Context context, BooleanSupplier acceptsInput) {
        super(context);
        pointers = new ButtonInputState(() -> hasWindowFocus() && acceptsInput.getAsBoolean());
    }

    abstract int hit(float x, float y);
    abstract void buttonsChanged(int buttons);
    final int mask() { return mask; }

    private void publish() {
        int next = pointers.mask();
        if (mask == next) return;
        mask = next;
        invalidate();
        buttonsChanged(next);
    }

    final void releaseAll() {
        pointers.clear();
        publish();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        releaseAll();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused) releaseAll();
    }

    @Override public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_UP:
                releaseAll();
                if (action == MotionEvent.ACTION_UP) performClick();
                return true;
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
                if (action == MotionEvent.ACTION_DOWN) pointers.clear();
                pointers.press(event.getPointerId(event.getActionIndex()));
                break;
            case MotionEvent.ACTION_POINTER_UP:
                pointers.lift(event.getPointerId(event.getActionIndex()));
                break;
            case MotionEvent.ACTION_MOVE:
                break;
            default:
                return super.onTouchEvent(event);
        }
        pointers.beginFrame();
        for (int i = 0; i < event.getPointerCount(); i++)
            pointers.sample(event.getPointerId(i), hit(event.getX(i), event.getY(i)));
        publish();
        return true;
    }

    @Override public boolean performClick() { super.performClick(); return true; }
}
