package com.spoongecko.browser;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Semantic version parser and comparator for SpoonGecko GitHub Release tags
 * (e.g. "v1.2.3", "1.2.3-beta.1", "0.0.0-dev.abc1234", "0.0.1").
 */
final class AppVersion {

    final List<Integer> core;
    final String[] preRelease;

    private AppVersion(List<Integer> core, String[] preRelease) {
        this.core = core;
        this.preRelease = preRelease;
    }

    /** Strips optional leading 'v'/'V' and whitespace for display or comparison. */
    static String stripLeadingV(String raw) {
        if (raw == null) return "";
        String s = raw.trim();
        if (s.length() > 1 && (s.charAt(0) == 'v' || s.charAt(0) == 'V')
                && Character.isDigit(s.charAt(1))) {
            s = s.substring(1);
        }
        return s;
    }

    /** Ensures a clean "v..." tag string for UI display. */
    static String displayTag(String raw) {
        final String clean = stripLeadingV(raw);
        if (clean.isEmpty()) return "";
        return "v" + clean;
    }

    /**
     * Parses a version string. Returns null if {@code raw} contains no leading numeric core.
     */
    static AppVersion parse(String raw) {
        String s = stripLeadingV(raw);
        if (s.isEmpty()) return null;

        final int plusIdx = s.indexOf('+');
        if (plusIdx >= 0) {
            s = s.substring(0, plusIdx).trim();
        }
        if (s.isEmpty()) return null;

        final int dashIdx = s.indexOf('-');
        final String corePart = dashIdx >= 0 ? s.substring(0, dashIdx) : s;
        final String prePart = dashIdx >= 0 ? s.substring(dashIdx + 1).trim() : "";

        final String[] rawSegments = corePart.split("\\.");
        if (rawSegments.length == 0) return null;

        final List<Integer> coreNums = new ArrayList<>(rawSegments.length);
        for (String seg : rawSegments) {
            final String trimmed = seg.trim();
            if (trimmed.isEmpty()) return null;
            try {
                final long val = Long.parseLong(trimmed);
                if (val < 0 || val > Integer.MAX_VALUE) return null;
                coreNums.add((int) val);
            } catch (NumberFormatException e) {
                return null;
            }
        }

        final String[] preParts = prePart.isEmpty() ? new String[0] : prePart.split("\\.");
        return new AppVersion(coreNums, preParts);
    }

    /**
     * Compares two version strings according to SemVer 2.0 ordering.
     * Unparseable strings fall back to case-insensitive lexical comparison against valid ones.
     */
    static int compareVersions(String versionA, String versionB) {
        final AppVersion a = parse(versionA);
        final AppVersion b = parse(versionB);
        if (a == null && b == null) {
            return stripLeadingV(versionA).compareToIgnoreCase(stripLeadingV(versionB));
        }
        if (a == null) return -1;
        if (b == null) return 1;

        final int maxLen = Math.max(a.core.size(), b.core.size());
        for (int i = 0; i < maxLen; i++) {
            final int numA = i < a.core.size() ? a.core.get(i) : 0;
            final int numB = i < b.core.size() ? b.core.get(i) : 0;
            if (numA != numB) return Integer.compare(numA, numB);
        }

        final boolean aHasPre = a.preRelease.length > 0;
        final boolean bHasPre = b.preRelease.length > 0;
        if (!aHasPre && !bHasPre) return 0;
        if (!aHasPre) return 1;
        if (!bHasPre) return -1;

        final int minPre = Math.min(a.preRelease.length, b.preRelease.length);
        for (int i = 0; i < minPre; i++) {
            final int cmp = comparePreIdentifier(a.preRelease[i], b.preRelease[i]);
            if (cmp != 0) return cmp;
        }
        return Integer.compare(a.preRelease.length, b.preRelease.length);
    }

    /** Returns true if {@code candidateVersion} is strictly newer than {@code installedVersion}. */
    static boolean isNewer(String candidateVersion, String installedVersion) {
        final AppVersion candidate = parse(candidateVersion);
        if (candidate == null) return false;
        if (installedVersion == null || installedVersion.trim().isEmpty()) return true;
        return compareVersions(candidateVersion, installedVersion) > 0;
    }

    private static int comparePreIdentifier(String a, String b) {
        final String idA = a == null ? "" : a.trim();
        final String idB = b == null ? "" : b.trim();
        final Long numA = tryParseNonNegativeLong(idA);
        final Long numB = tryParseNonNegativeLong(idB);
        if (numA != null && numB != null) {
            return Long.compare(numA, numB);
        }
        if (numA != null) return -1;
        if (numB != null) return 1;
        return idA.toLowerCase(Locale.ROOT).compareTo(idB.toLowerCase(Locale.ROOT));
    }

    private static Long tryParseNonNegativeLong(String s) {
        if (s == null || s.isEmpty()) return null;
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) return null;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
