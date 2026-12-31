package com.spoongecko.browser;

import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;
import org.mozilla.geckoview.WebExtension;
import org.mozilla.geckoview.WebExtensionController;

import java.util.Map;

/**
 * Backup JSON serialization, portable HTTPS install-URL persistence, and
 * sequential restore-from-backup logic extracted from {@link ExtensionManager}.
 */
final class ExtensionBackup {

    private static final String TAG = "SpoonGecko";
    private static final String KEY_INSTALL_URLS = "ext_install_urls";

    private final ExtensionManager manager;

    ExtensionBackup(ExtensionManager manager) {
        this.manager = manager;
    }

    /** Serialises the installed set (id, name, version, url, enabled) to JSON. */
    String buildBackupJson(Map<String, WebExtension> installed) {
        try {
            final JSONObject urlMap = readInstallUrlMap();
            final JSONArray arr = new JSONArray();
            for (WebExtension ext : installed.values()) {
                if (ext.isBuiltIn) continue;
                final JSONObject o = new JSONObject();
                o.put("id", ext.id);
                o.put("name", ExtensionManager.displayName(ext));
                o.put("version", ext.metaData != null && ext.metaData.version != null
                        ? ext.metaData.version : "");
                o.put("enabled", ext.metaData == null || ext.metaData.enabled);
                final String url = getInstallUrl(ext, urlMap);
                o.put("url", url != null ? url : "");
                arr.put(o);
            }
            final JSONObject root = new JSONObject();
            root.put("app", "SpoonGecko");
            root.put("format", 1);
            root.put("created", System.currentTimeMillis());
            root.put("extensions", arr);
            return root.toString(2);
        } catch (Exception e) {
            Log.w(TAG, "buildBackup failed", e);
            return null;
        }
    }

