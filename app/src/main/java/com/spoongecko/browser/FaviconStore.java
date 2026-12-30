package com.spoongecko.browser;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Outline;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.util.LruCache;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.ImageView;
import android.widget.TextView;

import org.mozilla.geckoview.GeckoRuntime;
import org.mozilla.geckoview.GeckoWebExecutor;
import org.mozilla.geckoview.WebRequest;
import org.mozilla.geckoview.WebResponse;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Unified favicon fetching, decoding, memory/disk caching, and privacy-aware binding.
 *
 * <ul>
 *   <li>Normal tabs use a 2 MB in-memory LruCache plus a bounded disk cache in cache/favicons/.</li>
 *   <li>Incognito tabs never read from or write to shared memory/disk caches and fetch with
 *       {@code FETCH_FLAGS_PRIVATE | FETCH_FLAGS_ANONYMOUS}, keeping icons strictly in {@link Tab#favicon}.</li>
 *   <li>Calling {@link #trimMemory()} clears in-memory caches under OS memory pressure.</li>
 * </ul>
 */
public final class FaviconStore {

    private static final String TAG = "SpoonGecko";
    private static final int MEM_CACHE_MAX_BYTES = 2 * 1024 * 1024;
    private static final int DISK_MAX_FILES = 200;
    private static final int DISK_PRUNE_TARGET = 180;
    private static final int MAX_ICON_SIZE_PX = 64;
    private static final int MAX_DECODE_DIM_PX = 2048;
    private static final int MAX_ICON_BYTES = 512 * 1024;
    private static final long FETCH_TIMEOUT_MS = 10_000L;
    private static final long NEGATIVE_CACHE_TTL_MS = 5L * 60L * 1000L;
    private static final int NEGATIVE_CACHE_MAX_ENTRIES = 256;
    private static final int DISK_PRUNE_INTERVAL = 16;
    private static final long STALE_TMP_MS = 5L * 60L * 1000L;

    private static FaviconStore instance;

    public static synchronized FaviconStore get(Context context) {
        if (instance == null) {
            instance = new FaviconStore(context.getApplicationContext());
        }
        return instance;
    }

    private final Context appContext;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final File cacheDir;
    private final ExecutorService ioPool;
    private final LruCache<String, Bitmap> memCache;
    private final LruCache<String, String> resolvedSourceUrls = new LruCache<>(256);
    private final Map<String, Long> negativeCache = new HashMap<>();
    private final Map<String, List<Consumer<Bitmap>>> inFlight = new HashMap<>();
    private final Object lock = new Object();

    private GeckoRuntime cachedRuntime;
    private GeckoWebExecutor cachedExecutor;
    private boolean pruningScheduled = false;
    private int writesSincePrune = DISK_PRUNE_INTERVAL;

    private FaviconStore(Context appContext) {
        this.appContext = appContext;
        this.cacheDir = new File(appContext.getCacheDir(), "favicons");
        this.memCache = new LruCache<String, Bitmap>(MEM_CACHE_MAX_BYTES) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value == null ? 0 : Math.max(1, value.getAllocationByteCount());
            }
        };
        final ThreadPoolExecutor pool = new ThreadPoolExecutor(
                1, 2, 30L, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), r -> {
            final Thread t = new Thread(r, "spoongecko-favicon");
            t.setDaemon(true);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);
        this.ioPool = pool;
    }

    /** Clears volatile in-memory caches when Android signals memory pressure. */
    public void trimMemory() {
        memCache.evictAll();
        resolvedSourceUrls.evictAll();
        synchronized (lock) {
            negativeCache.clear();
        }
    }

    /** Returns normalized {@code scheme://host[:port]} for http/https URLs, or null otherwise. */
    public static String originKey(String url) {
        if (url == null) return null;
        final String trimmed = url.trim();
        if (trimmed.isEmpty() || hasControlOrWhitespace(trimmed)) return null;
        final Uri uri;
        try {
            uri = Uri.parse(trimmed);
        } catch (RuntimeException e) {
            return null;
        }
        final String scheme = uri.getScheme();
        if (scheme == null) return null;
        final String lowerScheme = scheme.toLowerCase(Locale.ROOT);
        if (!"http".equals(lowerScheme) && !"https".equals(lowerScheme)) return null;
        final String host = LocalAddress.hostOf(trimmed);
        if (host == null || host.isEmpty()) return null;
        String uriHost = uri.getHost();
        if (uriHost == null || uriHost.trim().isEmpty()) return null;
        uriHost = uriHost.trim().toLowerCase(Locale.ROOT);
        if (uriHost.startsWith("[") && uriHost.endsWith("]") && uriHost.length() > 2) {
            uriHost = uriHost.substring(1, uriHost.length() - 1);
        }
        if (!host.equals(uriHost)) return null;
        final int port = uri.getPort();
        final boolean includePort = port > 0
                && !(("http".equals(lowerScheme) && port == 80)
                || ("https".equals(lowerScheme) && port == 443));
        final String hostPart = host.indexOf(':') >= 0 ? "[" + host + "]" : host;
        return includePort
                ? lowerScheme + "://" + hostPart + ":" + port
                : lowerScheme + "://" + hostPart;
    }

    public Bitmap getCachedMemory(String pageUrl) {
        final String origin = originKey(pageUrl);
        return origin == null ? null : memCache.get(origin);
    }

    /** Applies rounded corners via hardware outline clipping for crisp favicons. */
    public static void applyRoundedOutline(View view, float radiusDp) {
        if (view == null) return;
        final float radiusPx = Math.max(1f,
                radiusDp * view.getResources().getDisplayMetrics().density);
        view.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline outline) {
                outline.setRoundRect(0, 0, v.getWidth(), v.getHeight(), radiusPx);
            }
        });
        view.setClipToOutline(true);
    }

    /**
     * Resolves the favicon for a loaded tab (called from content script, manifest, or pageStop).
     * Never writes incognito favicons to shared memory or disk caches.
     */
    public void resolveForPage(final String pageUrl,
                               final String iconUrl,
                               final String fallbackUrl,
                               final boolean isPrivate,
                               final Consumer<Bitmap> callback) {
        final String origin = originKey(pageUrl);
        if (origin == null) {
            if (callback != null) main.post(() -> callback.accept(null));
            return;
        }

        final String rawCleanIcon = sanitizeIconCandidate(iconUrl);
        final String cleanIcon = isAllowedIconForPage(pageUrl, rawCleanIcon) ? rawCleanIcon : null;
        final String rawFallback = sanitizeIconCandidate(
                fallbackUrl != null && !fallbackUrl.isEmpty()
                        ? fallbackUrl : (origin + "/favicon.ico"));
        final String cleanFallback = isAllowedIconForPage(pageUrl, rawFallback) ? rawFallback : null;
        if (cleanIcon == null && cleanFallback == null) {
            if (callback != null) main.post(() -> callback.accept(null));
            return;
        }

        if (isPrivate) {
            // Incognito: isolated in-RAM-only fetch, zero cache reads or disk persistence.
            fetchCandidateChain(pageUrl, cleanIcon, cleanFallback, true, bmp -> {
                if (callback != null) callback.accept(bmp);
            });
            return;
        }

        final Bitmap mem = memCache.get(origin);
        final String prevResolved = resolvedSourceUrls.get(origin);
        if (mem != null) {
            // Reuse immediately if no explicit new icon URL or same URL as already cached.
            if (cleanIcon == null || cleanIcon.equals(prevResolved)) {
                if (callback != null) main.post(() -> callback.accept(mem));
                return;
            }
        }

        final String requestKey = origin + "|" + (cleanIcon != null ? cleanIcon : "");
        if (cleanIcon == null && isNegativelyCached(origin)) {
            if (mem != null) {
                if (callback != null) main.post(() -> callback.accept(mem));
            } else {
                loadDiskAsync(origin, bmp -> {
                    if (callback != null) callback.accept(bmp);
                });
            }
            return;
        }

        enqueueOrJoin(requestKey, callback, joinedDone -> ioPool.execute(() -> {
            // Check disk first unless an explicit different <link> icon needs fetching.
            final File diskFile = fileForOrigin(origin);
            final boolean allowDiskHit = (cleanIcon == null || prevResolved == null);
            if (allowDiskHit && diskFile != null && diskFile.isFile()) {
                final Bitmap fromDisk = decodeFileBounded(diskFile);
                if (fromDisk != null) {
                    memCache.put(origin, fromDisk);
                    if (cleanIcon != null) resolvedSourceUrls.put(origin, cleanIcon);
                    joinedDone.accept(fromDisk);
                    return;
                }
            }
            main.post(() -> fetchCandidateChain(pageUrl, cleanIcon, cleanFallback, false, bmp -> {
                if (bmp != null) {
                    memCache.put(origin, bmp);
                    resolvedSourceUrls.put(origin,
                            cleanIcon != null ? cleanIcon : (cleanFallback != null ? cleanFallback : ""));
                    clearNegativeCache(origin);
                    saveToDiskAsync(origin, bmp);
                } else if (memCache.get(origin) == null) {
                    markNegativelyCached(origin);
                }
                joinedDone.accept(bmp);
            }));
        }));
    }

    /**
     * Binds a favicon into {@code imageView}, resetting recycled tags cleanly and falling back to
     * {@code fallbackResId} (or GONE if {@code fallbackResId == 0}).
     */
    public void bindInto(final ImageView imageView,
                         final String pageUrl,
                         final int fallbackResId,
                         final boolean allowNetworkFallback) {
        if (imageView == null) return;
        final String origin = originKey(pageUrl);
        imageView.setTag(R.id.tag_favicon_key, origin);
        if (origin == null) {
            applyFallback(imageView, fallbackResId);
            return;
        }
        final Bitmap mem = memCache.get(origin);
        if (mem != null && !mem.isRecycled()) {
            imageView.setImageBitmap(mem);
            imageView.setVisibility(View.VISIBLE);
            return;
        }
        applyFallback(imageView, fallbackResId);

        final String fallbackUrl = allowNetworkFallback ? (origin + "/favicon.ico") : null;
        if (allowNetworkFallback) {
            resolveForPage(pageUrl, null, fallbackUrl, false, bmp -> {
                if (bmp == null || bmp.isRecycled()) return;
                if (origin.equals(imageView.getTag(R.id.tag_favicon_key))) {
                    imageView.setImageBitmap(bmp);
                    imageView.setVisibility(View.VISIBLE);
                }
            });
        } else {
            loadDiskAsync(origin, bmp -> {
                if (bmp == null || bmp.isRecycled()) return;
                if (origin.equals(imageView.getTag(R.id.tag_favicon_key))) {
                    imageView.setImageBitmap(bmp);
                    imageView.setVisibility(View.VISIBLE);
                }
            });
        }
    }

    /**
     * Binds a favicon for a Tab Switcher card: displays {@code tab.favicon} (or shared cache for
     * non-private tabs) when available, otherwise reveals {@code letterBadgeView}.
     */
    public void bindTabCard(final ImageView faviconView,
                            final TextView letterBadgeView,
                            final Tab tab) {
        if (faviconView == null || letterBadgeView == null || tab == null) return;
        if (tab.isPrivate || tab.url == null || tab.url.isEmpty()) {
            faviconView.setTag(R.id.tag_favicon_key, null);
            faviconView.setImageDrawable(null);
            faviconView.setVisibility(View.GONE);
            letterBadgeView.setVisibility(View.VISIBLE);
            return;
        }
        if (tab.favicon != null && !tab.favicon.isRecycled()) {
            faviconView.setTag(R.id.tag_favicon_key, originKey(tab.url));
            faviconView.setImageBitmap(tab.favicon);
            faviconView.setVisibility(View.VISIBLE);
            letterBadgeView.setVisibility(View.GONE);
            return;
        }
        final String origin = originKey(tab.url);
        faviconView.setTag(R.id.tag_favicon_key, origin);
        if (origin == null) {
            faviconView.setImageDrawable(null);
            faviconView.setVisibility(View.GONE);
            letterBadgeView.setVisibility(View.VISIBLE);
            return;
        }
        final Bitmap mem = memCache.get(origin);
        if (mem != null && !mem.isRecycled()) {
            tab.favicon = mem;
            faviconView.setImageBitmap(mem);
            faviconView.setVisibility(View.VISIBLE);
            letterBadgeView.setVisibility(View.GONE);
            return;
        }
        faviconView.setImageDrawable(null);
        faviconView.setVisibility(View.GONE);
        letterBadgeView.setVisibility(View.VISIBLE);

        resolveForPage(tab.url, null, origin + "/favicon.ico", false, bmp -> {
            if (bmp == null || bmp.isRecycled()) return;
            if (tab.isPrivate || !origin.equals(originKey(tab.url))) return;
            tab.favicon = bmp;
            if (origin.equals(faviconView.getTag(R.id.tag_favicon_key))) {
                faviconView.setImageBitmap(bmp);
                faviconView.setVisibility(View.VISIBLE);
                letterBadgeView.setVisibility(View.GONE);
            }
        });
    }

    private static void applyFallback(ImageView imageView, int fallbackResId) {
        if (fallbackResId != 0) {
            imageView.setImageResource(fallbackResId);
            imageView.setVisibility(View.VISIBLE);
        } else {
            imageView.setImageDrawable(null);
            imageView.setVisibility(View.GONE);
        }
    }

    private void loadDiskAsync(final String origin, final Consumer<Bitmap> callback) {
        ioPool.execute(() -> {
            final File file = fileForOrigin(origin);
            final Bitmap bmp = (file != null && file.isFile()) ? decodeFileBounded(file) : null;
            if (bmp != null) {
                memCache.put(origin, bmp);
            }
            main.post(() -> {
                if (callback != null) callback.accept(bmp);
            });
        });
    }

    private void enqueueOrJoin(String key, Consumer<Bitmap> callback, Consumer<Consumer<Bitmap>> starter) {
        final boolean start;
        synchronized (lock) {
            List<Consumer<Bitmap>> waiters = inFlight.get(key);
            if (waiters != null) {
                if (callback != null) waiters.add(callback);
                start = false;
            } else {
                waiters = new ArrayList<>(2);
                if (callback != null) waiters.add(callback);
                inFlight.put(key, waiters);
                start = true;
            }
        }
        if (!start) return;
        starter.accept(bmp -> {
            final List<Consumer<Bitmap>> doneWaiters;
            synchronized (lock) {
                doneWaiters = inFlight.remove(key);
            }
            if (doneWaiters == null || doneWaiters.isEmpty()) return;
            main.post(() -> {
                for (Consumer<Bitmap> cb : doneWaiters) {
                    try {
                        cb.accept(bmp);
                    } catch (RuntimeException ignored) {
                    }
                }
            });
        });
    }

    private void fetchCandidateChain(final String pageUrl,
                                     final String primaryUrl,
                                     final String fallbackUrl,
                                     final boolean isPrivate,
                                     final Consumer<Bitmap> onDone) {
        if (primaryUrl != null) {
            fetchSingleUrl(pageUrl, primaryUrl, isPrivate, bmp -> {
                if (bmp != null) {
                    onDone.accept(bmp);
                } else if (fallbackUrl != null && !fallbackUrl.equals(primaryUrl)) {
                    fetchSingleUrl(pageUrl, fallbackUrl, isPrivate, onDone);
                } else {
                    onDone.accept(null);
                }
            });
        } else if (fallbackUrl != null) {
            fetchSingleUrl(pageUrl, fallbackUrl, isPrivate, onDone);
        } else {
            main.post(() -> onDone.accept(null));
        }
    }

    @SuppressLint("WrongConstant")
    private void fetchSingleUrl(final String pageUrl,
                                final String iconUrl,
                                final boolean isPrivate,
                                final Consumer<Bitmap> onDone) {
        if (iconUrl == null || iconUrl.isEmpty()) {
            main.post(() -> onDone.accept(null));
            return;
        }
        if (iconUrl.regionMatches(true, 0, "data:", 0, 5)) {
            ioPool.execute(() -> {
                final Bitmap decoded = decodeDataUri(iconUrl);
                main.post(() -> onDone.accept(decoded));
            });
            return;
        }
        main.post(() -> {
            final AtomicBoolean settled = new AtomicBoolean(false);
            final Runnable timeoutTask = () -> {
                if (settled.compareAndSet(false, true)) {
                    onDone.accept(null);
                }
            };
            try {
                final GeckoWebExecutor exec = executor();
                final WebRequest req = new WebRequest.Builder(iconUrl)
                        .method("GET")
                        .build();
                final int flags = isPrivate
                        ? (GeckoWebExecutor.FETCH_FLAGS_PRIVATE | GeckoWebExecutor.FETCH_FLAGS_ANONYMOUS)
                        : GeckoWebExecutor.FETCH_FLAGS_ANONYMOUS;
                main.postDelayed(timeoutTask, FETCH_TIMEOUT_MS);
                exec.fetch(req, flags).accept(resp -> {
                    main.removeCallbacks(timeoutTask);
                    if (resp == null) {
                        if (settled.compareAndSet(false, true)) onDone.accept(null);
                        return;
                    }
                    final InputStream body = resp.body;
                    if (settled.get()) {
                        closeQuietly(body);
                        return;
                    }
                    final String finalUri = resp.uri;
                    final int code = resp.statusCode;
                    final String ctype = headerValue(resp.headers, "content-type");
                    if (body == null || code < 200 || code >= 400
                            || !isAcceptableIconContentType(ctype)
                            || (finalUri != null && !finalUri.isEmpty()
                            && !isAllowedRedirectUri(pageUrl, finalUri))) {
                        closeQuietly(body);
                        if (settled.compareAndSet(false, true)) onDone.accept(null);
                        return;
                    }
                    try {
                        resp.setReadTimeoutMillis(8_000);
                    } catch (RuntimeException ignored) {
                    }
                    ioPool.execute(() -> {
                        final Bitmap bmp = readAndDecodeStream(body);
                        main.post(() -> {
                            if (settled.compareAndSet(false, true)) {
                                onDone.accept(bmp);
                            }
                        });
                    });
                }, err -> {
                    main.removeCallbacks(timeoutTask);
                    if (settled.compareAndSet(false, true)) onDone.accept(null);
                });
            } catch (RuntimeException e) {
                main.removeCallbacks(timeoutTask);
                Log.d(TAG, "favicon fetch skipped: " + e.getMessage());
                if (settled.compareAndSet(false, true)) onDone.accept(null);
            }
        });
    }

    static boolean isAcceptableIconContentType(String ctype) {
        if (ctype == null || ctype.trim().isEmpty()) return true;
        final String lower = ctype.toLowerCase(Locale.ROOT);
        if (lower.contains("svg")) return false;
        return lower.startsWith("image/")
                || lower.startsWith("application/octet-stream")
                || lower.startsWith("binary/octet-stream");
    }

    private static boolean isAllowedRedirectUri(String pageUrl, String finalUri) {
        final String sanitized = sanitizeIconCandidate(finalUri);
        return sanitized != null && isAllowedIconForPage(pageUrl, sanitized);
    }

    private GeckoWebExecutor executor() {
        final GeckoRuntime rt = ExtensionManager.ensureRuntime(appContext);
        if (cachedExecutor == null || cachedRuntime != rt) {
            cachedRuntime = rt;
            cachedExecutor = new GeckoWebExecutor(rt);
        }
        return cachedExecutor;
    }

    private static Bitmap readAndDecodeStream(InputStream in) {
        try (InputStream stream = in) {
            final ByteArrayOutputStream bos = new ByteArrayOutputStream(4096);
            final byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = stream.read(buf)) > 0) {
                total += n;
                if (total > MAX_ICON_BYTES) return null;
                bos.write(buf, 0, n);
            }
            final byte[] data = bos.toByteArray();
            return decodeBytesBounded(data);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static Bitmap decodeDataUri(String uri) {
        final int comma = uri.indexOf(',');
        if (comma <= 5 || comma + 1 >= uri.length()) return null;
        final String header = uri.substring(5, comma).toLowerCase(Locale.ROOT);
        if (!header.contains(";base64") || header.contains("svg")) return null;
        final String payload = uri.substring(comma + 1);
        if (payload.length() > MAX_ICON_BYTES * 2) return null;
        try {
            final byte[] bytes = Base64.decode(payload, Base64.DEFAULT);
            if (bytes.length > MAX_ICON_BYTES) return null;
            return decodeBytesBounded(bytes);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Bitmap decodeBytesBounded(byte[] bytes) {
        if (bytes == null || bytes.length == 0) return null;
        try {
            final BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            final BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight);
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            final Bitmap decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            return scaleDownIfNeeded(decoded);
        } catch (OutOfMemoryError | RuntimeException e) {
            return null;
        }
    }

    private static Bitmap decodeFileBounded(File file) {
        if (file == null || !file.isFile()) return null;
        try {
            final String path = file.getAbsolutePath();
            final BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            final BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight);
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            final Bitmap decoded = BitmapFactory.decodeFile(path, opts);
            return scaleDownIfNeeded(decoded);
        } catch (OutOfMemoryError | RuntimeException e) {
            return null;
        }
    }

    static int computeSampleSize(int w, int h) {
        int sample = 1;
        while (((w / (sample * 2)) >= MAX_ICON_SIZE_PX && (h / (sample * 2)) >= MAX_ICON_SIZE_PX)
                || (w / sample) > MAX_DECODE_DIM_PX
                || (h / sample) > MAX_DECODE_DIM_PX) {
            sample *= 2;
            if (sample >= 1024) break;
        }
        return sample;
    }

    private static Bitmap scaleDownIfNeeded(Bitmap bmp) {
        if (bmp == null) return null;
        final int w = bmp.getWidth();
        final int h = bmp.getHeight();
        if (w <= MAX_ICON_SIZE_PX && h <= MAX_ICON_SIZE_PX) return bmp;
        final float ratio = Math.min(MAX_ICON_SIZE_PX / (float) w, MAX_ICON_SIZE_PX / (float) h);
        final int tw = Math.max(1, Math.round(w * ratio));
        final int th = Math.max(1, Math.round(h * ratio));
        try {
            final Bitmap scaled = Bitmap.createScaledBitmap(bmp, tw, th, true);
            if (scaled != bmp && !bmp.isRecycled()) bmp.recycle();
            return scaled;
        } catch (OutOfMemoryError | RuntimeException e) {
            return bmp;
        }
    }

    private void saveToDiskAsync(final String origin, final Bitmap bmp) {
        if (origin == null || bmp == null || bmp.isRecycled()) return;
        ioPool.execute(() -> {
            if (!cacheDir.exists() && !cacheDir.mkdirs() && !cacheDir.isDirectory()) return;
            final File dest = fileForOrigin(origin);
            if (dest == null) return;
            final File tmp = new File(cacheDir, dest.getName() + "." + UUID.randomUUID() + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                if (bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)) {
                    fos.flush();
                    if (!tmp.renameTo(dest)) {
                        //noinspection ResultOfMethodCallIgnored
                        tmp.delete();
                    } else {
                        //noinspection ResultOfMethodCallIgnored
                        dest.setLastModified(System.currentTimeMillis());
                    }
                } else {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            } catch (IOException | RuntimeException e) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            schedulePruneIfNeeded();
        });
    }

    private void schedulePruneIfNeeded() {
        synchronized (lock) {
            writesSincePrune++;
            if (pruningScheduled || writesSincePrune < DISK_PRUNE_INTERVAL) return;
            writesSincePrune = 0;
            pruningScheduled = true;
        }
        ioPool.execute(() -> {
            try {
                final long now = System.currentTimeMillis();
                final File[] tmpFiles = cacheDir.listFiles((dir, name) -> name != null && name.endsWith(".tmp"));
                if (tmpFiles != null) {
                    for (File tmp : tmpFiles) {
                        if (now - tmp.lastModified() > STALE_TMP_MS) {
                            //noinspection ResultOfMethodCallIgnored
                            tmp.delete();
                        }
                    }
                }
                final File[] files = cacheDir.listFiles((dir, name) -> name != null && name.endsWith(".png"));
                if (files != null && files.length > DISK_MAX_FILES) {
                    Arrays.sort(files, Comparator.comparingLong(File::lastModified));
                    final int removeCount = files.length - DISK_PRUNE_TARGET;
                    for (int i = 0; i < removeCount; i++) {
                        //noinspection ResultOfMethodCallIgnored
                        files[i].delete();
                    }
                }
            } finally {
                synchronized (lock) {
                    pruningScheduled = false;
                }
            }
        });
    }

    private File fileForOrigin(String origin) {
        final String hash = sha256Hex(origin);
        return hash == null ? null : new File(cacheDir, hash + ".png");
    }

    private boolean isNegativelyCached(String origin) {
        synchronized (lock) {
            final Long ts = negativeCache.get(origin);
            if (ts == null) return false;
            if (System.currentTimeMillis() - ts > NEGATIVE_CACHE_TTL_MS) {
                negativeCache.remove(origin);
                return false;
            }
            return true;
        }
    }

    private void markNegativelyCached(String origin) {
        final long now = System.currentTimeMillis();
        synchronized (lock) {
            if (negativeCache.size() >= NEGATIVE_CACHE_MAX_ENTRIES) {
                final Iterator<Map.Entry<String, Long>> it = negativeCache.entrySet().iterator();
                String oldestKey = null;
                long oldestTs = Long.MAX_VALUE;
                while (it.hasNext()) {
                    final Map.Entry<String, Long> e = it.next();
                    final Long ts = e.getValue();
                    if (ts == null || now - ts > NEGATIVE_CACHE_TTL_MS) {
                        it.remove();
                    } else if (ts < oldestTs) {
                        oldestTs = ts;
                        oldestKey = e.getKey();
                    }
                }
                if (negativeCache.size() >= NEGATIVE_CACHE_MAX_ENTRIES && oldestKey != null) {
                    negativeCache.remove(oldestKey);
                }
            }
            negativeCache.put(origin, now);
        }
    }

    private void clearNegativeCache(String origin) {
        synchronized (lock) {
            negativeCache.remove(origin);
        }
    }

    private static boolean isAllowedIconForPage(String pageUrl, String iconUrl) {
        if (iconUrl == null || iconUrl.isEmpty()) return false;
        if (iconUrl.regionMatches(true, 0, "data:", 0, 5)) return true;
        final String iconHost = LocalAddress.hostOf(iconUrl);
        if (iconHost == null || iconHost.isEmpty()) return false;
        if (!isPrivateOrLocalTargetHost(iconHost)) return true;
        final String pageHost = LocalAddress.hostOf(pageUrl);
        return pageHost != null && pageHost.equals(iconHost);
    }

    private static boolean isPrivateOrLocalTargetHost(String host) {
        if (host == null || host.isEmpty()) return true;
        final byte[] ip = LocalAddress.ipBytes(host);
        if (ip != null) {
            if (LocalAddress.isLocalNetworkIp(ip)) return true;
            return isLoopbackOrUnspecifiedIp(ip);
        }
        return LocalAddress.isLocalHostname(host);
    }

    private static boolean isLoopbackOrUnspecifiedIp(byte[] ip) {
        if (ip.length == 4) {
            final int b0 = ip[0] & 0xff;
            return b0 == 127 || b0 == 0;
        }
        if (ip.length == 16) {
            boolean v4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (ip[i] != 0) {
                    v4Mapped = false;
                    break;
                }
            }
            if (v4Mapped && (ip[10] & 0xff) == 0xff && (ip[11] & 0xff) == 0xff) {
                final int b0 = ip[12] & 0xff;
                return b0 == 127 || b0 == 0;
            }
            boolean allZero = true;
            for (int i = 0; i < 15; i++) {
                if (ip[i] != 0) {
                    allZero = false;
                    break;
                }
            }
            final int last = ip[15] & 0xff;
            return allZero && (last == 0 || last == 1);
        }
        return false;
    }

    private static boolean hasControlOrWhitespace(String s) {
        for (int i = 0; i < s.length(); i++) {
            final char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f) return true;
        }
        return false;
    }

    private static boolean hasUserInfoInHttpAuthority(String url) {
        final int schemeIdx = url.indexOf("://");
        if (schemeIdx < 0) return false;
        final int start = schemeIdx + 3;
        int end = url.length();
        for (int i = start; i < url.length(); i++) {
            final char c = url.charAt(i);
            if (c == '/' || c == '\\' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        return url.substring(start, end).indexOf('@') >= 0;
    }

    private static String sanitizeIconCandidate(String raw) {
        if (raw == null) return null;
        final String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        final String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("data:image/svg+xml")) return null;
        if (lower.startsWith("data:image/")) return trimmed;
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return null;
        }
        if (hasControlOrWhitespace(trimmed) || hasUserInfoInHttpAuthority(trimmed)) {
            return null;
        }
        final String host = LocalAddress.hostOf(trimmed);
        if (host == null || host.isEmpty()) return null;
        final int q = lower.indexOf('?');
        final int h = lower.indexOf('#');
        int pathEnd = lower.length();
        if (q >= 0 && q < pathEnd) pathEnd = q;
        if (h >= 0 && h < pathEnd) pathEnd = h;
        if (lower.substring(0, pathEnd).endsWith(".svg")) return null;
        return trimmed;
    }

    private static String headerValue(Map<String, String> headers, String name) {
        if (headers == null) return null;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static void closeQuietly(InputStream in) {
        if (in == null) return;
        try {
            in.close();
        } catch (IOException ignored) {
        }
    }

    private static String sha256Hex(String input) {
        try {
            final MessageDigest md = MessageDigest.getInstance("SHA-256");
            final byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            final char[] hex = new char[digest.length * 2];
            final char[] alphabet = "0123456789abcdef".toCharArray();
            for (int i = 0; i < digest.length; i++) {
                final int v = digest[i] & 0xFF;
                hex[i * 2] = alphabet[v >>> 4];
                hex[i * 2 + 1] = alphabet[v & 0x0F];
            }
            return new String(hex);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
