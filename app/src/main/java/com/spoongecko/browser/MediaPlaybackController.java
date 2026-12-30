package com.spoongecko.browser;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import org.mozilla.geckoview.GeckoSession;
import org.mozilla.geckoview.MediaSession;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Background audio/video playback.
 *
 * Why this exists: when the activity stops, a page's content process has no
 * surface and GeckoView lowers its priority, so Android reclaims it after a
 * minute or two and the sound stops. Keeping a non-private page playing
 * therefore needs three things at once, all driven from here:
 *   1. the playing page's process kept at PRIORITY_HIGH (MainActivity applies
 *      it when told about state changes through {@link Listener});
 *   2. a foreground "media playback" service, which keeps the app process
 *      alive and gives the user notification / lock-screen / headset controls
 *      ({@link MediaPlaybackService});
 *   3. audio focus, so calls and other players pause us and we pause them.
 *
 * Incognito / private tabs never start the media service, never expose
 * metadata or artwork to notifications or the lock screen, and are stalled
 * immediately when the device screen turns off / locks.
 *
 * GeckoView reports media per GeckoSession through MediaSession.Delegate.
 * Everything here runs on the UI thread. MediaTracker holds the pure state.
 */
final class MediaPlaybackController {

    private static final String TAG = "SpoonGecko";
    private static final long DEFAULT_FEATURES =
            MediaSession.Feature.PLAY | MediaSession.Feature.PAUSE | MediaSession.Feature.STOP;
    /** Keep a recently playing session active across short rebuffers or track switches even if another tab fires media events. */
    private static final long RECENT_PLAY_HOLD_MS = 30_000L;
    private static final int ARTWORK_SIZE_PX = 256;

    /** Notified on the UI thread. */
    interface Listener {
        /**
         * Which pages count as "playing" changed (play, pause, stop, session
         * ended, service finished). Re-evaluate process priorities.
         */
        void onMediaStateChanged();
        /** A non-private page just started playing. */
        void onMediaStarted();
    }

    /** What the notification and platform MediaSession show (never from a private tab). */
    static final class Info {
        final String title;
        final String subtitle;
        final String album;
        final boolean playing;
        final boolean canNext;
        final boolean canPrevious;
        final boolean canSeek;
        final long durationMs;
        final long positionMs;
        final float playbackRate;
        final long positionUpdatedAtMs;
        final Bitmap artwork;
        final int artworkId;
        final int ownerWindowId;

        Info(String title, String subtitle, String album, boolean playing,
             boolean canNext, boolean canPrevious, boolean canSeek,
             long durationMs, long positionMs, float playbackRate, long positionUpdatedAtMs,
             Bitmap artwork, int artworkId, int ownerWindowId) {
            this.title = title;
            this.subtitle = subtitle;
            this.album = album;
            this.playing = playing;
            this.canNext = canNext;
            this.canPrevious = canPrevious;
            this.canSeek = canSeek;
            this.durationMs = durationMs;
            this.positionMs = positionMs;
            this.playbackRate = playbackRate;
            this.positionUpdatedAtMs = positionUpdatedAtMs;
            this.artwork = artwork;
            this.artworkId = artworkId;
            this.ownerWindowId = ownerWindowId;
        }

        Info withPlaying(boolean p) {
            return new Info(title, subtitle, album, p, canNext, canPrevious, canSeek,
                    durationMs, positionMs, playbackRate, SystemClock.elapsedRealtime(),
                    artwork, artworkId, ownerWindowId);
        }

        String visualKey() {
            return title + "\u0001" + subtitle + "\u0001" + album
                    + "\u0001" + canNext + "\u0001" + canPrevious + "\u0001" + canSeek
                    + "\u0001" + durationMs + "\u0001" + artworkId + "\u0001" + playing
                    + "\u0001" + ownerWindowId;
        }

        String positionKey() {
            return positionMs + "\u0001" + playbackRate + "\u0001" + positionUpdatedAtMs;
        }
    }

    private static final MediaPlaybackController INSTANCE = new MediaPlaybackController();

    static MediaPlaybackController get() {
        return INSTANCE;
    }

    private final MediaTracker<GeckoSession> tracker = new MediaTracker<>();
    private final Map<GeckoSession, Tab> tabs = new HashMap<>();
    private final Map<GeckoSession, WeakReference<MainActivity>> owners = new HashMap<>();
    private final Map<GeckoSession, MediaSession> geckoSessions = new HashMap<>();
    private final Map<GeckoSession, Long> lastPlayingAtMs = new HashMap<>();
    private final Map<GeckoSession, Bitmap> artworks = new HashMap<>();
    private final Map<GeckoSession, Integer> artworkIds = new HashMap<>();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable holdExpiryRunnable = this::expireRecentPlayHolds;
    private int nextArtworkId = 1;

