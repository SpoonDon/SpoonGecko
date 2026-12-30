package com.spoongecko.browser;

import java.util.UUID;

/**
 * Metadata for a user-created or link-created group of tabs.
 * Private (incognito) groups live only in memory and never mix with normal tabs.
 */
public final class TabGroup {

    /** Curated high-contrast accents for dark glass surfaces. */
    public static final int[] PALETTE = {
            0xFF3B82F6, // Blue
            0xFF8B5CF6, // Violet
            0xFF06B6D4, // Cyan
            0xFF10B981, // Emerald
            0xFFF59E0B, // Amber
            0xFFF97316, // Orange
            0xFFF43F5E, // Rose
            0xFF94A3B8  // Slate
    };

    public static final String[] COLOR_NAMES = {
            "Blue", "Violet", "Cyan", "Emerald", "Amber", "Orange", "Rose", "Slate"
    };

    public final String id;
    public String title;
    public int colorIndex;
    public boolean collapsed;
    public final boolean isPrivate;

    public TabGroup(String id, String title, int colorIndex, boolean collapsed, boolean isPrivate) {
        this.id = (id == null || id.trim().isEmpty()) ? UUID.randomUUID().toString() : id.trim();
        this.title = sanitizeTitle(title);
        this.colorIndex = clampColorIndex(colorIndex);
        this.collapsed = collapsed;
        this.isPrivate = isPrivate;
    }

    public static int clampColorIndex(int index) {
        if (index < 0 || index >= PALETTE.length) return 0;
        return index;
    }

    public static String sanitizeTitle(String raw) {
        if (raw == null) return "";
        final String trimmed = raw.trim();
        if (trimmed.length() <= 48) return trimmed;
        int end = 48;
        if (Character.isHighSurrogate(trimmed.charAt(end - 1))) {
            end--;
        }
        return trimmed.substring(0, end).trim();
    }

    public int accentColor() {
        return PALETTE[clampColorIndex(colorIndex)];
    }

    public int fillColor(int alpha) {
        return (accentColor() & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    public String displayTitle(String fallbackLabel) {
        return (title != null && !title.isEmpty()) ? title : fallbackLabel;
    }

    public TabGroup copy() {
        return new TabGroup(id, title, colorIndex, collapsed, isPrivate);
    }

    public static String suggestTitleForUrl(String url) {
        if (url == null || url.trim().isEmpty()) return "";
        String host = LocalAddress.hostOf(url);
        if (host == null || host.isEmpty()) return "";
        if (host.startsWith("www.") && host.length() > 4) {
            host = host.substring(4);
        } else if (host.startsWith("m.") && host.length() > 2 && host.indexOf('.', 2) > 0) {
            host = host.substring(2);
        }
        return sanitizeTitle(host);
    }

    public static String suggestTitleForPair(Tab first, Tab second) {
        final String a = first != null ? suggestTitleForUrl(first.url) : "";
        if (!a.isEmpty()) return a;
        return second != null ? suggestTitleForUrl(second.url) : "";
    }

    public static String suggestTitleForTabs(java.util.List<Tab> tabs) {
        if (tabs == null || tabs.isEmpty()) return "";
        String common = null;
        for (Tab t : tabs) {
            if (t == null) continue;
            final String h = suggestTitleForUrl(t.url);
            if (h.isEmpty()) continue;
            if (common == null) {
                common = h;
            } else if (!common.equalsIgnoreCase(h)) {
                return "";
            }
        }
        return common != null ? common : "";
    }
}
