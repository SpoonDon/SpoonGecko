package com.spoongecko.browser;

import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * [C5] Startup-crash diagnosis without a PC.
 */
public class App extends Application {

    private static final String CRASH_FILE = "last_crash.txt";

    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler system =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            try {
                writeCrash(App.this, thread, throwable);
            } catch (Throwable ignored) {
            }
            if (system != null) {
                system.uncaughtException(thread, throwable);
            }
        });
        IncognitoLockController.register(this);
        AppUpdateManager.ensureScheduled(this);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            FaviconStore.get(this).trimMemory();
        }
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            TabPersistence.trimMemory();
        }
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        FaviconStore.get(this).trimMemory();
        TabPersistence.trimMemory();
    }

    private static final int MAX_CRASH_REPORT_BYTES = 128 * 1024;

    private static void writeCrash(Context c, Thread thread, Throwable throwable) {
        StringWriter sw = new StringWriter();
        throwable.printStackTrace(new PrintWriter(sw));
        String trace = sw.toString();
        if (trace.length() > MAX_CRASH_REPORT_BYTES) {
            trace = trace.substring(0, MAX_CRASH_REPORT_BYTES) + "\n... [truncated]\n";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("SpoonGecko crash report\n");
        sb.append("time:   ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
                Locale.US).format(new Date())).append('\n');
        sb.append("thread: ").append(thread.getName()).append('\n');
        sb.append("device: ").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append(" (Android ").append(Build.VERSION.RELEASE)
                .append(", API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("abis:   ").append(Build.SUPPORTED_ABIS == null ? "?"
                : String.join(",", Build.SUPPORTED_ABIS)).append('\n');
        sb.append("\n----- stack trace -----\n").append(trace);
        File f = new File(c.getFilesDir(), CRASH_FILE);
        try (OutputStreamWriter w = new OutputStreamWriter(
                new FileOutputStream(f, false), StandardCharsets.UTF_8)) {
            w.write(sb.toString());
        } catch (Exception e) {
        }
    }

    /** Reads and deletes the pending crash report; null when there is none. */
    public static String takeCrashReport(Context c) {
        try {
            File f = new File(c.getFilesDir(), CRASH_FILE);
            if (!f.exists()) return null;
            final int capacity = (int) Math.min(Math.max(f.length(), 0L), MAX_CRASH_REPORT_BYTES);
            byte[] buf = new byte[capacity];
            int read = 0;
            try (FileInputStream in = new FileInputStream(f)) {
                int n;
                while (read < buf.length
                        && (n = in.read(buf, read, buf.length - read)) > 0) {
                    read += n;
                }
            }
            if (!f.delete()) f.deleteOnExit();
            return read == 0 ? null : new String(buf, 0, read, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    /** Shows the previous crash (if any) with Copy / Share buttons. */
    public static void showLastCrashIfAny(final Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final String report = takeCrashReport(activity);
        if (report == null) return;

        final LinearLayout content = BrowserDialogs.glassContent(activity);
        content.addView(BrowserDialogs.glassTitle(activity,
                activity.getString(R.string.crash_dialog_title)));

        TextView text = new TextView(activity);
        text.setText(report);
        text.setTextIsSelectable(true);
        text.setTypeface(android.graphics.Typeface.MONOSPACE);
        text.setTextColor(0xD9FFFFFF);
        text.setTextSize(10.5f);
        int pad = dp(activity, 12);
        text.setPadding(pad, pad, pad, pad);

        ScrollView scroll = new ScrollView(activity);
        scroll.setBackgroundResource(R.drawable.bg_glass_input);
        DialogFit.clipRoundedScroll(scroll, 12);
        scroll.addView(text, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        final LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 240));
        slp.topMargin = dp(activity, 10);
        content.addView(scroll, slp);

        final TextView shareBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_share), BrowserDialogs.BTN_PRIMARY);
        final TextView copyBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_copy), BrowserDialogs.BTN_NEUTRAL);
        final TextView dismissBtn = BrowserDialogs.glassButton(
                activity, activity.getString(R.string.action_dismiss), BrowserDialogs.BTN_NEUTRAL);

        content.addView(BrowserDialogs.glassButtonRow(activity, copyBtn, shareBtn));
        final LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 48));
        dlp.topMargin = dp(activity, 8);
        content.addView(dismissBtn, dlp);

        try {
            final Dialog dialog = BrowserDialogs.createGlassDialog(activity, content, true, 0.9f);
            shareBtn.setOnClickListener(v -> {
                dialog.dismiss();
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_SUBJECT, activity.getString(R.string.crash_share_subject));
                i.putExtra(Intent.EXTRA_TEXT, report);
                try {
                    activity.startActivity(Intent.createChooser(i,
                            activity.getString(R.string.crash_share_chooser)));
                } catch (Exception ignored) {}
            });
            copyBtn.setOnClickListener(v -> {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                if (activity.isFinishing() || activity.isDestroyed()) return;
                ClipboardManager cm = (ClipboardManager)
                        activity.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("crash", report));
                }
                Toast.makeText(activity, activity.getString(R.string.crash_copied_toast),
                        Toast.LENGTH_SHORT).show();
            });
            dismissBtn.setOnClickListener(v -> dialog.dismiss());
            dialog.show();
        } catch (Exception ignored) {
        }
    }

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }
}