    private JSONObject readInstallUrlMap() {
        final SharedPreferences sp = manager.prefsOrNull();
        if (sp == null) return null;
        try {
            return new JSONObject(sp.getString(KEY_INSTALL_URLS, "{}"));
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Where to re-download this extension from (recorded URL first, then AMO). */
    String getInstallUrl(WebExtension ext) {
        return getInstallUrl(ext, readInstallUrlMap());
    }

    private static String getInstallUrl(WebExtension ext, JSONObject map) {
        if (ext == null) return null;
        if (map != null && ext.id != null) {
            final String recorded = ExtensionManager.normalizeHttpsInstallUrl(map.optString(ext.id, ""));
            if (recorded != null) return recorded;
        }
        if (ext.metaData != null) {
            return ExtensionManager.normalizeHttpsInstallUrl(ext.metaData.downloadUrl);
        }
        return null;
    }

    void recordInstallUrl(String id, String url) {
        final String safeUrl = ExtensionManager.normalizeHttpsInstallUrl(url);
        if (id == null || safeUrl == null) return;  // file:// and non-HTTPS URLs are not portable
        final SharedPreferences sp = manager.prefsOrNull();
        if (sp == null) return;
        try {
            final JSONObject map = new JSONObject(sp.getString(KEY_INSTALL_URLS, "{}"));
            map.put(id, safeUrl);
            sp.edit().putString(KEY_INSTALL_URLS, map.toString()).apply();
        } catch (Exception e) {
            Log.w(TAG, "recordInstallUrl failed", e);
        }
    }

    void removeInstallUrl(String id) {
        if (id == null) return;
        final SharedPreferences sp = manager.prefsOrNull();
        if (sp == null) return;
        try {
            final String raw = sp.getString(KEY_INSTALL_URLS, null);
            if (raw == null || raw.isEmpty()) return;
            final JSONObject map = new JSONObject(raw);
            if (map.has(id)) {
                map.remove(id);
                sp.edit().putString(KEY_INSTALL_URLS, map.toString()).apply();
            }
        } catch (Exception e) {
            Log.w(TAG, "removeInstallUrl failed", e);
        }
    }

    /** Reinstalls the extensions from a backup, restoring the enabled state. */
    void restoreFromBackup(final Map<String, WebExtension> installed,
                           final JSONArray entries,
                           final ExtensionManager.RestoreSummaryCallback callback) {
        if (entries == null) {
            if (callback != null) callback.onRestoreFinished(0, 0, "");
            return;
        }
        final WebExtensionController c = manager.getController();
        if (c == null) {
            if (callback != null) callback.onRestoreFinished(0, 0, "Extensions not initialised");
            return;
        }
        c.list().accept(extensions -> {
            if (extensions != null) {
                installed.clear();
                for (WebExtension ext : extensions) {
                    if (ext == null) continue;
                    if (ExtensionManager.DROP_HELPER_ID.equals(ext.id)) {
                        manager.setDropHelperExtension(ext);
                        continue;
                    }
                    installed.put(ext.id, ext);
                    if (!ext.isBuiltIn) {
                        manager.attachDelegates(ext);
                    }
                }
                manager.pruneRemovedExtensionActions();
            }
            restoreNext(installed, entries, 0, 0, 0, "", callback);
        }, error -> {
            Log.w(TAG, "listing extensions before restore failed", error);
            restoreNext(installed, entries, 0, 0, 0, "", callback);
        });
    }

    private void restoreNext(final Map<String, WebExtension> installed,
                             final JSONArray entries,
                             final int index,
                             final int restored,
                             final int failed,
                             final String failures,
                             final ExtensionManager.RestoreSummaryCallback callback) {
        if (index >= entries.length()) {
            manager.refresh();
            if (callback != null) callback.onRestoreFinished(restored, failed, failures.trim());
            return;
        }
        final WebExtensionController c = manager.getController();
        if (c == null) {
            if (callback != null) {
                callback.onRestoreFinished(restored, failed + (entries.length() - index),
                        (failures + "Extensions not initialised").trim());
            }
            return;
        }
        final JSONObject o = entries.optJSONObject(index);
        if (o == null) {
            restoreNext(installed, entries, index + 1, restored, failed, failures, callback);
            return;
        }
        final String id = o.optString("id", "");
        final String url = ExtensionManager.normalizeHttpsInstallUrl(o.optString("url", ""));
        final boolean wantEnabled = o.optBoolean("enabled", true);
        final String name = o.optString("name", id);

        final WebExtension existing = !id.isEmpty() ? installed.get(id) : null;
        if (existing != null) {
            final boolean isEnabled = existing.metaData == null || existing.metaData.enabled;
            if (isEnabled != wantEnabled) {
                manager.setExtensionEnabled(existing, wantEnabled, updated ->
                        restoreNext(installed, entries, index + 1, restored + 1, failed, failures, callback));
            } else {
                restoreNext(installed, entries, index + 1, restored + 1, failed, failures, callback);
            }
            return;
        }
        if (url == null) {
            restoreNext(installed, entries, index + 1, restored, failed + 1,
                    failures + name + ": invalid or insecure download URL\n", callback);
            return;
        }
        c.install(url, WebExtensionController.INSTALLATION_METHOD_MANAGER)
                .accept(ext -> {
                    if (ext != null) {
                        recordInstallUrl(ext.id, url);
                        manager.attachDelegates(ext);
                        installed.put(ext.id, ext);
                        if (!wantEnabled) {
                            manager.setExtensionEnabled(ext, false, updated ->
                                    restoreNext(installed, entries, index + 1, restored + 1, failed, failures, callback));
                            return;
                        }
                        restoreNext(installed, entries, index + 1, restored + 1, failed, failures, callback);
                    } else {
                        restoreNext(installed, entries, index + 1, restored, failed + 1,
                                failures + name + ": install returned no extension\n", callback);
                    }
                }, error -> restoreNext(installed, entries, index + 1, restored, failed + 1,
                        failures + name + ": " + ExtensionManager.installErrorText(error) + "\n", callback));
    }
}
