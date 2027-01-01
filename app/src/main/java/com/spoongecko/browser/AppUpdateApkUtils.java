package com.spoongecko.browser;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Stateless APK staging, signature/lineage verification, and release-note
 * formatting utilities used by {@link AppUpdateManager}.
 */
final class AppUpdateApkUtils {

    private static final String TAG = "SpoonGecko";
    static final long MAX_UPDATE_APK_BYTES = 512L * 1024 * 1024;
    static final String STAGED_UPDATE_PREFIX = "update_verified_";
    static final String STAGED_PART_PREFIX = "update_downloading_";

    private AppUpdateApkUtils() {}

    static File stagedApkFileForRelease(Context ctx, AppUpdateClient.ReleaseInfo release) {
        if (ctx == null || release == null) return null;
        final File stagedDir = UploadFileProvider.stagedRoot(ctx);
        final String safeTag = sanitizeTag(release.tagName);
        return new File(stagedDir, STAGED_UPDATE_PREFIX + safeTag + ".apk");
    }

    static File stagedPartFileForRelease(Context ctx, AppUpdateClient.ReleaseInfo release) {
        final File stagedDir = UploadFileProvider.stagedRoot(ctx);
        final String safeTag = sanitizeTag(release.tagName);
        return new File(stagedDir, STAGED_PART_PREFIX + safeTag + ".apk.part");
    }

