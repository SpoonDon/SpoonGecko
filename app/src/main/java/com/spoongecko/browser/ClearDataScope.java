package com.spoongecko.browser;

import android.content.Context;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Shared time-interval definitions, removal-estimate formatting/disk-usage helpers,
 * and compact chip-grid builder for clearing browsing data, history, and bookmarks cleanly.
 */
final class ClearDataScope {

    private static final int MAX_WALK_FILES = 25_000;
    private static final long MAX_WALK_MS = 1_500L;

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

    static final class DiskUsage {
        final long cacheBytes;
        final long siteDataBytes;
        final boolean approximate;

        DiskUsage(long cacheBytes, long siteDataBytes, boolean approximate) {
            this.cacheBytes = Math.max(0L, cacheBytes);
            this.siteDataBytes = Math.max(0L, siteDataBytes);
            this.approximate = approximate;
        }
    }

    static final class RemovalEstimate {
        TimeRange range = TimeRange.HOUR_1;
        boolean delHistory;
        boolean delCache;
        boolean delSiteData;
        boolean delDownloads;
        boolean delBookmarks;
        boolean customHistory;
        boolean customBookmarks;
        int historyPages;
        int historyVisits;
        int bookmarkCount;
        int downloadCount;
        int siteRuleCount;
        long cacheBytes;
        long siteDataBytes;
        boolean diskMeasuring;
        boolean diskApproximate;
        boolean countsLoading;

        boolean hasAnyTypeSelected() {
            return delHistory || delCache || delSiteData || delDownloads || delBookmarks;
        }

        long totalDiskBytes() {
            long total = 0L;
            if (delCache) total += cacheBytes;
            if (delSiteData) total += siteDataBytes;
            return total;
        }
    }

    private ClearDataScope() {}

    static String formatBytes(long bytes) {
        if (bytes <= 0L) return "0 B";
        if (bytes < 1024L) return bytes + " B";
        final String[] units = {"KB", "MB", "GB", "TB"};
        double value = bytes / 1024.0;
        int unitIdx = 0;
        while (value >= 1024.0 && unitIdx < units.length - 1) {
            value /= 1024.0;
            unitIdx++;
        }
        return value >= 100.0
                ? String.format(Locale.US, "%.0f %s", value, units[unitIdx])
                : String.format(Locale.US, "%.1f %s", value, units[unitIdx]);
    }

    static String formatCount(int count, String singular, String plural) {
        return count + " " + (count == 1 ? singular : plural);
    }

    static String formatHistorySubtitle(int pages, int visits, boolean customPicked, boolean loading) {
        if (loading) return customPicked ? formatCount(pages, "selected item", "selected items") + " · counting..." : "Calculating...";
        if (customPicked) {
            if (visits > pages) {
                return formatCount(pages, "selected item", "selected items")
                        + " (" + formatCount(visits, "visit", "visits") + ")";
            }
            return formatCount(pages, "selected item", "selected items");
        }
        if (pages <= 0) return "0 pages";
        if (visits > pages) {
            return formatCount(pages, "page", "pages")
                    + " (" + formatCount(visits, "visit", "visits") + ")";
        }
        return formatCount(pages, "page", "pages");
    }

    static String formatBytesSubtitle(long bytes, boolean measuring, boolean approximate, boolean allTimeNote) {
        if (measuring) return "Measuring...";
        final String size = (approximate ? "~" : "") + formatBytes(bytes);
        return allTimeNote ? size + " (all time)" : size;
    }

    static String formatSiteDataSubtitle(long bytes, int siteRuleCount, boolean includeRules,
                                           boolean measuring, boolean approximate, boolean allTimeNote) {
        final List<String> parts = new ArrayList<>(2);
        if (measuring) {
            parts.add("Measuring...");
        } else {
            parts.add((approximate ? "~" : "") + formatBytes(bytes));
        }
        if (includeRules && siteRuleCount > 0) {
            parts.add(formatCount(siteRuleCount, "site rule", "site rules"));
        }
        final String base = String.join(" · ", parts);
        return allTimeNote ? base + " (all time)" : base;
    }

