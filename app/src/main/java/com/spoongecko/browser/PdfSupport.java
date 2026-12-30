package com.spoongecko.browser;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.PorterDuff;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.print.PrintAttributes;
import android.print.PrintManager;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.mozilla.geckoview.GeckoPreferenceController;
import org.mozilla.geckoview.GeckoResult;
import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.GeckoViewPrintDocumentAdapter;
import org.mozilla.geckoview.WebResponse;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * [PDF] PDF viewing, printing (window.print() / PrintManager), saving, and opening in external PDF viewers.
 */
final class PdfSupport {

    interface TabInfoProvider {
        String getTitle();
        String getUrl();
        boolean isPrivate();
    }

    private static final String TAG = "SpoonGecko";
    private static final String PRIVATE_SUBDIR = "private";
    private static final int MAX_TITLE_NAME = 80;
    private static final int MAX_PDF_FILENAME_LEN = 120;
    private static final long STALE_PDF_AGE_MS = 60L * 60L * 1000L;
    private static final long PRIVATE_STALE_PDF_AGE_MS = 10L * 60L * 1000L;
    private static final long MAX_TEMP_PDF_BYTES = 200L * 1024L * 1024L;
    private static final AtomicInteger PDF_SEQ = new AtomicInteger(1);
    private static final ExecutorService PDF_IO = createExecutor();

    private static final class TrackedPdfDialog {
        final Dialog dialog;
        final boolean isPrivate;

        TrackedPdfDialog(Dialog dialog, boolean isPrivate) {
            this.dialog = dialog;
            this.isPrivate = isPrivate;
        }
    }

    private static final WeakHashMap<Activity, List<TrackedPdfDialog>> ACTIVE_DIALOGS =
            new WeakHashMap<>();

    private static void trackDialog(Activity activity, Dialog dialog, boolean isPrivate) {
        if (activity == null || dialog == null) return;
        synchronized (ACTIVE_DIALOGS) {
            List<TrackedPdfDialog> list = ACTIVE_DIALOGS.get(activity);
            if (list == null) {
                list = new ArrayList<>();
                ACTIVE_DIALOGS.put(activity, list);
            }
            list.add(new TrackedPdfDialog(dialog, isPrivate));
        }
    }

    private static void untrackDialog(Activity activity, Dialog dialog) {
        if (activity == null || dialog == null) return;
        synchronized (ACTIVE_DIALOGS) {
            final List<TrackedPdfDialog> list = ACTIVE_DIALOGS.get(activity);
            if (list == null) return;
            for (int i = list.size() - 1; i >= 0; i--) {
                if (list.get(i).dialog == dialog) {
                    list.remove(i);
                }
            }
            if (list.isEmpty()) {
                ACTIVE_DIALOGS.remove(activity);
            }
        }
    }

    static void dismissDialogs(Activity activity) {
        if (activity == null) return;
        final List<TrackedPdfDialog> toDismiss;
        synchronized (ACTIVE_DIALOGS) {
            final List<TrackedPdfDialog> list = ACTIVE_DIALOGS.remove(activity);
            if (list == null || list.isEmpty()) return;
            toDismiss = new ArrayList<>(list);
        }
        for (TrackedPdfDialog tracked : toDismiss) {
            try {
                if (tracked.dialog.isShowing()) tracked.dialog.dismiss();
            } catch (RuntimeException ignored) { }
        }
    }

    static void dismissPrivateDialogs(Activity activity) {
        if (activity == null) return;
        final List<TrackedPdfDialog> toDismiss = new ArrayList<>();
        synchronized (ACTIVE_DIALOGS) {
            final List<TrackedPdfDialog> list = ACTIVE_DIALOGS.get(activity);
            if (list == null || list.isEmpty()) return;
            for (int i = list.size() - 1; i >= 0; i--) {
                final TrackedPdfDialog tracked = list.get(i);
                if (tracked.isPrivate) {
                    toDismiss.add(tracked);
                    list.remove(i);
                }
            }
            if (list.isEmpty()) {
                ACTIVE_DIALOGS.remove(activity);
            }
        }
        for (TrackedPdfDialog tracked : toDismiss) {
            try {
                if (tracked.dialog.isShowing()) tracked.dialog.dismiss();
            } catch (RuntimeException ignored) { }
        }
    }

    static void clearPrivatePdfs(Context context) {
        if (context == null) return;
        final Context appCtx = context.getApplicationContext();
        try {
            PDF_IO.execute(() -> {
                final File privateDir = new File(UploadFileProvider.pdfsRoot(appCtx), PRIVATE_SUBDIR);
                deleteRecursive(privateDir);
            });
        } catch (RuntimeException ignored) {
            final File privateDir = new File(UploadFileProvider.pdfsRoot(appCtx), PRIVATE_SUBDIR);
            deleteRecursive(privateDir);
        }
    }