    static String sanitizeTag(String tag) {
        if (tag == null || tag.trim().isEmpty()) return "latest";
        return tag.trim().replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    static boolean promotePartToFinalApk(File partFile, File finalApk) {
        if (partFile == null || finalApk == null || !partFile.isFile()) return false;
        if (finalApk.exists()) {
            //noinspection ResultOfMethodCallIgnored
            finalApk.delete();
        }
        return partFile.renameTo(finalApk) && finalApk.isFile() && finalApk.length() > 0L;
    }

    static void cleanupStagedUpdates(File stagedDir, File keepFile) {
        if (stagedDir == null || !stagedDir.isDirectory()) return;
        final File[] files = stagedDir.listFiles();
        if (files == null) return;
        String keepCanonical = null;
        if (keepFile != null) {
            try {
                keepCanonical = keepFile.getCanonicalPath();
            } catch (IOException ignored) {}
        }
        for (File f : files) {
            if (f == null || !f.isFile()) continue;
            final String name = f.getName();
            final boolean isUpdateArtifact =
                    (name.startsWith(STAGED_UPDATE_PREFIX) && name.endsWith(".apk"))
                    || (name.startsWith(STAGED_PART_PREFIX) && name.endsWith(".apk.part"));
            if (!isUpdateArtifact) continue;
            if (keepCanonical != null) {
                try {
                    if (keepCanonical.equals(f.getCanonicalPath())) continue;
                } catch (IOException ignored) {}
            }
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    // ------------------------------------------------------------------
    // APK package & signature verification
    // ------------------------------------------------------------------

    static boolean verifyApkMatchesInstalledApp(Context appCtx, File apkFile) {
        if (appCtx == null || apkFile == null || !apkFile.isFile()) return false;
        if (apkFile.length() <= 0L || apkFile.length() > MAX_UPDATE_APK_BYTES) return false;
        try {
            final PackageManager pm = appCtx.getPackageManager();
            final String expectedPkg = appCtx.getPackageName();
            final PackageInfo installedInfo = installedSignedPackageInfo(pm, expectedPkg);
            if (installedInfo == null) return false;

            final PackageInfo archiveInfo = archivePackageInfo(pm, apkFile.getAbsolutePath());
            if (archiveInfo == null || !expectedPkg.equals(archiveInfo.packageName)) {
                return false;
            }
            if (packageVersionCode(archiveInfo) < packageVersionCode(installedInfo)) {
                Log.w(TAG, "update APK rejected: versionCode downgrade");
                return false;
            }
            return verifySigningLineageCompatible(installedInfo, archiveInfo);
        } catch (Exception e) {
            Log.w(TAG, "update APK signature check failed", e);
            return false;
        }
    }

    private static boolean verifySigningLineageCompatible(PackageInfo installedInfo,
                                                          PackageInfo archiveInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                && installedInfo.signingInfo != null
                && archiveInfo.signingInfo != null) {
            final SigningInfo instSi = installedInfo.signingInfo;
            final SigningInfo archSi = archiveInfo.signingInfo;
            if (instSi.hasMultipleSigners() || archSi.hasMultipleSigners()) {
                final Set<String> instMulti = digestsOf(instSi.getApkContentsSigners());
                final Set<String> archMulti = digestsOf(archSi.getApkContentsSigners());
                return !instMulti.isEmpty() && instMulti.equals(archMulti);
            }
            final String instCurrent = currentSignerDigest(instSi);
            final List<String> archHistory = orderedDigestsOf(archSi.getSigningCertificateHistory());
            final String archCurrent = archHistory.isEmpty()
                    ? currentSignerDigest(archSi)
                    : archHistory.get(archHistory.size() - 1);
            if (instCurrent == null || archCurrent == null) return false;
            if (instCurrent.equals(archCurrent)) return true;
            // Allow valid forward key rotation when the installed app's current key is in the archive lineage.
            return archHistory.contains(instCurrent);
        }
        final Set<String> installedDigests = extractCertDigests(installedInfo);
        final Set<String> archiveDigests = extractCertDigests(archiveInfo);
        return !installedDigests.isEmpty() && installedDigests.equals(archiveDigests);
    }

    private static String currentSignerDigest(SigningInfo si) {
        if (si == null) return null;
        final Signature[] history = si.getSigningCertificateHistory();
        if (history != null && history.length > 0) {
            return sha256Hex(history[history.length - 1]);
        }
        final Signature[] signers = si.getApkContentsSigners();
        if (signers != null && signers.length > 0) {
            return sha256Hex(signers[signers.length - 1]);
        }
        return null;
    }

    private static Set<String> digestsOf(Signature[] signers) {
        final Set<String> digests = new HashSet<>();
        if (signers == null) return digests;
        for (Signature sig : signers) {
            final String hex = sha256Hex(sig);
            if (hex != null) digests.add(hex);
        }
        return digests;
    }

    private static List<String> orderedDigestsOf(Signature[] signers) {
        final List<String> digests = new ArrayList<>();
        if (signers == null) return digests;
        for (Signature sig : signers) {
            final String hex = sha256Hex(sig);
            if (hex != null) digests.add(hex);
        }
        return digests;
    }

    private static long packageVersionCode(PackageInfo info) {
        if (info == null) return 0L;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return info.getLongVersionCode();
        }
        return legacyVersionCode(info);
    }

    @SuppressWarnings("deprecation")
    private static long legacyVersionCode(PackageInfo info) {
        return info.versionCode;
    }

    private static PackageInfo installedSignedPackageInfo(PackageManager pm, String packageName)
            throws PackageManager.NameNotFoundException {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES);
        }
        return getLegacySignedPackage(pm, packageName);
    }

    private static PackageInfo archivePackageInfo(PackageManager pm, String apkPath) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNING_CERTIFICATES);
        }
        return getLegacySignedArchive(pm, apkPath);
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getLegacySignedPackage(PackageManager pm, String packageName)
            throws PackageManager.NameNotFoundException {
        return pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES);
    }

    @SuppressWarnings("deprecation")
    private static PackageInfo getLegacySignedArchive(PackageManager pm, String apkPath) {
        return pm.getPackageArchiveInfo(apkPath, PackageManager.GET_SIGNATURES);
    }

    private static Set<String> extractCertDigests(PackageInfo info) {
        final Set<String> digests = new HashSet<>();
        if (info == null) return digests;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && info.signingInfo != null) {
            final SigningInfo si = info.signingInfo;
            final Signature[] signers = si.hasMultipleSigners()
                    ? si.getApkContentsSigners()
                    : si.getSigningCertificateHistory();
            if (signers != null) {
                for (Signature sig : signers) {
                    final String hex = sha256Hex(sig);
                    if (hex != null) digests.add(hex);
                }
            }
            if (!digests.isEmpty()) return digests;
        }
        final Signature[] legacy = legacySignatures(info);
        if (legacy != null) {
            for (Signature sig : legacy) {
                final String hex = sha256Hex(sig);
                if (hex != null) digests.add(hex);
            }
        }
        return digests;
    }

    @SuppressWarnings("deprecation")
    private static Signature[] legacySignatures(PackageInfo info) {
        return info.signatures;
    }

    private static String sha256Hex(Signature sig) {
        if (sig == null) return null;
        try {
            final byte[] digest = MessageDigest.getInstance("SHA-256").digest(sig.toByteArray());
            final StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // Formatting helpers
    // ------------------------------------------------------------------

    static String cleanReleaseNotes(String raw) {
        if (raw == null) return "";
        final String trimmed = raw.trim();
        if (trimmed.isEmpty()) return "";
        final String[] lines = trimmed.split("\\r?\\n");
        final StringBuilder out = new StringBuilder();
        for (String line : lines) {
            String l = line.trim();
            if (l.isEmpty()) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
                    out.append('\n');
                }
                continue;
            }
            while (l.startsWith("#")) l = l.substring(1).trim();
            if (l.startsWith("* ")) l = "\u2022 " + l.substring(2);
            else if (l.startsWith("- ")) l = "\u2022 " + l.substring(2);
            l = l.replace("**", "").replace("`", "");
            if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') {
                out.append('\n');
            }
            out.append(l);
            if (out.length() >= 800) break;
        }
        String res = out.toString().trim();
        if (res.length() > 800) {
            res = res.substring(0, 797).trim() + "\u2026";
        }
        return res;
    }

    static String shortIsoDate(String iso) {
        if (iso == null) return "";
        final String trimmed = iso.trim();
        final int t = trimmed.indexOf('T');
        return t > 0 ? trimmed.substring(0, t) : trimmed;
    }
}
