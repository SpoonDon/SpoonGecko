package com.spoongecko.browser;

import android.content.Context;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Renders the Home screen quick-access bookmark shortcut grid and "Add shortcut"
 * tile for {@link MainActivity}.
 */
final class MainActivityHomeShortcuts {

    static final int HOME_BOOKMARK_LIMIT = 10;

    private static final int[] QUICK_TILE_COLORS = {
            0xFF5E5CE6, 0xFF0A84FF, 0xFF30B0C7, 0xFF32A852,
            0xFFD99A00, 0xFFE8590C, 0xFFD6336C, 0xFF7048E8
    };

    interface Host {
        boolean isUsable();
        HomeBookmarkDialogs getHomeBookmarkDialogs();
        void clearBarFocusIfFocused();
        void navigateToUrl(String url);
        void openUrlInNewTab(String url, boolean privateMode);
        void openNewWindow(boolean privateMode, String url);
        void refreshHomeBookmarks();
    }

    private MainActivityHomeShortcuts() {}

    static void render(Context ctx, View section, LinearLayout grid,
                       boolean privateUiShown, List<BookmarkEntity> cache, Host host) {
        if (section == null || grid == null) return;
        if (privateUiShown || cache == null || cache.isEmpty()) {
            section.setVisibility(View.GONE);
            return;
        }
        final List<BookmarkEntity> valid = new ArrayList<>();
        for (final BookmarkEntity item : cache) {
            if (item != null && !TextUtils.isEmpty(item.url)) {
                valid.add(item);
            }
        }
        if (valid.isEmpty()) {
            section.setVisibility(View.GONE);
            return;
        }

        section.setVisibility(View.VISIBLE);
        grid.removeAllViews();

        final float density = ctx.getResources().getDisplayMetrics().density;
        final int gapH = Math.round(4f * density);
        final int rowGap = Math.round(8f * density);

        final List<View> tiles = new ArrayList<>(valid.size() + 1);
        for (final BookmarkEntity item : valid) {
            tiles.add(buildQuickAccessTile(ctx, item, density, host));
        }
        if (valid.size() < HOME_BOOKMARK_LIMIT) {
            tiles.add(buildAddShortcutTile(ctx, density, host));
        }

        final int columns = 4;
        final int total = tiles.size();
        for (int start = 0; start < total; start += columns) {
            final int end = Math.min(total, start + columns);
            final int rowCount = end - start;

            final LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setWeightSum(columns);
            row.setBaselineAligned(false);

            final boolean centerPartialSingleRow = (start == 0 && total < columns);
            if (centerPartialSingleRow) {
                final float sideWeight = (columns - rowCount) / 2f;
                addRowSpacer(ctx, row, sideWeight);
            }

            for (int i = start; i < end; i++) {
                final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                lp.setMargins(gapH, 0, gapH, 0);
                row.addView(tiles.get(i), lp);
            }

            if (centerPartialSingleRow) {
                final float sideWeight = (columns - rowCount) / 2f;
                addRowSpacer(ctx, row, sideWeight);
            } else if (rowCount < columns) {
                addRowSpacer(ctx, row, columns - rowCount);
            }

            final LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (start > 0) rlp.topMargin = rowGap;
            grid.addView(row, rlp);
        }
    }

    private static void addRowSpacer(Context ctx, LinearLayout row, float weight) {
        if (weight <= 0f) return;
        row.addView(new View(ctx), new LinearLayout.LayoutParams(0, 0, weight));
    }