    private static ExecutorService createExecutor() {
        final ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 2, 20L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            final Thread t = new Thread(r, "spoongecko-pdf");
            t.setDaemon(true);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private PdfSupport() { }

    // ------------------------------------------------------------------
    // Built-in viewer setting
    // ------------------------------------------------------------------

    static final String PREF_PRINT_HEADER_LEFT = "print.print_headerleft";
    static final String PREF_PRINT_HEADER_CENTER = "print.print_headercenter";
    static final String PREF_PRINT_HEADER_RIGHT = "print.print_headerright";
    static final String PREF_PRINT_FOOTER_LEFT = "print.print_footerleft";
    static final String PREF_PRINT_FOOTER_CENTER = "print.print_footercenter";
    static final String PREF_PRINT_FOOTER_RIGHT = "print.print_footerright";

    static void enableViewer(Context context) {
        setViewerEnabled(BrowserSettings.isPdfViewerEnabled(context));
        applyHeadersFootersPref(BrowserSettings.isPdfHeadersFootersEnabled(context));
        if (context != null) {
            final Context appCtx = context.getApplicationContext();
            try {
                PDF_IO.execute(() -> cleanupStaleTempPdfs(appCtx));
            } catch (RuntimeException ignored) { }
        }
    }

    static void setViewerEnabled(boolean enabled) {
        try {
            GeckoPreferenceController.setGeckoPref(
                    "pdfjs.disabled", !enabled, GeckoPreferenceController.PREF_BRANCH_USER)
                    .exceptionally(e -> {
                        Log.w(TAG, "could not update the PDF viewer setting", e);
                        return null;
                    });
        } catch (RuntimeException e) {
            Log.w(TAG, "could not update the PDF viewer setting", e);
        }
    }

    /**
     * Exact Gecko print header/footer preference mapping for showing or hiding page metadata
     * (title, URL/IP, page counter, date/timestamp) in exported PDFs and print jobs.
     * Restore values match GeckoView 162's built-in greprefs.js defaults.
     */
    static Map<String, String> headersFootersPrefMap(boolean show) {
        final Map<String, String> prefs = new LinkedHashMap<>(6);
        prefs.put(PREF_PRINT_HEADER_LEFT, show ? "&T" : "");
        prefs.put(PREF_PRINT_HEADER_CENTER, "");
        prefs.put(PREF_PRINT_HEADER_RIGHT, show ? "&U" : "");
        prefs.put(PREF_PRINT_FOOTER_LEFT, show ? "&PT" : "");
        prefs.put(PREF_PRINT_FOOTER_CENTER, "");
        prefs.put(PREF_PRINT_FOOTER_RIGHT, show ? "&D" : "");
        return prefs;
    }

    static GeckoResult<Void> applyHeadersFootersPref(boolean show) {
        final GeckoResult<Void> done = new GeckoResult<>();
        try {
            final Map<String, String> map = headersFootersPrefMap(show);
            final List<GeckoPreferenceController.SetGeckoPreference<?>> batch =
                    new ArrayList<>(map.size());
            for (Map.Entry<String, String> entry : map.entrySet()) {
                batch.add(GeckoPreferenceController.SetGeckoPreference.setStringPref(
                        entry.getKey(),
                        entry.getValue(),
                        GeckoPreferenceController.PREF_BRANCH_USER));
            }
            GeckoPreferenceController.setGeckoPrefs(batch)
                    .accept(
                            ignored -> done.complete(null),
                            e -> {
                                Log.w(TAG, "could not update PDF header/footer settings", e);
                                done.complete(null);
                            });
        } catch (RuntimeException e) {
            Log.w(TAG, "could not update PDF header/footer settings", e);
            done.complete(null);
        }
        return done;
    }

    // ------------------------------------------------------------------
    // PrintDelegate for GeckoSession (window.print(), PDF.js print, session.printPageContent())
    // ------------------------------------------------------------------

    static GeckoSession.PrintDelegate createPrintDelegate(
            final Activity activity,
            final GeckoRuntime runtime,
            final TabInfoProvider infoProvider) {
        return new GeckoSession.PrintDelegate() {
            @Override
            public void onPrint(GeckoSession session) {
                if (session != null && session.isOpen()) {
                    try {
                        session.didPrintPageContent();
                    } catch (RuntimeException e) {
                        Log.w(TAG, "didPrintPageContent failed", e);
                    }
                }
            }

            @Override
            public void onPrint(InputStream stream) {
                onPrintWithStatus(stream);
            }

            @Override
            public GeckoResult<Boolean> onPrintWithStatus(InputStream stream) {
                final GeckoResult<Boolean> status = new GeckoResult<>();
                if (stream == null || activity == null || activity.isFinishing() || activity.isDestroyed()) {
                    closeQuietly(stream);
                    status.complete(Boolean.FALSE);
                    return status;
                }
                final String title = infoProvider != null ? infoProvider.getTitle() : null;
                final String url = infoProvider != null ? infoProvider.getUrl() : null;
                final boolean isPrivate = infoProvider != null && infoProvider.isPrivate();
                final String fileName = fileNameFor(title, url);
                handlePdfStream(activity, runtime, stream, fileName, url, isPrivate, status, null,
                        null, false);
                return status;
            }
        };
    }

    // ------------------------------------------------------------------
    // Menu & external PDF response entry points
    // ------------------------------------------------------------------

    static void printOrExportPage(final Activity activity, final GeckoRuntime runtime,
                                  final GeckoSession session, final String title,
                                  final String url, final boolean isPrivate) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || session == null) {
            return;
        }
        final String name = fileNameFor(title, url);
        final boolean showHeaders = BrowserSettings.isPdfHeadersFootersEnabled(activity);
        toast(activity, activity.getString(R.string.pdf_print_preparing));
        try {
            session.isPdfJs().accept(
                    isPdfJs -> startPagePdfExport(
                            activity, runtime, session, name, url, isPrivate,
                            showHeaders, !Boolean.TRUE.equals(isPdfJs)),
                    e -> startPagePdfExport(
                            activity, runtime, session, name, url, isPrivate,
                            showHeaders, true));
        } catch (RuntimeException e) {
            startPagePdfExport(activity, runtime, session, name, url, isPrivate, showHeaders, true);
        }
    }

    private static void startPagePdfExport(final Activity activity, final GeckoRuntime runtime,
                                           final GeckoSession session, final String fileName,
                                           final String url, final boolean isPrivate,
                                           final boolean showHeaders, final boolean canToggleHeaders) {
        applyHeadersFootersPref(showHeaders).accept(ignored -> activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed() || !session.isOpen()) {
                return;
            }
            try {
                final GeckoResult<InputStream> pdf = session.saveAsPdf();
                pdf.accept(stream -> {
                    if (stream == null) {
                        activity.runOnUiThread(() ->
                                toast(activity, activity.getString(R.string.pdf_print_failed)));
                        return;
                    }
                    handlePdfStream(activity, runtime, stream, fileName, url, isPrivate, null, null,
                            canToggleHeaders ? session : null, canToggleHeaders);
                }).exceptionally(e -> {
                    Log.w(TAG, "saveAsPdf failed", e);
                    activity.runOnUiThread(() ->
                            toast(activity, activity.getString(R.string.pdf_print_failed)));
                    return null;
                });
            } catch (RuntimeException e) {
                Log.w(TAG, "saveAsPdf could not start", e);
                toast(activity, activity.getString(R.string.pdf_print_failed));
            }
        }));
    }

    static boolean handleExternalPdfResponse(final Activity activity, final GeckoRuntime runtime,
                                             final WebResponse response, final String fallbackTitle,
                                             final boolean isPrivate, final Runnable onStreamConsumed) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()
                || response == null || response.body == null) {
            return false;
        }
        final String mime = header(response, "content-type");
        final String disposition = header(response, "content-disposition");
        final String headerName = DownloadNames.fromContentDisposition(disposition);
        String resolvedName;
        if (headerName != null && !headerName.trim().isEmpty()) {
            resolvedName = DownloadNames.sanitize(headerName);
        } else if (looksLikePdfUrl(response.uri)) {
            resolvedName = fileNameFor(fallbackTitle, response.uri);
        } else if (!TextUtils.isEmpty(fallbackTitle)) {
            resolvedName = fileNameFor(fallbackTitle, response.uri);
        } else {
            resolvedName = DownloadNames.fileName(response.uri, disposition, mime, null);
        }
        if (!resolvedName.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
            resolvedName = cleanName(resolvedName) + ".pdf";
        }
        final String fileName = resolvedName;
        toast(activity, activity.getString(R.string.pdf_print_preparing));
        handlePdfStream(activity, runtime, response.body, fileName, response.uri,
                isPrivate, null, onStreamConsumed, null, false);
        return true;
    }

    static void savePageAsPdf(final Activity activity, final GeckoRuntime runtime,
                              final GeckoSession session, final String title, final String url) {
        savePageAsPdf(activity, runtime, session, title, url, false);
    }

    static void savePageAsPdf(final Activity activity, final GeckoRuntime runtime,
                              final GeckoSession session, final String title, final String url,
                              final boolean isPrivate) {
        final String name = fileNameFor(title, url);
        final boolean showHeaders = BrowserSettings.isPdfHeadersFootersEnabled(activity);
        toast(activity, "Saving PDF\u2026");
        applyHeadersFootersPref(showHeaders).accept(ignored -> activity.runOnUiThread(() -> {
            if (activity.isFinishing() || activity.isDestroyed() || session == null || !session.isOpen()) {
                return;
            }
            try {
                final GeckoResult<?> pdf = session.saveAsPdf();
                pdf.accept(value -> activity.runOnUiThread(
                                () -> startDownload(activity, runtime, value, name, url, isPrivate)))
                        .exceptionally(e -> {
                            Log.w(TAG, "saving the page as PDF failed", e);
                            activity.runOnUiThread(() ->
                                    toast(activity, "Couldn't save the page as PDF"));
                            return null;
                        });
            } catch (RuntimeException e) {
                Log.w(TAG, "saving the page as PDF could not start", e);
                toast(activity, "Couldn't save the page as PDF");
            }
        }));
    }

    // ------------------------------------------------------------------
    // Spooling & interactive Print / Save / PDF Viewer dialog
    // ------------------------------------------------------------------

    private static void handlePdfStream(
            final Activity activity,
            final GeckoRuntime runtime,
            final InputStream stream,
            final String fileName,
            final String sourceUrl,
            final boolean isPrivate,
            final GeckoResult<Boolean> printStatus,
            final Runnable onStreamConsumed,
            final GeckoSession regenSession,
            final boolean canToggleHeaders) {
        final Context appCtx = activity.getApplicationContext();
        try {
            PDF_IO.execute(() -> {
                cleanupStaleTempPdfs(appCtx);
                File spooled = null;
                try {
                    spooled = spoolPdfToTempFile(appCtx, stream, fileName, isPrivate);
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "failed spooling PDF stream", e);
                } finally {
                    closeQuietly(stream);
                }
                final File finalFile = spooled;
                final boolean valid = finalFile != null && finalFile.isFile() && finalFile.length() > 0L;
                activity.runOnUiThread(() -> {
                    if (onStreamConsumed != null) {
                        try {
                            onStreamConsumed.run();
                        } catch (RuntimeException ignored) { }
                    }
                    if (!valid) {
                        deletePdfEntry(finalFile);
                        completeStatus(printStatus, new boolean[]{false}, false);
                        if (!activity.isFinishing() && !activity.isDestroyed()) {
                            toast(activity, activity.getString(R.string.pdf_print_failed));
                        }
                        return;
                    }
                    if (activity.isFinishing() || activity.isDestroyed()) {
                        deletePdfEntry(finalFile);
                        completeStatus(printStatus, new boolean[]{false}, false);
                        return;
                    }
                    showPdfActionsDialog(activity, runtime, finalFile, fileName, sourceUrl,
                            isPrivate, printStatus, regenSession, canToggleHeaders);
                });
            });
        } catch (RuntimeException e) {
            closeQuietly(stream);
            activity.runOnUiThread(() -> {
                if (onStreamConsumed != null) {
                    try {
                        onStreamConsumed.run();
                    } catch (RuntimeException ignored) { }
                }
                completeStatus(printStatus, new boolean[]{false}, false);
                if (!activity.isFinishing() && !activity.isDestroyed()) {
                    toast(activity, activity.getString(R.string.pdf_print_failed));
                }
            });
        }
    }

    private static void showPdfActionsDialog(
            final Activity activity,
            final GeckoRuntime runtime,
            final File pdfFile,
            final String fileName,
            final String sourceUrl,
            final boolean isPrivate,
            final GeckoResult<Boolean> printStatus,
            final GeckoSession regenSession,
            final boolean canToggleHeaders) {
        final boolean[] statusDone = {false};
        final boolean[] ownershipTransferred = {false};
        final boolean[] dismissed = {false};
        final boolean[] updating = {false};
        final boolean[] suppressToggle = {false};
        final File[] currentPdfFile = {pdfFile};

        Uri resolvedUri = null;
        try {
            resolvedUri = UploadFileProvider.uriForPdfFile(activity, pdfFile);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "could not build PDF content uri", e);
        }
        final Uri[] currentContentUri = {resolvedUri};
        final List<ResolveInfo> initialViewers = resolvedUri != null
                ? queryPdfViewers(activity, resolvedUri)
                : new ArrayList<>();
        final boolean[] hasViewerRef = {!initialViewers.isEmpty()};

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(
                activity, activity.getString(R.string.pdf_print_dialog_title)));

        final TextView subtitle = BrowserDialogs.glassMessage(activity, fileName);
        subtitle.setSingleLine(true);
        subtitle.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        final LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = BrowserDialogs.dp(activity, 4);
        content.addView(subtitle, slp);

        final Dialog dialog = BrowserDialogs.createGlassDialog(activity, content, true, 0.88f);

        final LinearLayout[] toggleRowRef = {null};
        final Switch[] toggleSwitchRef = {null};
        final LinearLayout printRow = buildActionRow(
                activity,
                R.drawable.ic_pdf,
                activity.getString(R.string.pdf_print_action_format),
                activity.getString(R.string.pdf_print_action_format_desc),
                null,
                false);
        final LinearLayout saveRow = buildActionRow(
                activity,
                R.drawable.ic_download,
                activity.getString(R.string.pdf_print_action_save),
                activity.getString(R.string.pdf_print_action_save_desc),
                null,
                false);
        final LinearLayout viewerRow = buildActionRow(
                activity,
                R.drawable.ic_open_in_app,
                activity.getString(R.string.pdf_print_action_viewer),
                hasViewerRef[0]
                        ? activity.getString(R.string.pdf_print_action_viewer_desc)
                        : activity.getString(R.string.pdf_print_no_viewer_warning),
                hasViewerRef[0] ? null : activity.getString(R.string.pdf_print_no_viewer_badge),
                !hasViewerRef[0]);

        final Runnable updateActionStates = () -> {
            final boolean busy = updating[0];
            printRow.setEnabled(!busy);
            saveRow.setEnabled(!busy);
            viewerRow.setEnabled(!busy);
            printRow.setAlpha(busy ? 0.45f : 1f);
            saveRow.setAlpha(busy ? 0.45f : 1f);
            viewerRow.setAlpha(busy ? 0.45f : (hasViewerRef[0] ? 1f : 0.65f));
            if (toggleRowRef[0] != null) {
                toggleRowRef[0].setEnabled(!busy);
                toggleRowRef[0].setAlpha(busy ? 0.6f : 1f);
            }
            if (toggleSwitchRef[0] != null) {
                toggleSwitchRef[0].setEnabled(!busy);
            }
            subtitle.setText(busy
                    ? activity.getString(R.string.pdf_print_updating)
                    : fileName);
        };

        if (canToggleHeaders && regenSession != null && regenSession.isOpen()) {
            final Switch toggleSwitch = new Switch(activity);
            toggleSwitch.setContentDescription(activity.getString(R.string.pdf_print_headers_footers));
            toggleSwitch.setChecked(BrowserSettings.isPdfHeadersFootersEnabled(activity));

            final LinearLayout toggleRow = buildToggleRow(
                    activity,
                    activity.getString(R.string.pdf_print_headers_footers),
                    activity.getString(R.string.pdf_print_headers_footers_desc),
                    toggleSwitch);

            toggleRowRef[0] = toggleRow;
            toggleSwitchRef[0] = toggleSwitch;

            toggleSwitch.setOnCheckedChangeListener((btn, isChecked) -> {
                if (suppressToggle[0]) return;
                if (updating[0] || dismissed[0] || ownershipTransferred[0]
                        || activity.isFinishing() || activity.isDestroyed() || !regenSession.isOpen()) {
                    suppressToggle[0] = true;
                    toggleSwitch.setChecked(!isChecked);
                    suppressToggle[0] = false;
                    return;
                }
                final boolean previousValue = !isChecked;
                updating[0] = true;
                updateActionStates.run();

                final Runnable revertOnFailure = () -> activity.runOnUiThread(() -> {
                    if (dismissed[0]) return;
                    BrowserSettings.setPdfHeadersFootersEnabled(activity, previousValue);
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    suppressToggle[0] = true;
                    toggleSwitch.setChecked(previousValue);
                    suppressToggle[0] = false;
                    updating[0] = false;
                    updateActionStates.run();
                    toast(activity, activity.getString(R.string.pdf_print_failed));
                });

                BrowserSettings.setPdfHeadersFootersEnabled(activity, isChecked)
                        .accept(ignored -> activity.runOnUiThread(() -> {
                            if (dismissed[0] || ownershipTransferred[0]
                                    || activity.isFinishing() || activity.isDestroyed()) {
                                updating[0] = false;
                                return;
                            }
                            if (!regenSession.isOpen()) {
                                revertOnFailure.run();
                                return;
                            }
                            try {
                                regenSession.saveAsPdf().accept(stream -> {
                                    if (stream == null) {
                                        revertOnFailure.run();
                                        return;
                                    }
                                    if (dismissed[0] || ownershipTransferred[0]
                                            || activity.isFinishing() || activity.isDestroyed()) {
                                        closeQuietly(stream);
                                        return;
                                    }
                                    final Context appCtx = activity.getApplicationContext();
                                    try {
                                        PDF_IO.execute(() -> {
                                            File regenerated = null;
                                            try {
                                                regenerated = spoolPdfToTempFile(
                                                        appCtx, stream, fileName, isPrivate);
                                            } catch (IOException | RuntimeException e) {
                                                Log.w(TAG, "failed spooling regenerated PDF", e);
                                            } finally {
                                                closeQuietly(stream);
                                            }
                                            final File newFile = regenerated;
                                            final boolean valid = newFile != null
                                                    && newFile.isFile() && newFile.length() > 0L;
                                            activity.runOnUiThread(() -> {
                                                if (dismissed[0] || ownershipTransferred[0]
                                                        || activity.isFinishing() || activity.isDestroyed()) {
                                                    deletePdfEntry(newFile);
                                                    updating[0] = false;
                                                    return;
                                                }
                                                if (!valid) {
                                                    deletePdfEntry(newFile);
                                                    revertOnFailure.run();
                                                    return;
                                                }
                                                final File oldFile = currentPdfFile[0];
                                                Uri newUri = null;
                                                try {
                                                    newUri = UploadFileProvider.uriForPdfFile(activity, newFile);
                                                } catch (IOException | RuntimeException e) {
                                                    Log.w(TAG, "could not build regenerated PDF uri", e);
                                                }
                                                currentPdfFile[0] = newFile;
                                                currentContentUri[0] = newUri;
                                                hasViewerRef[0] = newUri != null
                                                        && !queryPdfViewers(activity, newUri).isEmpty();
                                                deletePdfEntry(oldFile);
                                                updating[0] = false;
                                                updateActionStates.run();
                                            });
                                        });
                                    } catch (RuntimeException e) {
                                        Log.w(TAG, "could not schedule regenerated PDF spool", e);
                                        closeQuietly(stream);
                                        revertOnFailure.run();
                                    }
                                }).exceptionally(e -> {
                                    Log.w(TAG, "regenerating PDF failed", e);
                                    revertOnFailure.run();
                                    return null;
                                });
                            } catch (RuntimeException e) {
                                Log.w(TAG, "regenerating PDF could not start", e);
                                revertOnFailure.run();
                            }
                        }));
            });

            addTopSpaced(activity, content, toggleRow, 12);
        }

        // 1. Print / PDF formatting menu (Android PrintManager + GeckoViewPrintDocumentAdapter)
        printRow.setOnClickListener(v -> {
            if (updating[0]) return;
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            if (launchSystemPrint(activity, currentPdfFile[0], fileName)) {
                ownershipTransferred[0] = true;
                completeStatus(printStatus, statusDone, true);
                dialog.dismiss();
            }
        });
        addTopSpaced(activity, content, printRow, canToggleHeaders && regenSession != null ? 8 : 12);

        // 2. Save as PDF (DownloadEngine -> Downloads folder)
        saveRow.setOnClickListener(v -> {
            if (updating[0]) return;
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            if (saveTempPdfAsDownload(activity, runtime, currentPdfFile[0], fileName, sourceUrl, isPrivate)) {
                ownershipTransferred[0] = true;
                completeStatus(printStatus, statusDone, true);
                dialog.dismiss();
            }
        });
        addTopSpaced(activity, content, saveRow, 8);

        // 3. Open in installed PDF viewer (warns if none installed)
        viewerRow.setOnClickListener(v -> {
            if (updating[0]) return;
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            if (!hasViewerRef[0] || currentContentUri[0] == null) {
                toast(activity, activity.getString(R.string.pdf_print_no_viewer_warning));
                return;
            }
            if (openInPdfViewer(activity, currentContentUri[0])) {
                ownershipTransferred[0] = true;
                completeStatus(printStatus, statusDone, true);
                dialog.dismiss();
            } else {
                toast(activity, activity.getString(R.string.pdf_print_open_failed));
            }
        });
        addTopSpaced(activity, content, viewerRow, 8);

        final TextView cancelBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_cancel), BrowserDialogs.BTN_NEUTRAL);
        cancelBtn.setOnClickListener(v -> dialog.dismiss());
        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, BrowserDialogs.dp(activity, 48));
        clp.topMargin = BrowserDialogs.dp(activity, 14);
        content.addView(cancelBtn, clp);

        dialog.setOnDismissListener(d -> {
            dismissed[0] = true;
            untrackDialog(activity, dialog);
            completeStatus(printStatus, statusDone, false);
            if (!ownershipTransferred[0]) {
                // Delayed cleanup only if PrintManager did not just receive a stream; GeckoViewPrintDocumentAdapter
                // copies immediately on construction/start so safe to delete if unused, or clean up later if kept.
                deletePdfEntryLater(currentPdfFile[0]);
            }
        });
        trackDialog(activity, dialog, isPrivate);
        dialog.show();
    }

    private static boolean launchSystemPrint(Activity activity, File pdfFile, String fileName) {
        final PrintManager pm = (PrintManager) activity.getSystemService(Context.PRINT_SERVICE);
        if (pm == null) {
            toast(activity, activity.getString(R.string.pdf_print_no_service));
            return false;
        }
        try {
            final String jobName = !TextUtils.isEmpty(fileName)
                    ? fileName
                    : activity.getString(R.string.pdf_print_default_job);
            final GeckoViewPrintDocumentAdapter adapter =
                    new GeckoViewPrintDocumentAdapter(pdfFile);
            pm.print(jobName, adapter, new PrintAttributes.Builder().build());
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "system PrintManager failed", e);
            toast(activity, activity.getString(R.string.pdf_print_no_service));
            return false;
        }
    }

    private static boolean saveTempPdfAsDownload(
            Activity activity,
            GeckoRuntime runtime,
            File pdfFile,
            String fileName,
            String sourceUrl,
            boolean isPrivate) {
        try {
            final String targetUrl = !TextUtils.isEmpty(sourceUrl) ? sourceUrl : "about:blank";
            final FileInputStream fis = new FileInputStream(pdfFile);
            final DownloadRequest req = new DownloadRequest(
                    targetUrl,
                    null,
                    "application/pdf",
                    contentDisposition(fileName),
                    pdfFile.length(),
                    fis,
                    () -> deletePdfEntry(pdfFile),
                    isPrivate);
            DownloadEngine.get(activity).enqueue(runtime, req);
            return true;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "could not save PDF to downloads", e);
            toast(activity, "Couldn't save the page as PDF");
            return false;
        }
    }

    private static boolean openInPdfViewer(Activity activity, Uri pdfUri) {
        try {
            final Intent view = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(pdfUri, "application/pdf")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            view.setClipData(ClipData.newRawUri("", pdfUri));
            final List<ResolveInfo> viewers = queryPdfViewers(activity, pdfUri);
            if (viewers.isEmpty()) {
                toast(activity, activity.getString(R.string.pdf_print_no_viewer_warning));
                return false;
            }
            if (viewers.size() == 1) {
                final ActivityInfo ai = viewers.get(0).activityInfo;
                view.setClassName(ai.packageName, ai.name);
                activity.startActivity(view);
                return true;
            }
            final Intent chooser = Intent.createChooser(
                    view, activity.getString(R.string.pdf_print_viewer_title));
            if (chooser == null) return false;
            chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            chooser.setClipData(ClipData.newRawUri("", pdfUri));
            activity.startActivity(chooser);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "opening PDF viewer failed", e);
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static List<ResolveInfo> queryPdfViewers(Context context, Uri pdfUri) {
        final List<ResolveInfo> out = new ArrayList<>();
        if (context == null || pdfUri == null) return out;
        final PackageManager pm = context.getPackageManager();
        if (pm == null) return out;
        final Intent probe = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(pdfUri, "application/pdf")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        final List<ResolveInfo> resolved;
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                resolved = pm.queryIntentActivities(
                        probe, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL));
            } else {
                resolved = pm.queryIntentActivities(probe, PackageManager.MATCH_ALL);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "queryPdfViewers failed", e);
            return out;
        }
        final String selfPkg = context.getPackageName();
        for (ResolveInfo ri : resolved) {
            if (ri == null || ri.activityInfo == null) continue;
            final ActivityInfo ai = ri.activityInfo;
            if (!ai.exported || ai.packageName == null || ai.name == null) continue;
            if (selfPkg != null && selfPkg.equalsIgnoreCase(ai.packageName)) continue;
            if ("android".equals(ai.packageName) && ai.name.contains("ResolverActivity")) continue;
            out.add(ri);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // UI row & stream helpers
    // ------------------------------------------------------------------

    private static LinearLayout buildToggleRow(
            Activity activity,
            String title,
            String subtitle,
            Switch toggleSwitch) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(BrowserDialogs.dp(activity, 52));
        row.setPadding(
                BrowserDialogs.dp(activity, 12),
                BrowserDialogs.dp(activity, 10),
                BrowserDialogs.dp(activity, 12),
                BrowserDialogs.dp(activity, 10));
        row.setBackgroundResource(R.drawable.bg_chip);
        row.setClickable(true);
        row.setFocusable(true);
        row.setOnClickListener(v -> {
            if (toggleSwitch.isEnabled()) {
                v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                toggleSwitch.toggle();
            }
        });

        final LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);

        final TextView titleView = new TextView(activity);
        titleView.setText(title);
        titleView.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        titleView.setTextColor(0xF5FFFFFF);
        titleView.setTextSize(14f);
        col.addView(titleView);

        if (!TextUtils.isEmpty(subtitle)) {
            final TextView subView = new TextView(activity);
            subView.setText(subtitle);
            subView.setTypeface(BrowserDialogs.interTypeface(activity));
            subView.setTextColor(0x8CFFFFFF);
            subView.setTextSize(12f);
            col.addView(subView);
        }

        final LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        clp.setMarginEnd(BrowserDialogs.dp(activity, 12));
        row.addView(col, clp);

        row.addView(toggleSwitch, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return row;
    }

    private static LinearLayout buildActionRow(
            Activity activity,
            int iconRes,
            String title,
            String subtitle,
            String badgeText,
            boolean muted) {
        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(BrowserDialogs.dp(activity, 52));
        row.setPadding(
                BrowserDialogs.dp(activity, 12),
                BrowserDialogs.dp(activity, 10),
                BrowserDialogs.dp(activity, 12),
                BrowserDialogs.dp(activity, 10));
        row.setBackgroundResource(R.drawable.bg_chip);
        row.setClickable(true);
        row.setFocusable(true);
        row.setAlpha(muted ? 0.65f : 1f);

        final ImageView iv = new ImageView(activity);
        iv.setImageResource(iconRes);
        iv.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        iv.setColorFilter(muted ? 0x99FFFFFF : 0xD9FFFFFF, PorterDuff.Mode.SRC_IN);
        final LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                BrowserDialogs.dp(activity, 22), BrowserDialogs.dp(activity, 22));
        ilp.setMarginEnd(BrowserDialogs.dp(activity, 12));
        row.addView(iv, ilp);

        final LinearLayout col = new LinearLayout(activity);
        col.setOrientation(LinearLayout.VERTICAL);

        final TextView titleView = new TextView(activity);
        titleView.setText(title);
        titleView.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
        titleView.setTextColor(0xF5FFFFFF);
        titleView.setTextSize(14f);
        col.addView(titleView);

        if (!TextUtils.isEmpty(subtitle)) {
            final TextView subView = new TextView(activity);
            subView.setText(subtitle);
            subView.setTypeface(BrowserDialogs.interTypeface(activity));
            subView.setTextColor(muted ? 0xFFFFB4AB : 0x8CFFFFFF);
            subView.setTextSize(12f);
            col.addView(subView);
        }

        row.addView(col, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (!TextUtils.isEmpty(badgeText)) {
            final TextView badge = new TextView(activity);
            badge.setText(badgeText);
            badge.setTypeface(BrowserDialogs.interTypeface(activity), Typeface.BOLD);
            badge.setTextSize(10f);
            badge.setTextColor(0xFFFFB4AB);
            badge.setBackgroundResource(R.drawable.bg_glass_button_red);
            badge.setPadding(
                    BrowserDialogs.dp(activity, 8),
                    BrowserDialogs.dp(activity, 2),
                    BrowserDialogs.dp(activity, 8),
                    BrowserDialogs.dp(activity, 2));
            final LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.setMarginStart(BrowserDialogs.dp(activity, 8));
            row.addView(badge, blp);
        }

        return row;
    }

    private static void addTopSpaced(Activity activity, LinearLayout parent, View child, int topDp) {
        final LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = BrowserDialogs.dp(activity, topDp);
        parent.addView(child, lp);
    }

    private static void completeStatus(GeckoResult<Boolean> status, boolean[] done, boolean ok) {
        if (status == null || done[0]) return;
        done[0] = true;
        status.complete(ok);
    }

    private static File spoolPdfToTempFile(Context context, InputStream in, String fileName,
                                           boolean isPrivate) throws IOException {
        final File baseRoot = UploadFileProvider.pdfsRoot(context);
        final File root = isPrivate ? new File(baseRoot, PRIVATE_SUBDIR) : baseRoot;
        if (!root.exists() && !root.mkdirs() && !root.isDirectory()) {
            throw new IOException("Could not create pdf cache dir");
        }
        final File folder = new File(root,
                "p-" + System.currentTimeMillis() + "-" + PDF_SEQ.getAndIncrement());
        if (!folder.mkdirs() && !folder.isDirectory()) {
            throw new IOException("Could not create pdf entry dir");
        }
        final String rawSafeName = (!TextUtils.isEmpty(fileName)
                && fileName.toLowerCase(Locale.ROOT).endsWith(".pdf"))
                ? cleanName(fileName) : "document.pdf";
        final String safeName = truncateFileName(rawSafeName, MAX_PDF_FILENAME_LEN);
        final File outFile = new File(folder, safeName);
        final byte[] buf = new byte[16 * 1024];
        long totalBytes = 0L;
        try (FileOutputStream out = new FileOutputStream(outFile)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    totalBytes += n;
                    if (totalBytes > MAX_TEMP_PDF_BYTES) {
                        out.close();
                        deleteRecursive(folder);
                        throw new IOException("PDF exceeds temporary cache limit");
                    }
                    out.write(buf, 0, n);
                }
            }
            out.flush();
        } catch (IOException | RuntimeException e) {
            deleteRecursive(folder);
            throw e;
        }
        return outFile;
    }

    static String truncateFileName(String name, int maxLen) {
        if (name == null || name.isEmpty()) return "document.pdf";
        if (maxLen <= 0) return "";
        if (name.length() <= maxLen) return name;
        final boolean hasPdfExt = name.toLowerCase(Locale.ROOT).endsWith(".pdf");
        if (hasPdfExt && maxLen > 4) {
            final int maxBase = maxLen - 4;
            final String ext = name.substring(name.length() - 4);
            String base = name.substring(0, name.length() - 4);
            int end = Math.min(base.length(), maxBase);
            if (end > 0 && Character.isHighSurrogate(base.charAt(end - 1))) {
                end--;
            }
            base = base.substring(0, end).trim();
            while (base.endsWith(".")) {
                base = base.substring(0, base.length() - 1).trim();
            }
            if (base.isEmpty()) base = "document";
            if (base.length() > maxBase) base = base.substring(0, maxBase);
            return base + ext;
        }
        int end = maxLen;
        if (end > 0 && Character.isHighSurrogate(name.charAt(end - 1))) {
            end--;
        }
        return name.substring(0, end);
    }

    private static void cleanupStaleTempPdfs(Context context) {
        final File root = UploadFileProvider.pdfsRoot(context);
        if (!root.isDirectory()) return;
        final long now = System.currentTimeMillis();
        final long cutoff = now - STALE_PDF_AGE_MS;
        final File[] children = root.listFiles();
        if (children != null) {
            for (File child : children) {
                if (child == null) continue;
                if (PRIVATE_SUBDIR.equals(child.getName())) continue;
                if (child.lastModified() < cutoff) {
                    deleteRecursive(child);
                }
            }
        }
        final File privateDir = new File(root, PRIVATE_SUBDIR);
        if (privateDir.isDirectory()) {
            final long privateCutoff = now - PRIVATE_STALE_PDF_AGE_MS;
            final File[] privateChildren = privateDir.listFiles();
            if (privateChildren != null) {
                for (File child : privateChildren) {
                    if (child != null && child.lastModified() < privateCutoff) {
                        deleteRecursive(child);
                    }
                }
            }
        }
    }

    private static void deletePdfEntryLater(File pdfFile) {
        if (pdfFile == null) return;
        try {
            PDF_IO.execute(() -> {
                try {
                    Thread.sleep(2000L);
                } catch (InterruptedException ignored) { }
                deletePdfEntry(pdfFile);
            });
        } catch (RuntimeException ignored) { }
    }

    private static void deletePdfEntry(File pdfFile) {
        if (pdfFile == null) return;
        final File parent = pdfFile.getParentFile();
        deleteRecursive(pdfFile);
        if (parent != null && parent.getName().startsWith("p-")) {
            final File[] rem = parent.listFiles();
            if (rem == null || rem.length == 0) {
                //noinspection ResultOfMethodCallIgnored
                parent.delete();
            }
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            final File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) return;
        try {
            stream.close();
        } catch (IOException ignored) { }
    }

    // ------------------------------------------------------------------
    // Pure URL / filename / response inspection helpers
    // ------------------------------------------------------------------

    static boolean isPdfResponse(String uri, String mime, String disposition) {
        if (mime != null) {
            final String cleanMime = mime.split(";")[0].trim().toLowerCase(Locale.ROOT);
            if ("application/pdf".equals(cleanMime) || "application/x-pdf".equals(cleanMime)) {
                return true;
            }
        }
        if (looksLikePdfUrl(uri)) return true;
        final String guessed = DownloadNames.fileName(uri, disposition, mime, null);
        return guessed != null && guessed.toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    static boolean isAttachmentDisposition(String disposition) {
        if (disposition == null) return false;
        final String trimmed = disposition.trim().toLowerCase(Locale.ROOT);
        return trimmed.startsWith("attachment") || trimmed.contains("attachment;");
    }

    private static String header(WebResponse response, String lowerCaseName) {
        if (response == null || response.headers == null) return null;
        for (java.util.Map.Entry<String, String> e : response.headers.entrySet()) {
            if (e.getKey() != null
                    && e.getKey().toLowerCase(Locale.ROOT).equals(lowerCaseName)) {
                return e.getValue();
            }
        }
        return null;
    }

    /** http(s) address whose last path segment ends in ".pdf" (query and fragment ignored). */
    static boolean looksLikePdfUrl(String url) {
        final String seg = lastPathSegment(url);
        return seg != null && seg.toLowerCase(Locale.ROOT).endsWith(".pdf") && seg.length() > 4;
    }

    static String fileNameFor(String title, String url) {
        final String fromUrl = lastPathSegment(url);
        if (fromUrl != null && looksLikePdfUrl(url)) return cleanName(fromUrl);
        String base = title == null ? "" : title.trim();
        if (base.isEmpty()) base = SuggestionRanker.hostOf(url);
        if (base.isEmpty()) base = "page";
        base = cleanName(base);
        if (base.toLowerCase(Locale.ROOT).endsWith(".pdf")) return base;
        if (base.length() > MAX_TITLE_NAME) base = base.substring(0, MAX_TITLE_NAME).trim();
        return base + ".pdf";
    }

    static String contentDisposition(String fileName) {
        final byte[] bytes = fileName.getBytes(StandardCharsets.UTF_8);
        final StringBuilder b = new StringBuilder("attachment; filename*=UTF-8''");
        for (byte x : bytes) {
            final int c = x & 0xff;
            final boolean plain = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '-' || c == '_' || c == '~';
            if (plain) b.append((char) c);
            else b.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                    .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
        }
        return b.toString();
    }

    private static String cleanName(String raw) {
        final StringBuilder b = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            final char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7f || "\\/:*?\"<>|".indexOf(c) >= 0) b.append('_');
            else b.append(c);
        }
        String s = b.toString().replaceAll("\\s+", " ").trim();
        int start = 0;
        while (start < s.length() && s.charAt(start) == '.') start++;
        s = s.substring(start).trim();
        return s.isEmpty() ? "page" : s;
    }

    private static String lastPathSegment(String url) {
        if (url == null) return null;
        final String lower = url.toLowerCase(Locale.ROOT);
        if (!(lower.startsWith("http://") || lower.startsWith("https://"))) return null;
        int cut = url.length();
        final int q = url.indexOf('?');
        final int h = url.indexOf('#');
        if (q >= 0) cut = Math.min(cut, q);
        if (h >= 0) cut = Math.min(cut, h);
        final String base = url.substring(0, cut);
        final int slash = base.indexOf('/', base.indexOf("://") + 3);
        if (slash < 0) return null;
        String seg = base.substring(base.lastIndexOf('/') + 1);
        final int semi = seg.indexOf(';');
        if (semi >= 0) seg = seg.substring(0, semi);
        if (seg.isEmpty()) return null;
        return new String(percentDecode(seg), StandardCharsets.UTF_8);
    }

    private static byte[] percentDecode(String s) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        int i = 0;
        while (i < s.length()) {
            final char c = s.charAt(i);
            if (c == '%' && i + 2 < s.length()
                    && Character.digit(s.charAt(i + 1), 16) >= 0
                    && Character.digit(s.charAt(i + 2), 16) >= 0) {
                out.write((Character.digit(s.charAt(i + 1), 16) << 4)
                        | Character.digit(s.charAt(i + 2), 16));
                i += 3;
            } else {
                final int cp = s.codePointAt(i);
                final byte[] enc = new String(Character.toChars(cp)).getBytes(StandardCharsets.UTF_8);
                out.write(enc, 0, enc.length);
                i += Character.charCount(cp);
            }
        }
        return out.toByteArray();
    }

    private static void startDownload(Activity activity, GeckoRuntime runtime, Object value,
                                      String name, String url, boolean isPrivate) {
        try {
            final DownloadRequest request;
            if (value instanceof InputStream) {
                request = new DownloadRequest(url, null, "application/pdf",
                        contentDisposition(name), -1, (InputStream) value, null, isPrivate);
            } else if (value instanceof WebResponse) {
                request = DownloadEngine.requestFromResponse((WebResponse) value, null, isPrivate);
            } else {
                toast(activity, "Couldn't save the page as PDF");
                return;
            }
            DownloadEngine.get(activity).enqueue(runtime, request);
        } catch (RuntimeException e) {
            Log.w(TAG, "the PDF could not be handed to the downloader", e);
            toast(activity, "Couldn't save the page as PDF");
        }
    }

    private static void toast(Activity activity, String message) {
        if (activity == null) return;
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }
}
