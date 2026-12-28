package com.spoongecko.browser;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Pure JVM tests for MotionPolish damping and smooth-caret blink math. */
public class MotionPolishTest {

    @Test
    public void dampAlpha_edgeCasesAndBounds() {
        assertEquals(0f, MotionPolish.dampAlpha(0f, 26f), 0.0001f);
        assertEquals(0f, MotionPolish.dampAlpha(-0.016f, 26f), 0.0001f);
        assertEquals(0f, MotionPolish.dampAlpha(0.016f, 0f), 0.0001f);
        assertEquals(0f, MotionPolish.dampAlpha(Float.NaN, 26f), 0.0001f);
        assertEquals(0f, MotionPolish.dampAlpha(0.016f, Float.NaN), 0.0001f);

        final float oneFrame = MotionPolish.dampAlpha(1f / 60f, 26f);
        assertTrue(oneFrame > 0.25f && oneFrame < 0.5f);

        // Huge frame hitch must clamp dt to 50ms rather than jumping wildly.
        final float clamped = MotionPolish.dampAlpha(2.0f, 26f);
        final float fiftyMs = MotionPolish.dampAlpha(0.05f, 26f);
        assertEquals(fiftyMs, clamped, 0.0001f);
        assertTrue(clamped > 0f && clamped < 1f);
    }

    @Test
    public void cursorBlinkAlpha_holdsSolidThenBreathsSmoothly() {
        assertEquals(1f, MotionPolish.cursorBlinkAlpha(0L), 0.0001f);
        assertEquals(1f, MotionPolish.cursorBlinkAlpha(MotionPolish.CURSOR_SOLID_HOLD_MS), 0.0001f);

        final long midCycle = MotionPolish.CURSOR_SOLID_HOLD_MS
                + MotionPolish.CURSOR_BLINK_PERIOD_MS / 2L;
        assertEquals(0f, MotionPolish.cursorBlinkAlpha(midCycle), 0.005f);

        final long quarterCycle = MotionPolish.CURSOR_SOLID_HOLD_MS
                + MotionPolish.CURSOR_BLINK_PERIOD_MS / 4L;
        final float quarter = MotionPolish.cursorBlinkAlpha(quarterCycle);
        assertTrue(quarter > 0.4f && quarter < 0.6f);

        final long fullCycle = MotionPolish.CURSOR_SOLID_HOLD_MS
                + MotionPolish.CURSOR_BLINK_PERIOD_MS;
        assertEquals(1f, MotionPolish.cursorBlinkAlpha(fullCycle), 0.0001f);
    }

    @Test
    public void clampProgress_boundsAndEdgeCases() {
        assertEquals(0, MotionPolish.clampProgress(-10, 100));
        assertEquals(0, MotionPolish.clampProgress(0, 100));
        assertEquals(42, MotionPolish.clampProgress(42, 100));
        assertEquals(100, MotionPolish.clampProgress(150, 100));
        assertEquals(0, MotionPolish.clampProgress(50, 0));
        assertEquals(0, MotionPolish.clampProgress(50, -5));
    }
}