    static String formatTotalBadge(RemovalEstimate est) {
        if (est == null || !est.hasAnyTypeSelected()) return "";
        if ((est.delCache || est.delSiteData) && est.diskMeasuring) {
            return "Measuring...";
        }
        final long diskBytes = est.totalDiskBytes();
        if (diskBytes > 0L) {
            return (est.diskApproximate ? "~" : "") + formatBytes(diskBytes);
        }
        final int totalEntries =
                (est.delHistory ? est.historyPages : 0)
                        + (est.delBookmarks ? est.bookmarkCount : 0)
                        + (est.delDownloads ? est.downloadCount : 0)
                        + (est.delSiteData && est.range == TimeRange.ALL_TIME ? est.siteRuleCount : 0);
        if (est.countsLoading) return "Calculating...";
        if (totalEntries > 0) {
            return formatCount(totalEntries, "item", "items");
        }
        return (est.delCache || est.delSiteData) ? "0 B" : "0 items";
    }

    static String formatSummaryBody(RemovalEstimate est) {
        if (est == null || !est.hasAnyTypeSelected()) {
            return "Select at least one data type above.";
        }
        final List<String> parts = new ArrayList<>(5);
        if (est.delHistory) {
            if (est.countsLoading) {
                parts.add("history (counting...)");
            } else if (est.historyPages > 0) {
                final String h = formatCount(est.historyPages, "history page", "history pages");
                parts.add(est.historyVisits > est.historyPages
                        ? h + " (" + est.historyVisits + " visits)"
                        : h);
            }
        }
        if (est.delCache) {
            if (est.diskMeasuring) {
                parts.add("cache (measuring...)");
            } else if (est.cacheBytes > 0L) {
                parts.add((est.diskApproximate ? "~" : "") + formatBytes(est.cacheBytes) + " cache");
            } else {
                parts.add("0 B cache");
            }
        }
        if (est.delSiteData) {
            final boolean includeRules = est.range == TimeRange.ALL_TIME && est.siteRuleCount > 0;
            if (est.diskMeasuring) {
                parts.add("cookies/site data (measuring...)");
            } else if (est.siteDataBytes > 0L) {
                parts.add((est.diskApproximate ? "~" : "") + formatBytes(est.siteDataBytes) + " site data");
            } else if (!includeRules) {
                parts.add("0 B site data");
            }
            if (includeRules) {
                parts.add(formatCount(est.siteRuleCount, "site rule", "site rules"));
            }
        }
        if (est.delDownloads && est.downloadCount > 0) {
            parts.add(formatCount(est.downloadCount, "download record", "download records"));
        }
        if (est.delBookmarks) {
            if (est.countsLoading) {
                parts.add("bookmarks (counting...)");
            } else if (est.bookmarkCount > 0) {
                parts.add(formatCount(est.bookmarkCount, "bookmark", "bookmarks"));
            }
        }
        if (parts.isEmpty()) {
            if (est.countsLoading) return "Calculating...";
            return "Nothing to remove in this time range.";
        }
        return String.join(" · ", parts);
    }

    static String formatClearButtonLabel(RemovalEstimate est) {
        if (est == null || !est.hasAnyTypeSelected()) {
            return "Clear selected";
        }
        final String base;
        if (est.delHistory && est.customHistory
                && !est.delCache && !est.delSiteData && !est.delDownloads && !est.delBookmarks) {
            base = "Clear (" + formatCount(est.historyPages, "history item", "history items") + ")";
        } else if (est.delBookmarks && est.customBookmarks
                && !est.delHistory && !est.delCache && !est.delSiteData && !est.delDownloads) {
            base = "Clear (" + formatCount(est.bookmarkCount, "bookmark", "bookmarks") + ")";
        } else if (est.range == TimeRange.ALL_TIME) {
            base = "Clear all time";
        } else {
            final boolean rangeApplies = (est.delHistory && !est.customHistory)
                    || (est.delBookmarks && !est.customBookmarks)
                    || est.delDownloads;
            final boolean customOnly = (est.delHistory && est.customHistory)
                    || (est.delBookmarks && est.customBookmarks);
            if (rangeApplies) {
                base = "Clear (" + est.range.chipLabel + ")";
            } else if (customOnly) {
                base = "Clear selected items";
            } else {
                base = "Clear (" + est.range.chipLabel + ")";
            }
        }
        final String badge = (!est.diskMeasuring && est.totalDiskBytes() > 0L)
                ? (est.diskApproximate ? "~" : "") + formatBytes(est.totalDiskBytes())
                : "";
        if (!badge.isEmpty()) {
            return base.endsWith(")")
                    ? base.substring(0, base.length() - 1) + " · " + badge + ")"
                    : base + " (" + badge + ")";
        }
        return base;
    }

