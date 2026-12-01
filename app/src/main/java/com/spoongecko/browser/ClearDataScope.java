package com.spoongecko.browser;

import android.content.Context;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Consumer;

/**
 * Shared time-interval definitions and compact chip-grid builder for clearing
 * browsing data, history, and bookmarks cleanly without clutter.
 */
final class ClearDataScope {

    enum TimeRange {
        MIN_15("15 min", "Last 15 minutes", 15L * 60_000L),
        HOUR_1("1 hour", "Last hour", 60L * 60_000L),
        HOUR_24("24 hours", "Last 24 hours", 24L * 60L * 60_000L),
        WEEKS_4("4 weeks", "Last 4 weeks", 28L * 24L * 60L * 60_000L),
        ALL_TIME("All time", "All time", 0L);

        final String chipLabel;
        final String displayLabel;
        final long durationMs;

        TimeRange(String chipLabel, String displayLabel, long durationMs) {
            this.chipLabel = chipLabel;
            this.displayLabel = displayLabel;
            this.durationMs = durationMs;
        }

        long sinceEpochMs(long nowMs) {
            return durationMs <= 0L ? 0L : Math.max(1L, nowMs - durationMs);
        }
    }

    private ClearDataScope() {}

    /**
     * Builds a 2-row balanced grid of glass pill chips for selecting one of the 5
     * standard time ranges.
     */
    static LinearLayout buildTimeRangeGrid(Context ctx, TimeRange initial,
                                             Consumer<TimeRange> onSelected) {
        final float density = ctx.getResources().getDisplayMetrics().density;
        final int gap = Math.round(6f * density);
        final int chipH = Math.round(36f * density);

        final LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);

        final LinearLayout row1 = new LinearLayout(ctx);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout row2 = new LinearLayout(ctx);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        final LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        row2Lp.topMargin = gap;

        final TimeRange[] values = TimeRange.values();
        final TextView[] chips = new TextView[values.length];
        final TimeRange[] current = {initial != null ? initial : TimeRange.ALL_TIME};

        final Runnable updateChips = () -> {
            for (int i = 0; i < values.length; i++) {
                final boolean sel = values[i] == current[0];
                chips[i].setBackgroundResource(sel ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
                chips[i].setTextColor(sel ? 0xFFFFFFFF : 0xB3FFFFFF);
            }
        };

        for (int i = 0; i < values.length; i++) {
            final TimeRange range = values[i];
            final TextView chip = new TextView(ctx);
            chip.setText(range.chipLabel);
            chip.setTextSize(12);
            chip.setTypeface(ctx.getResources().getFont(R.font.inter), android.graphics.Typeface.BOLD);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setClickable(true);
            chip.setFocusable(true);
            chip.setOnClickListener(v -> {
                if (current[0] == range) return;
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                current[0] = range;
                updateChips.run();
                if (onSelected != null) onSelected.accept(range);
            });
            chips[i] = chip;

            final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, chipH, 1f);
            if (i < 3) {
                if (i > 0) lp.setMarginStart(gap);
                row1.addView(chip, lp);
            } else {
                if (i > 3) lp.setMarginStart(gap);
                row2.addView(chip, lp);
            }
        }

        updateChips.run();
        root.addView(row1);
        root.addView(row2, row2Lp);
        return root;
    }
}