    private Context appContext;
    private Listener listener;

    // Audio focus
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean haveFocus;
    private boolean resumeOnGain;
    private boolean screenOffReceiverRegistered;

    private final BroadcastReceiver screenOffReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || !Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) return;
            mainHandler.post(() -> stallPrivateMedia());
        }
    };

    private MediaPlaybackController() {}

    void setListener(Listener l) {
        listener = l;
    }

    // ------------------------------------------------------------------
    // GeckoView -> state
    // ------------------------------------------------------------------

    MediaSession.Delegate delegateFor(Context ctx, final Tab tab) {
        if (appContext == null && ctx != null) appContext = ctx.getApplicationContext();
        final WeakReference<MainActivity> ownerRef =
                ctx instanceof MainActivity ? new WeakReference<>((MainActivity) ctx) : null;
        return new MediaSession.Delegate() {
            @Override
            public void onActivated(GeckoSession session, MediaSession mediaSession) {
                registerSession(session, tab, ownerRef, mediaSession);
                tracker.activated(session, tab != null && tab.isPrivate);
                updateScreenOffReceiver();
            }

            @Override
            public void onDeactivated(GeckoSession session, MediaSession mediaSession) {
                tracker.deactivated(session);
                removeAuxState(session);
                if (lastPlayingAtMs.isEmpty()) {
                    mainHandler.removeCallbacks(holdExpiryRunnable);
                }
                updateScreenOffReceiver();
                afterChange(session, tab != null && tab.isPrivate);
            }

            @Override
            public void onMetadata(GeckoSession session, MediaSession mediaSession,
                                   MediaSession.Metadata meta) {
                if (meta == null) return;
                final boolean isPrivate = tab != null && tab.isPrivate;
                registerSession(session, tab, ownerRef, mediaSession);
                final MediaTracker.Entry<GeckoSession> entry = tracker.ensure(session, isPrivate);
                tracker.metadata(session, meta.title, meta.artist, meta.album);
                if (isPrivate) {
                    artworks.remove(session);
                    artworkIds.remove(session);
                    return;
                }
                final int gen = ++entry.artworkGen;
                if (meta.artwork == null) {
                    artworks.remove(session);
                    artworkIds.remove(session);
                    syncService();
                    return;
                }
                try {
                    meta.artwork.getBitmap(ARTWORK_SIZE_PX).accept(bitmap -> mainHandler.post(() -> {
                        final MediaTracker.Entry<GeckoSession> cur = tracker.get(session);
                        if (cur == null || cur.isPrivate || cur.artworkGen != gen) return;
                        if (bitmap != null) {
                            artworks.put(session, bitmap);
                            artworkIds.put(session, nextArtworkId++);
                        } else {
                            artworks.remove(session);
                            artworkIds.remove(session);
                        }
                        syncService();
                    }), error -> mainHandler.post(() -> {
                        final MediaTracker.Entry<GeckoSession> cur = tracker.get(session);
                        if (cur == null || cur.artworkGen != gen) return;
                        artworks.remove(session);
                        artworkIds.remove(session);
                        syncService();
                    }));
                } catch (RuntimeException e) {
                    Log.w(TAG, "artwork fetch failed", e);
                }
                syncService();
            }

            @Override
            public void onFeatures(GeckoSession session, MediaSession mediaSession, long features) {
                final boolean isPrivate = tab != null && tab.isPrivate;
                registerSession(session, tab, ownerRef, mediaSession);
                tracker.ensure(session, isPrivate);
                tracker.features(session, features);
                if (!isPrivate) syncService();
            }

            @Override
            public void onPositionState(GeckoSession session, MediaSession mediaSession,
                                        MediaSession.PositionState state) {
                if (state == null) return;
                final boolean isPrivate = tab != null && tab.isPrivate;
                if (isPrivate) return;
                registerSession(session, tab, ownerRef, mediaSession);
                tracker.ensure(session, false);
                final long durationMs = (Double.isFinite(state.duration) && state.duration > 0.0)
                        ? (long) (state.duration * 1000.0) : -1L;
                final long positionMs = (Double.isFinite(state.position) && state.position >= 0.0)
                        ? (long) (state.position * 1000.0) : -1L;
                final float rate = (Double.isFinite(state.playbackRate) && state.playbackRate > 0.0)
                        ? (float) state.playbackRate : 1f;
                tracker.position(session, durationMs, positionMs, rate, SystemClock.elapsedRealtime());
                syncService();
            }

            @Override
            public void onPlay(GeckoSession session, MediaSession mediaSession) {
                final boolean isPrivate = tab != null && tab.isPrivate;
                if (isPrivate && isDeviceLockedOrOff(appContext)) {
                    try { mediaSession.pause(); } catch (RuntimeException ignored) {}
                    return;
                }
                registerSession(session, tab, ownerRef, mediaSession);
                final boolean wasPlaying = tracker.isPlaying(session);
                tracker.play(session, isPrivate);
                if (!isPrivate && lastPlayingAtMs.remove(session) != null && lastPlayingAtMs.isEmpty()) {
                    mainHandler.removeCallbacks(holdExpiryRunnable);
                }
                resumeOnGain = false;
                requestFocus();
                updateScreenOffReceiver();
                afterChange(session, isPrivate);
                if (!wasPlaying && !isPrivate && listener != null) listener.onMediaStarted();
            }

            @Override
            public void onPause(GeckoSession session, MediaSession mediaSession) {
                final boolean isPrivate = tab != null && tab.isPrivate;
                final boolean wasPlaying = tracker.isPlaying(session);
                tracker.pause(session);
                if (!isPrivate && wasPlaying) recordRecentPlayHold(session);
                if (isPrivate) lastPlayingAtMs.remove(session);
                if (!tracker.anyPlaying() && !resumeOnGain) abandonFocus();
                updateScreenOffReceiver();
                afterChange(session, isPrivate);
            }

            @Override
            public void onStop(GeckoSession session, MediaSession mediaSession) {
                final boolean isPrivate = tab != null && tab.isPrivate;
                final boolean wasPlaying = tracker.isPlaying(session);
                tracker.stop(session);
                if (!isPrivate && wasPlaying) recordRecentPlayHold(session);
                if (isPrivate) lastPlayingAtMs.remove(session);
                if (!tracker.anyPlaying() && !resumeOnGain) abandonFocus();
                updateScreenOffReceiver();
                afterChange(session, isPrivate);
            }
        };
    }

    private void registerSession(GeckoSession session, Tab tab,
                                 WeakReference<MainActivity> ownerRef, MediaSession mediaSession) {
        if (session == null) return;
        if (tab != null) tabs.put(session, tab);
        if (ownerRef != null) owners.put(session, ownerRef);
        if (mediaSession != null) geckoSessions.put(session, mediaSession);
    }

    private void removeAuxState(GeckoSession session) {
        lastPlayingAtMs.remove(session);
        geckoSessions.remove(session);
        tabs.remove(session);
        owners.remove(session);
        artworks.remove(session);
        artworkIds.remove(session);
    }

    private void recordRecentPlayHold(GeckoSession session) {
        lastPlayingAtMs.put(session, SystemClock.elapsedRealtime());
        scheduleHoldExpiry();
    }

    private void scheduleHoldExpiry() {
        mainHandler.removeCallbacks(holdExpiryRunnable);
        if (lastPlayingAtMs.isEmpty()) return;
        final long now = SystemClock.elapsedRealtime();
        long minDelay = Long.MAX_VALUE;
        for (Long pausedAt : lastPlayingAtMs.values()) {
            final long remaining = RECENT_PLAY_HOLD_MS - (now - pausedAt);
            if (remaining < minDelay) minDelay = remaining;
        }
        mainHandler.postDelayed(holdExpiryRunnable, Math.max(50L, minDelay));
    }

    private void expireRecentPlayHolds() {
        if (lastPlayingAtMs.isEmpty()) return;
        final long now = SystemClock.elapsedRealtime();
        boolean removed = false;
        for (Iterator<Map.Entry<GeckoSession, Long>> it = lastPlayingAtMs.entrySet().iterator(); it.hasNext(); ) {
            if (now - it.next().getValue() >= RECENT_PLAY_HOLD_MS) {
                it.remove();
                removed = true;
            }
        }
        if (!lastPlayingAtMs.isEmpty()) scheduleHoldExpiry();
        if (removed && listener != null) listener.onMediaStateChanged();
    }

    private void afterChange(GeckoSession session, boolean isPrivate) {
        if (!isPrivate || MediaPlaybackService.isRunning()) {
            syncService();
        }
        if (listener != null) listener.onMediaStateChanged();
    }

    /**
     * Should this page's process be kept at high priority even in the
     * background? Private tabs never retain background high priority or media
     * notifications; non-private tabs keep priority while playing and while
     * the service is lingering for track transitions or rebuffering.
     */
    boolean wantsHighPriority(GeckoSession session) {
        final Tab tab = tabs.get(session);
        final MediaTracker.Entry<GeckoSession> entry = tracker.get(session);
        final boolean isPrivate = (tab != null && tab.isPrivate) || (entry != null && entry.isPrivate);
        if (isPrivate) return false;
        if (tracker.isPlaying(session)) return true;
        if (!MediaPlaybackService.isRunning()) return false;
        final Long pausedAt = lastPlayingAtMs.get(session);
        if (pausedAt != null && (SystemClock.elapsedRealtime() - pausedAt) < RECENT_PLAY_HOLD_MS) {
            return true;
        }
        final MediaTracker.Entry<GeckoSession> last = tracker.lastPlayedPublic();
        if (last != null) return last.key == session;
        final MediaTracker.Entry<GeckoSession> fallback = tracker.latestPublic();
        return fallback != null && fallback.key == session;
    }

    /** The service has finished: pages it was holding no longer need high priority. */
    void onServiceStopped() {
        mainHandler.removeCallbacks(holdExpiryRunnable);
        lastPlayingAtMs.clear();
        if (!tracker.anyPlaying() && !resumeOnGain) abandonFocus();
        if (listener != null) listener.onMediaStateChanged();
    }

    /** Forgets pages whose tab has been closed. Call whenever the tab list changes. */
    void prune() {
        boolean changed = tracker.prune(GeckoSession::isOpen);
        changed |= pruneMapKeys(lastPlayingAtMs);
        changed |= pruneMapKeys(geckoSessions);
        changed |= pruneMapKeys(tabs);
        changed |= pruneMapKeys(owners);
        changed |= pruneMapKeys(artworks);
        changed |= pruneMapKeys(artworkIds);
        if (!changed) return;
        if (lastPlayingAtMs.isEmpty()) mainHandler.removeCallbacks(holdExpiryRunnable);
        if (!tracker.anyPlaying() && !resumeOnGain) abandonFocus();
        updateScreenOffReceiver();
        if (tracker.currentPublic() == null) MediaPlaybackService.stop();
        else syncService();
        if (listener != null) listener.onMediaStateChanged();
    }

    private static <V> boolean pruneMapKeys(Map<GeckoSession, V> map) {
        boolean removed = false;
        for (Iterator<GeckoSession> it = map.keySet().iterator(); it.hasNext(); ) {
            final GeckoSession s = it.next();
            if (s == null || !s.isOpen()) {
                it.remove();
                removed = true;
            }
        }
        return removed;
    }

    /** Immediately pauses and drops background priority for all incognito/private media. */
    void stallPrivateMedia() {
        final List<MediaTracker.Entry<GeckoSession>> privPlaying = tracker.playingPrivateEntries();
        boolean stoppedAny = false;
        for (MediaTracker.Entry<GeckoSession> e : privPlaying) {
            final MediaSession ms = geckoSessions.get(e.key);
            if (ms != null) {
                try { ms.pause(); } catch (RuntimeException ex) { Log.w(TAG, "private pause failed", ex); }
            }
            tracker.pause(e.key);
            lastPlayingAtMs.remove(e.key);
            stoppedAny = true;
        }
        if (stoppedAny) {
            if (!tracker.anyPlaying()) {
                resumeOnGain = false;
                abandonFocus();
            }
            updateScreenOffReceiver();
            if (listener != null) listener.onMediaStateChanged();
        }
    }

    /** The activity is going away (its tabs are about to be closed): stop everything. */
    void shutdown() {
        mainHandler.removeCallbacks(holdExpiryRunnable);
        unregisterScreenOffReceiver();
        lastPlayingAtMs.clear();
        tracker.clear();
        tabs.clear();
        owners.clear();
        geckoSessions.clear();
        artworks.clear();
        artworkIds.clear();
        resumeOnGain = false;
        abandonFocus();
        MediaPlaybackService.stop();
        listener = null;
    }

    /**
     * The app is leaving the foreground. Start the foreground service only for
     * non-private playback; stall private playback if the device is locked or
     * the screen is off.
     */
    void onAppBackgrounded() {
        if (appContext != null && isDeviceLockedOrOff(appContext)) {
            stallPrivateMedia();
        }
        if (appContext != null && tracker.anyPublicPlaying()) {
            MediaPlaybackService.startOrUpdate(appContext);
        }
    }

    private void updateScreenOffReceiver() {
        if (tracker.anyPrivatePlaying()) {
            registerScreenOffReceiver();
        } else {
            unregisterScreenOffReceiver();
        }
    }

    private void registerScreenOffReceiver() {
        if (screenOffReceiverRegistered || appContext == null) return;
        try {
            final IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                appContext.registerReceiver(screenOffReceiver, filter);
            }
            screenOffReceiverRegistered = true;
        } catch (RuntimeException e) {
            Log.w(TAG, "screen-off receiver registration failed", e);
        }
    }

    private void unregisterScreenOffReceiver() {
        if (!screenOffReceiverRegistered || appContext == null) return;
        try {
            appContext.unregisterReceiver(screenOffReceiver);
        } catch (RuntimeException ignored) {
        } finally {
            screenOffReceiverRegistered = false;
        }
    }

    private static boolean isDeviceLockedOrOff(Context ctx) {
        if (ctx == null) return false;
        try {
            final PowerManager pm = ctx.getSystemService(PowerManager.class);
            if (pm != null && !pm.isInteractive()) return true;
        } catch (RuntimeException ignored) {}
        try {
            final KeyguardManager km = ctx.getSystemService(KeyguardManager.class);
            if (km != null && km.isKeyguardLocked()) return true;
        } catch (RuntimeException ignored) {}
        return IncognitoLockController.isLocked(ctx);
    }

    // ------------------------------------------------------------------
    // For the service (public / non-private entries only)
    // ------------------------------------------------------------------

    /** What to show right now, or null if there is no non-private media to control. */
    Info describe() {
        final MediaTracker.Entry<GeckoSession> e = tracker.currentPublic();
        if (e == null) return null;
        final Tab tab = tabs.get(e.key);
        if (tab != null && tab.isPrivate) return null;
        final String pageTitle = tab == null || ErrorPages.isErrorTitle(tab.title) ? null : tab.title;
        final String host = tab == null ? null : LocalAddress.hostOf(tab.url);
        final String title = MediaTracker.displayTitle(e.title, pageTitle, host);
        final String subtitle = !isBlank(e.artist) ? e.artist.trim() : (!isBlank(host) ? host : "");
        final String album = !isBlank(e.album) ? e.album.trim() : "";
        final long f = e.features != null ? e.features : DEFAULT_FEATURES;
        final boolean canSeek = (f & MediaSession.Feature.SEEK_TO) != 0 && e.durationMs > 0L;
        final Bitmap art = artworks.get(e.key);
        final int artId = art != null && artworkIds.containsKey(e.key) ? artworkIds.get(e.key) : 0;
        final WeakReference<MainActivity> ownerRef = owners.get(e.key);
        final MainActivity owner = ownerRef != null ? ownerRef.get() : null;
        final int ownerId = (owner != null && !owner.isDestroyed()) ? owner.getWindowId() : -1;
        return new Info(title, subtitle, album, e.playing,
                (f & MediaSession.Feature.NEXT_TRACK) != 0,
                (f & MediaSession.Feature.PREVIOUS_TRACK) != 0,
                canSeek, e.durationMs, e.positionMs, e.playbackRate, e.positionUpdatedAtMs,
                art, artId, ownerId);
    }

    boolean anyPlaying() {
        return tracker.anyPublicPlaying();
    }

    void playCurrent() {
        final MediaSession ms = currentPublicGecko();
        if (ms == null) return;
        try { ms.play(); } catch (RuntimeException e) { Log.w(TAG, "play failed", e); }
    }

    void pauseCurrent() {
        resumeOnGain = false;
        pausePublicPlaying();
        if (!tracker.anyPlaying()) abandonFocus();
    }

    void stopAllPublicPlaying() {
        resumeOnGain = false;
        final MediaSession current = currentPublicGecko();
        for (MediaTracker.Entry<GeckoSession> e : tracker.playingPublicEntries()) {
            final MediaSession ms = geckoSessions.get(e.key);
            if (ms == null) continue;
            try { ms.stop(); } catch (RuntimeException ex) { Log.w(TAG, "stop failed", ex); }
        }
        if (current != null) {
            try { current.stop(); } catch (RuntimeException ex) { Log.w(TAG, "stop failed", ex); }
        }
        if (!tracker.anyPlaying()) abandonFocus();
    }

    void nextTrack() {
        final MediaSession ms = currentPublicGecko();
        if (ms == null) return;
        try { ms.nextTrack(); } catch (RuntimeException e) { Log.w(TAG, "next failed", e); }
    }

    void previousTrack() {
        final MediaSession ms = currentPublicGecko();
        if (ms == null) return;
        try { ms.previousTrack(); } catch (RuntimeException e) { Log.w(TAG, "previous failed", e); }
    }

    void seekCurrent(long positionMs) {
        final MediaSession ms = currentPublicGecko();
        if (ms == null) return;
        final double sec = Math.max(0L, positionMs) / 1000.0;
        try { ms.seekTo(sec, false); } catch (RuntimeException e) { Log.w(TAG, "seek failed", e); }
    }

    private MediaSession currentPublicGecko() {
        final MediaTracker.Entry<GeckoSession> e = tracker.currentPublic();
        return e == null ? null : geckoSessions.get(e.key);
    }

    private void pausePublicPlaying() {
        for (MediaTracker.Entry<GeckoSession> e : tracker.playingPublicEntries()) {
            final MediaSession ms = geckoSessions.get(e.key);
            if (ms == null) continue;
            try { ms.pause(); } catch (RuntimeException ex) { Log.w(TAG, "pause failed", ex); }
        }
    }

    private void pauseAllPlaying() {
        for (MediaTracker.Entry<GeckoSession> e : tracker.playingEntries()) {
            final MediaSession ms = geckoSessions.get(e.key);
            if (ms == null) continue;
            try { ms.pause(); } catch (RuntimeException ex) { Log.w(TAG, "pause failed", ex); }
        }
    }

    private void syncService() {
        if (appContext == null) return;
        if (tracker.anyPublicPlaying()) MediaPlaybackService.startOrUpdate(appContext);
        else MediaPlaybackService.updateIfRunning();   // the service decides how long to linger
    }

    // ------------------------------------------------------------------
    // Audio focus
    // ------------------------------------------------------------------

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        switch (change) {
            case AudioManager.AUDIOFOCUS_GAIN:
                haveFocus = true;
                if (resumeOnGain) {
                    resumeOnGain = false;
                    // Resume the latest eligible session; never auto-resume private audio if locked.
                    final MediaTracker.Entry<GeckoSession> e = tracker.currentPublic();
                    if (e != null) {
                        final MediaSession ms = geckoSessions.get(e.key);
                        if (ms != null) {
                            try { ms.play(); } catch (RuntimeException ex) { Log.w(TAG, "play failed", ex); }
                        }
                    } else if (!isDeviceLockedOrOff(appContext)) {
                        final MediaTracker.Entry<GeckoSession> cur = tracker.current();
                        if (cur != null) {
                            final MediaSession ms = geckoSessions.get(cur.key);
                            if (ms != null) {
                                try { ms.play(); } catch (RuntimeException ex) { Log.w(TAG, "play failed", ex); }
                            }
                        }
                    }
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS:
                // Another app took over for good (a different player started): pause, don't resume.
                haveFocus = false;
                resumeOnGain = false;
                pauseAllPlaying();
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                // A call or similar: pause now, carry on when focus comes back.
                haveFocus = false;
                resumeOnGain = resumeOnGain || tracker.anyPlaying();
                pauseAllPlaying();
                break;
            default:
                // AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK: the system lowers our volume by itself.
                break;
        }
    };

    private void requestFocus() {
        if (haveFocus || appContext == null) return;
        try {
            if (audioManager == null) {
                audioManager = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
            }
            if (audioManager == null) return;
            if (focusRequest == null) {
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_UNKNOWN)
                                .build())
                        .setOnAudioFocusChangeListener(focusListener, mainHandler)
                        .build();
            }
            // If this is refused (e.g. during a call) we simply keep playing; no loss events follow.
            haveFocus = audioManager.requestAudioFocus(focusRequest)
                    == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        } catch (RuntimeException e) {
            Log.w(TAG, "audio focus request failed", e);
        }
    }

    private void abandonFocus() {
        if (audioManager != null && focusRequest != null) {
            try { audioManager.abandonAudioFocusRequest(focusRequest); }
            catch (RuntimeException e) { Log.w(TAG, "abandon audio focus failed", e); }
        }
        haveFocus = false;
        resumeOnGain = false;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