    /**
     * Walks GeckoView's cache and site-data directories under app storage to report real
     * disk bytes removable by Clear Browsing Data. Bounded by file count and wall time.
     */
    static DiskUsage measureGeckoDiskUsage(Context ctx) {
        if (ctx == null) return new DiskUsage(0L, 0L, false);
        final Context app = ctx.getApplicationContext();
        final WalkBudget budget = new WalkBudget(MAX_WALK_FILES, System.nanoTime() + MAX_WALK_MS * 1_000_000L);
        long cacheBytes = 0L;
        long siteDataBytes = 0L;

        final File[] mozillaRoots = {
                new File(app.getCacheDir(), "mozilla"),
                new File(app.getFilesDir(), "mozilla")
        };
        for (File root : mozillaRoots) {
            if (!root.isDirectory()) continue;
            final File[] children = root.listFiles();
            if (children == null) continue;
            for (File child : children) {
                if (budget.exhausted()) break;
                if (!child.isDirectory()) continue;
                cacheBytes += sumIfDir(new File(child, "cache2"), budget);
                cacheBytes += sumIfDir(new File(child, "OfflineCache"), budget);
                cacheBytes += sumIfDir(new File(child, "startupCache"), budget);
                cacheBytes += sumIfDir(new File(child, "thumbnails"), budget);
                cacheBytes += sumIfDir(new File(child, "shader-cache"), budget);

                // Only count persistent site-data stores inside filesDir/mozilla profiles.
                if (root == mozillaRoots[1]) {
                    siteDataBytes += sumIfDir(new File(child, "storage"), budget);
                    siteDataBytes += sumMatchingFiles(child, "cookies.sqlite", budget);
                    siteDataBytes += sumMatchingFiles(child, "webappsstore.sqlite", budget);
                    siteDataBytes += sumMatchingFiles(child, "ls-archive.sqlite", budget);
                }
            }
        }
        return new DiskUsage(cacheBytes, siteDataBytes, budget.truncated);
    }

    private static final class WalkBudget {
        int remainingFiles;
        final long deadlineNanos;
        boolean truncated;

        WalkBudget(int maxFiles, long deadlineNanos) {
            this.remainingFiles = maxFiles;
            this.deadlineNanos = deadlineNanos;
        }

        boolean exhausted() {
            if (remainingFiles <= 0 || System.nanoTime() > deadlineNanos) {
                truncated = true;
                return true;
            }
            return false;
        }
    }

    private static long sumMatchingFiles(File dir, String prefix, WalkBudget budget) {
        if (dir == null || !dir.isDirectory() || budget.exhausted()) return 0L;
        final File[] files = dir.listFiles();
        if (files == null) return 0L;
        long total = 0L;
        for (File f : files) {
            if (budget.exhausted()) break;
            if (f.isFile() && f.getName().startsWith(prefix)) {
                budget.remainingFiles--;
                total += Math.max(0L, f.length());
            }
        }
        return total;
    }

    private static long sumIfDir(File root, WalkBudget budget) {
        if (root == null || !root.isDirectory() || budget.exhausted()) return 0L;
        long total = 0L;
        final ArrayDeque<File> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty() && !budget.exhausted()) {
            final File dir = stack.pop();
            final File[] entries = dir.listFiles();
            if (entries == null) continue;
            for (File f : entries) {
                if (budget.exhausted()) break;
                if (f.isDirectory()) {
                    stack.push(f);
                } else if (f.isFile()) {
                    budget.remainingFiles--;
                    total += Math.max(0L, f.length());
                }
            }
        }
        return total;
    }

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
            chip.setTypeface(BrowserDialogs.interTypeface(ctx), android.graphics.Typeface.BOLD);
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