    private static View buildQuickAccessTile(final Context ctx, final BookmarkEntity item,
                                             float density, final Host host) {
        final int tilePadH = Math.round(6f * density);
        final int tilePadV = Math.round(9f * density);
        final int badgeSize = Math.round(42f * density);
        final int badgeRadius = Math.round(12f * density);

        final String hostLabel = HomeBookmarkDialogs.hostLabel(item.url);
        final String displayLabel = HomeBookmarkDialogs.displayTitle(item);
        final String key = hostLabel.isEmpty() ? displayLabel : hostLabel;
        final char firstChar = key.isEmpty() ? '?' : key.charAt(0);
        final int bgColor = QUICK_TILE_COLORS[Math.abs(key.hashCode()) % QUICK_TILE_COLORS.length];

        final LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setBackgroundResource(R.drawable.bg_glass_quick_tile);
        tile.setPadding(tilePadH, tilePadV, tilePadH, tilePadV);
        tile.setClickable(true);
        tile.setFocusable(true);
        tile.setLongClickable(true);
        tile.setContentDescription(displayLabel);
        MotionPolish.attachPressScale(tile, 0.93f);

        final FrameLayout iconBox = new FrameLayout(ctx);
        final GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setCornerRadius(badgeRadius);
        badgeBg.setColor((bgColor & 0x00FFFFFF) | 0x38000000);
        badgeBg.setStroke(Math.max(1, Math.round(density)), (bgColor & 0x00FFFFFF) | 0x66000000);

        final TextView letterView = new TextView(ctx);
        letterView.setGravity(Gravity.CENTER);
        letterView.setText(Character.isLetterOrDigit(firstChar)
                ? String.valueOf(firstChar).toUpperCase(Locale.ROOT) : "\u2022");
        letterView.setTextColor(0xF5FFFFFF);
        letterView.setTextSize(16);
        letterView.setTypeface(letterView.getTypeface(), Typeface.BOLD);
        letterView.setBackground(badgeBg);
        iconBox.addView(letterView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        final ImageView faviconView = new ImageView(ctx);
        faviconView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        FaviconStore.applyRoundedOutline(faviconView, 12f);
        iconBox.addView(faviconView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        FaviconStore.get(ctx).bindInto(faviconView, item.url, 0, true);

        tile.addView(iconBox, new LinearLayout.LayoutParams(badgeSize, badgeSize));

        final TextView titleView = new TextView(ctx);
        titleView.setText(displayLabel);
        titleView.setTypeface(BrowserDialogs.interTypeface(ctx));
        titleView.setTextColor(0xD9FFFFFF);
        titleView.setTextSize(11);
        titleView.setGravity(Gravity.CENTER);
        titleView.setSingleLine(true);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        final LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = Math.round(6f * density);
        tile.addView(titleView, tlp);

        tile.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            if (!BookmarkRepository.isBookmarkable(item.url, item.title)) {
                Toast.makeText(ctx,
                        ctx.getString(R.string.bookmark_invalid_url_toast),
                        Toast.LENGTH_SHORT).show();
                return;
            }
            host.clearBarFocusIfFocused();
            host.navigateToUrl(item.url);
        });
        tile.setOnLongClickListener(v -> {
            final HomeBookmarkDialogs homeBookmarkDialogs = host.getHomeBookmarkDialogs();
            if (!host.isUsable() || homeBookmarkDialogs == null) {
                return false;
            }
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            host.clearBarFocusIfFocused();
            homeBookmarkDialogs.showActionsDialog(item, bgColor, new HomeBookmarkDialogs.Actions() {
                @Override public void onOpenInNewTab(String url) {
                    host.openUrlInNewTab(url, false);
                }
                @Override public void onOpenInIncognitoTab(String url) {
                    host.openUrlInNewTab(url, true);
                }
                @Override public void onOpenInNewWindow(String url) {
                    host.openNewWindow(false, url);
                }
                @Override public void onOpenInIncognitoWindow(String url) {
                    host.openNewWindow(true, url);
                }
                @Override public void onChanged() {
                    host.refreshHomeBookmarks();
                }
            });
            return true;
        });

        return tile;
    }

    private static View buildAddShortcutTile(final Context ctx, float density, final Host host) {
        final int tilePadH = Math.round(6f * density);
        final int tilePadV = Math.round(9f * density);
        final int badgeSize = Math.round(42f * density);
        final int iconPad = Math.round(11f * density);

        final LinearLayout tile = new LinearLayout(ctx);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setBackgroundResource(R.drawable.bg_glass_quick_tile_add);
        tile.setPadding(tilePadH, tilePadV, tilePadH, tilePadV);
        tile.setClickable(true);
        tile.setFocusable(true);
        tile.setContentDescription(ctx.getString(R.string.cd_home_quick_add));
        MotionPolish.attachPressScale(tile, 0.93f);

        final ImageView plusIcon = new ImageView(ctx);
        plusIcon.setImageResource(R.drawable.ic_add);
        plusIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        plusIcon.setPadding(iconPad, iconPad, iconPad, iconPad);
        plusIcon.setColorFilter(0xB3FFFFFF, PorterDuff.Mode.SRC_IN);
        tile.addView(plusIcon, new LinearLayout.LayoutParams(badgeSize, badgeSize));

        final TextView label = new TextView(ctx);
        label.setText(ctx.getString(R.string.home_quick_add));
        label.setTypeface(BrowserDialogs.interTypeface(ctx));
        label.setTextColor(0x99FFFFFF);
        label.setTextSize(11);
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        final LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tlp.topMargin = Math.round(6f * density);
        tile.addView(label, tlp);

        tile.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            final HomeBookmarkDialogs homeBookmarkDialogs = host.getHomeBookmarkDialogs();
            if (homeBookmarkDialogs != null) {
                host.clearBarFocusIfFocused();
                homeBookmarkDialogs.showEditDialog(null, host::refreshHomeBookmarks);
            }
        });

        return tile;
    }
}
