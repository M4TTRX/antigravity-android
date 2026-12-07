package com.agy.gateway.handlers;

import android.app.SearchManager;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Log;
import android.view.KeyEvent;

import com.agy.phone.AgyNotificationListenerService;
import com.agy.util.SensitiveDataRedactor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

/**
 * Gateway handler for MediaSession status/transport control, AudioManager media-key
 * fallbacks, and MediaStore search-to-play intents.
 */
public final class MediaControlHandler {

    private static final String TAG = "MediaControlHandler";
    private static final String PKG_SPOTIFY = "com.spotify.music";
    private static final String PKG_YTMUSIC = "com.google.android.apps.youtube.music";
    private static final String FOCUS_UNSTRUCTURED = "vnd.android.cursor.item/*";

    private final Context context;

    public MediaControlHandler(Context context) {
        Context appCtx = context != null ? context.getApplicationContext() : null;
        this.context = appCtx != null ? appCtx : context;
    }

    public JSONObject handleMediaStatus(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        try {
            boolean listenerEnabled = PhonePermissionHelper.isNotificationListenerEnabled(context);
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            boolean musicActive = am != null && am.isMusicActive();

            MediaSessionManager msm =
                    (MediaSessionManager) context.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (!listenerEnabled || msm == null) {
                return buildAudioManagerFallbackStatus(listenerEnabled, musicActive, null);
            }

            List<MediaController> controllers;
            try {
                ComponentName listenerComp = AgyNotificationListenerService.getComponentName(context);
                controllers = msm.getActiveSessions(listenerComp);
            } catch (SecurityException se) {
                Log.w(TAG, "media_status: getActiveSessions denied", se);
                return buildAudioManagerFallbackStatus(listenerEnabled, musicActive, "security_exception");
            }

            PackageManager pm = context.getPackageManager();
            JSONArray sessionsArr = new JSONArray();
            JSONObject primarySummary = null;
            if (controllers != null) {
                for (MediaController controller : controllers) {
                    if (controller == null) {
                        continue;
                    }
                    try {
                        JSONObject sessionJson = serializeController(pm, controller);
                        sessionsArr.put(sessionJson);
                        if (primarySummary == null
                                || (!primarySummary.optBoolean("is_active_playback", false)
                                && sessionJson.optBoolean("is_active_playback", false))) {
                            primarySummary = sessionJson;
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "media_status: skipping controller after error", e);
                    }
                }
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("mode", "media_session");
            resp.put("notification_listener_enabled", true);
            resp.put("music_active", musicActive);
            resp.put("active", primarySummary != null && primarySummary.optBoolean("is_active_playback", false));
            resp.put("count", sessionsArr.length());
            if (primarySummary != null) {
                resp.put("package", primarySummary.optString("package", ""));
                resp.put("app_label", primarySummary.optString("app_label", ""));
                resp.put("state", primarySummary.optString("state", "none"));
                resp.put("position_ms", primarySummary.optLong("position_ms", -1L));
                resp.put("title", primarySummary.optString("title", ""));
                resp.put("artist", primarySummary.optString("artist", ""));
                resp.put("album", primarySummary.optString("album", ""));
                resp.put("duration_ms", primarySummary.optLong("duration_ms", 0L));
                resp.put("actions", primarySummary.optJSONArray("actions"));
            } else {
                resp.put("state", "none");
            }
            resp.put("sessions", sessionsArr);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "media_status failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleMediaControl(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String rawAction = optTrimmedString(req, "action").toLowerCase(Locale.US);
            if (rawAction.isEmpty()) {
                return errorResponse("'action' is required");
            }
            String action = canonicalControlAction(rawAction);
            if (action == null) {
                return errorResponse("invalid 'action': " + rawAction);
            }

            Long seekPositionMs = null;
            if ("seek".equals(action)) {
                seekPositionMs = req.has("position_ms")
                        ? parseLongField(req, "position_ms")
                        : parseLongField(req, "position");
                if (seekPositionMs == null || seekPositionMs.longValue() < 0L) {
                    return errorResponse("'position_ms' >= 0 is required for seek");
                }
            }

            Long seekDeltaMs = null;
            if ("seek_by".equals(action)) {
                seekDeltaMs = req.has("delta_ms")
                        ? parseLongField(req, "delta_ms")
                        : parseLongField(req, "offset_ms");
                if (seekDeltaMs == null) {
                    return errorResponse("'delta_ms' (or 'offset_ms') is required for seek_by");
                }
            }

            String targetPkg = firstNonEmpty(
                    optTrimmedString(req, "package"),
                    optTrimmedString(req, "target"));

            boolean listenerEnabled = PhonePermissionHelper.isNotificationListenerEnabled(context);
            boolean listenerAccessDenied = false;
            List<MediaController> controllers = null;
            MediaSessionManager msm =
                    (MediaSessionManager) context.getSystemService(Context.MEDIA_SESSION_SERVICE);
            if (listenerEnabled && msm != null) {
                try {
                    ComponentName listenerComp = AgyNotificationListenerService.getComponentName(context);
                    controllers = msm.getActiveSessions(listenerComp);
                } catch (SecurityException se) {
                    Log.w(TAG, "media_control: getActiveSessions denied", se);
                    listenerAccessDenied = true;
                }
            }

            PackageManager pm = context.getPackageManager();
            if (controllers != null && !controllers.isEmpty()) {
                MediaController selected = selectTargetController(pm, controllers, targetPkg);
                if (selected == null) {
                    return errorResponse("no active media session for package: " + targetPkg);
                }
                return dispatchViaMediaController(selected, pm, action, seekPositionMs, seekDeltaMs);
            }

            if ("seek".equals(action) || "seek_by".equals(action) || "restart".equals(action)) {
                if (!listenerEnabled || listenerAccessDenied) {
                    return PhonePermissionHelper.permissionRequiredResponse(
                            context, "notification_listener", "media_control", true);
                }
                return errorResponse("no active media session");
            }

            return dispatchViaMediaKeyFallback(action);
        } catch (Exception e) {
            Log.w(TAG, "media_control failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleMediaPlaySearch(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String query = optTrimmedString(req, "query");
            if (query.isEmpty()) {
                return errorResponse("'query' is required");
            }

            String appRaw = firstNonEmpty(
                    optTrimmedString(req, "app"),
                    optTrimmedString(req, "package"));
            String targetPackage;
            String canonicalApp;
            if (appRaw.isEmpty() || "auto".equalsIgnoreCase(appRaw)) {
                targetPackage = null;
                canonicalApp = "auto";
            } else {
                String appLower = appRaw.toLowerCase(Locale.US);
                if ("spotify".equals(appLower)) {
                    targetPackage = PKG_SPOTIFY;
                    canonicalApp = "spotify";
                } else if ("ytmusic".equals(appLower)
                        || "youtube_music".equals(appLower)
                        || "youtubemusic".equals(appLower)
                        || "yt_music".equals(appLower)) {
                    targetPackage = PKG_YTMUSIC;
                    canonicalApp = "ytmusic";
                } else if (appRaw.indexOf('.') >= 0) {
                    targetPackage = appRaw;
                    canonicalApp = appRaw;
                } else {
                    return errorResponse("invalid 'app': expected 'auto', 'spotify', 'ytmusic', or package name");
                }
            }

            String focusRaw = optTrimmedString(req, "focus").toLowerCase(Locale.US);
            if (focusRaw.isEmpty()) {
                focusRaw = "any";
            }
            String focusMime;
            String canonicalFocus;
            String extraKey = null;
            switch (focusRaw) {
                case "any":
                    focusMime = FOCUS_UNSTRUCTURED;
                    canonicalFocus = "any";
                    break;
                case "artist":
                    focusMime = MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE;
                    canonicalFocus = "artist";
                    extraKey = MediaStore.EXTRA_MEDIA_ARTIST;
                    break;
                case "album":
                    focusMime = MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE;
                    canonicalFocus = "album";
                    extraKey = MediaStore.EXTRA_MEDIA_ALBUM;
                    break;
                case "title":
                case "song":
                case "track":
                    focusMime = MediaStore.Audio.Media.ENTRY_CONTENT_TYPE;
                    canonicalFocus = "title";
                    extraKey = MediaStore.EXTRA_MEDIA_TITLE;
                    break;
                case "playlist":
                    focusMime = playlistEntryContentType();
                    canonicalFocus = "playlist";
                    extraKey = playlistMediaExtraKey();
                    break;
                default:
                    return errorResponse("invalid 'focus': expected 'any', 'artist', 'album', 'title', or 'playlist'");
            }

            Intent intent = new Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH);
            intent.putExtra(SearchManager.QUERY, query);
            intent.putExtra(MediaStore.EXTRA_MEDIA_FOCUS, focusMime);
            if (extraKey != null) {
                intent.putExtra(extraKey, query);
            }
            if (targetPackage != null) {
                intent.setPackage(targetPackage);
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            try {
                context.startActivity(intent);
            } catch (ActivityNotFoundException e) {
                Log.w(TAG, "media_play_search: no media app found for target=" + canonicalApp, e);
                return errorResponse(targetPackage != null
                        ? ("media app not available for play search: " + targetPackage)
                        : "no media app available for play search");
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", "media_play_search");
            resp.put("query", query);
            resp.put("focus", canonicalFocus);
            resp.put("app", canonicalApp);
            if (targetPackage != null) {
                resp.put("package", targetPackage);
            }
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "media_play_search failed", e);
            return errorResponse(e);
        }
    }

    private JSONObject dispatchViaMediaController(
            MediaController controller,
            PackageManager pm,
            String action,
            Long seekPositionMs,
            Long seekDeltaMs) throws Exception {
        MediaController.TransportControls tc = controller.getTransportControls();
        if (tc == null) {
            return errorResponse("media transport controls unavailable");
        }

        String pkg = controller.getPackageName() != null ? controller.getPackageName() : "";
        String appLabel = resolveAppLabel(pm, pkg);
        PlaybackState pb = controller.getPlaybackState();
        MediaMetadata metadata = controller.getMetadata();
        long durationMs = extractDurationMs(metadata);

        long resultingPositionMs = -1L;
        switch (action) {
            case "play":
                tc.play();
                break;
            case "pause":
                tc.pause();
                break;
            case "play_pause": {
                int st = pb != null ? pb.getState() : PlaybackState.STATE_NONE;
                if (st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING) {
                    tc.pause();
                } else {
                    tc.play();
                }
                break;
            }
            case "stop":
                tc.stop();
                break;
            case "next":
                tc.skipToNext();
                break;
            case "previous":
                tc.skipToPrevious();
                break;
            case "restart":
                resultingPositionMs = 0L;
                tc.seekTo(0L);
                tc.play();
                break;
            case "seek":
                resultingPositionMs = Math.max(0L, seekPositionMs.longValue());
                tc.seekTo(resultingPositionMs);
                break;
            case "seek_by": {
                long curPos = resolveCurrentPositionMs(pb, durationMs);
                long basePos = curPos >= 0L ? curPos : 0L;
                resultingPositionMs = Math.max(0L, basePos + seekDeltaMs.longValue());
                tc.seekTo(resultingPositionMs);
                break;
            }
            default:
                return errorResponse("unsupported action: " + action);
        }

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("mode", "media_session");
        resp.put("action", action);
        resp.put("package", pkg);
        resp.put("app_label", appLabel);
        if (resultingPositionMs >= 0L) {
            resp.put("position_ms", resultingPositionMs);
        }
        if (seekDeltaMs != null) {
            resp.put("delta_ms", seekDeltaMs.longValue());
        }
        return resp;
    }

    private JSONObject dispatchViaMediaKeyFallback(String action) throws Exception {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return errorResponse("AudioManager unavailable");
        }
        int keyCode;
        switch (action) {
            case "play":
                keyCode = KeyEvent.KEYCODE_MEDIA_PLAY;
                break;
            case "pause":
                keyCode = KeyEvent.KEYCODE_MEDIA_PAUSE;
                break;
            case "play_pause":
                keyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
                break;
            case "stop":
                keyCode = KeyEvent.KEYCODE_MEDIA_STOP;
                break;
            case "next":
                keyCode = KeyEvent.KEYCODE_MEDIA_NEXT;
                break;
            case "previous":
                keyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS;
                break;
            default:
                return errorResponse("media key fallback unsupported for action: " + action);
        }

        long now = SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));

        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("mode", "media_key_fallback");
        resp.put("action", action);
        resp.put("keycode", keyCode);
        return resp;
    }

    private static MediaController selectTargetController(
            PackageManager pm, List<MediaController> controllers, String targetPkg) {
        if (controllers == null || controllers.isEmpty()) {
            return null;
        }
        if (targetPkg == null || targetPkg.isEmpty()) {
            for (MediaController mc : controllers) {
                if (mc != null && isActivePlaybackState(mc.getPlaybackState())) {
                    return mc;
                }
            }
            for (MediaController mc : controllers) {
                if (mc != null) {
                    return mc;
                }
            }
            return null;
        }

        // 1. Exact package match (prefer active session)
        MediaController exactFallback = null;
        for (MediaController mc : controllers) {
            if (mc == null || mc.getPackageName() == null) {
                continue;
            }
            if (mc.getPackageName().equalsIgnoreCase(targetPkg)) {
                if (isActivePlaybackState(mc.getPlaybackState())) {
                    return mc;
                }
                if (exactFallback == null) {
                    exactFallback = mc;
                }
            }
        }
        if (exactFallback != null) {
            return exactFallback;
        }

        // 2. App label or substring match
        MediaController fuzzyFallback = null;
        for (MediaController mc : controllers) {
            if (mc == null) {
                continue;
            }
            String pkg = mc.getPackageName() != null ? mc.getPackageName() : "";
            String label = resolveAppLabel(pm, pkg);
            if (label.equalsIgnoreCase(targetPkg)
                    || containsIgnoreCase(pkg, targetPkg)
                    || containsIgnoreCase(label, targetPkg)) {
                if (isActivePlaybackState(mc.getPlaybackState())) {
                    return mc;
                }
                if (fuzzyFallback == null) {
                    fuzzyFallback = mc;
                }
            }
        }
        return fuzzyFallback;
    }

    private static JSONObject serializeController(PackageManager pm, MediaController controller) throws Exception {
        String pkg = controller.getPackageName() != null ? controller.getPackageName() : "";
        String appLabel = resolveAppLabel(pm, pkg);
        PlaybackState pb = controller.getPlaybackState();
        MediaMetadata metadata = controller.getMetadata();

        long durationMs = extractDurationMs(metadata);
        long positionMs = resolveCurrentPositionMs(pb, durationMs);
        String state = mapPlaybackState(pb);
        boolean activePlayback = isActivePlaybackState(pb);

        String title = firstNonEmpty(
                readMetadataText(metadata, MediaMetadata.METADATA_KEY_TITLE),
                readMetadataText(metadata, MediaMetadata.METADATA_KEY_DISPLAY_TITLE));
        String artist = firstNonEmpty(
                readMetadataText(metadata, MediaMetadata.METADATA_KEY_ARTIST),
                readMetadataText(metadata, MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                readMetadataText(metadata, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE));
        String album = readMetadataText(metadata, MediaMetadata.METADATA_KEY_ALBUM);

        JSONObject item = new JSONObject();
        item.put("package", pkg);
        item.put("app_label", appLabel);
        item.put("state", state);
        item.put("is_active_playback", activePlayback);
        item.put("position_ms", positionMs);
        item.put("title", title);
        item.put("artist", artist);
        item.put("album", album);
        item.put("duration_ms", durationMs);
        item.put("actions", mapSupportedActions(pb));
        return item;
    }

    private static JSONObject buildAudioManagerFallbackStatus(
            boolean listenerEnabled, boolean musicActive, String reason) throws Exception {
        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("mode", "audio_manager_fallback");
        resp.put("notification_listener_enabled", listenerEnabled);
        resp.put("music_active", musicActive);
        resp.put("active", musicActive);
        if (reason != null && !reason.isEmpty()) {
            resp.put("reason", reason);
        }
        resp.put("sessions", new JSONArray());
        return resp;
    }

    private static JSONArray mapSupportedActions(PlaybackState pb) {
        JSONArray arr = new JSONArray();
        if (pb == null) {
            return arr;
        }
        long mask = pb.getActions();
        if ((mask & PlaybackState.ACTION_PLAY) != 0L) arr.put("play");
        if ((mask & PlaybackState.ACTION_PAUSE) != 0L) arr.put("pause");
        if ((mask & PlaybackState.ACTION_PLAY_PAUSE) != 0L) arr.put("play_pause");
        if ((mask & PlaybackState.ACTION_STOP) != 0L) arr.put("stop");
        if ((mask & PlaybackState.ACTION_SKIP_TO_NEXT) != 0L) arr.put("next");
        if ((mask & PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0L) arr.put("previous");
        if ((mask & PlaybackState.ACTION_SEEK_TO) != 0L) arr.put("seek");
        if ((mask & PlaybackState.ACTION_FAST_FORWARD) != 0L) arr.put("fast_forward");
        if ((mask & PlaybackState.ACTION_REWIND) != 0L) arr.put("rewind");
        return arr;
    }

    private static boolean isActivePlaybackState(PlaybackState pb) {
        if (pb == null) {
            return false;
        }
        switch (pb.getState()) {
            case PlaybackState.STATE_PLAYING:
            case PlaybackState.STATE_BUFFERING:
            case PlaybackState.STATE_CONNECTING:
            case PlaybackState.STATE_FAST_FORWARDING:
            case PlaybackState.STATE_REWINDING:
            case PlaybackState.STATE_SKIPPING_TO_NEXT:
            case PlaybackState.STATE_SKIPPING_TO_PREVIOUS:
            case PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM:
                return true;
            default:
                return false;
        }
    }

    private static String mapPlaybackState(PlaybackState pb) {
        if (pb == null) {
            return "none";
        }
        switch (pb.getState()) {
            case PlaybackState.STATE_PLAYING:
                return "playing";
            case PlaybackState.STATE_PAUSED:
                return "paused";
            case PlaybackState.STATE_STOPPED:
                return "stopped";
            case PlaybackState.STATE_BUFFERING:
                return "buffering";
            case PlaybackState.STATE_CONNECTING:
                return "connecting";
            case PlaybackState.STATE_FAST_FORWARDING:
                return "fast_forwarding";
            case PlaybackState.STATE_REWINDING:
                return "rewinding";
            case PlaybackState.STATE_SKIPPING_TO_NEXT:
                return "skipping_to_next";
            case PlaybackState.STATE_SKIPPING_TO_PREVIOUS:
                return "skipping_to_previous";
            case PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM:
                return "skipping_to_queue_item";
            case PlaybackState.STATE_ERROR:
                return "error";
            case PlaybackState.STATE_NONE:
            default:
                return "none";
        }
    }

    private static long extractDurationMs(MediaMetadata metadata) {
        if (metadata == null || !metadata.containsKey(MediaMetadata.METADATA_KEY_DURATION)) {
            return 0L;
        }
        long dur = metadata.getLong(MediaMetadata.METADATA_KEY_DURATION);
        return dur > 0L ? dur : 0L;
    }

    private static long resolveCurrentPositionMs(PlaybackState pb, long durationMs) {
        if (pb == null) {
            return -1L;
        }
        long pos = pb.getPosition();
        if (pos == PlaybackState.PLAYBACK_POSITION_UNKNOWN || pos < 0L) {
            return -1L;
        }
        if (pb.getState() == PlaybackState.STATE_PLAYING && pb.getLastPositionUpdateTime() > 0L) {
            long elapsed = SystemClock.elapsedRealtime() - pb.getLastPositionUpdateTime();
            if (elapsed > 0L) {
                float speed = pb.getPlaybackSpeed();
                if (speed <= 0f) {
                    speed = 1.0f;
                }
                pos += (long) (elapsed * speed);
            }
        }
        if (durationMs > 0L && pos > durationMs) {
            pos = durationMs;
        }
        return Math.max(0L, pos);
    }

    private static String readMetadataText(MediaMetadata metadata, String key) {
        if (metadata == null || key == null) {
            return "";
        }
        CharSequence cs = metadata.getText(key);
        String raw = cs != null ? cs.toString() : metadata.getString(key);
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return "";
        }
        String redacted = SensitiveDataRedactor.redactLine(trimmed);
        return redacted != null ? redacted : "";
    }

    private static String resolveAppLabel(PackageManager pm, String pkg) {
        if (pm == null || pkg == null || pkg.isEmpty()) {
            return pkg != null ? pkg : "";
        }
        try {
            ApplicationInfo info = getApplicationInfoCompat(pm, pkg);
            if (info != null) {
                CharSequence label = pm.getApplicationLabel(info);
                if (label != null && !label.toString().trim().isEmpty()) {
                    return label.toString().trim();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed resolving app label for package=" + pkg, e);
        }
        return pkg;
    }

    @SuppressWarnings("deprecation")
    private static ApplicationInfo getApplicationInfoCompat(PackageManager pm, String pkg)
            throws PackageManager.NameNotFoundException {
        if (Build.VERSION.SDK_INT >= 33) {
            return pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0L));
        }
        return pm.getApplicationInfo(pkg, 0);
    }

    @SuppressWarnings("deprecation")
    private static String playlistEntryContentType() {
        return MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE;
    }

    @SuppressWarnings("deprecation")
    private static String playlistMediaExtraKey() {
        return MediaStore.EXTRA_MEDIA_PLAYLIST;
    }

    private static String canonicalControlAction(String raw) {
        switch (raw) {
            case "play":
                return "play";
            case "pause":
                return "pause";
            case "play_pause":
            case "playpause":
            case "toggle":
                return "play_pause";
            case "stop":
                return "stop";
            case "next":
            case "skip_next":
            case "skip":
                return "next";
            case "previous":
            case "prev":
            case "skip_previous":
            case "back":
                return "previous";
            case "restart":
                return "restart";
            case "seek":
            case "seek_to":
                return "seek";
            case "seek_by":
            case "seekby":
                return "seek_by";
            default:
                return null;
        }
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        if (haystack == null || needle == null || needle.isEmpty()) {
            return false;
        }
        int nLen = needle.length();
        int limit = haystack.length() - nLen;
        for (int i = 0; i <= limit; i++) {
            if (haystack.regionMatches(true, i, needle, 0, nLen)) {
                return true;
            }
        }
        return false;
    }

    private static String firstNonEmpty(String... values) {
        for (String val : values) {
            if (val != null && !val.isEmpty()) {
                return val;
            }
        }
        return "";
    }

    private static Long parseLongField(JSONObject obj, String key) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) {
            return null;
        }
        Object raw = obj.opt(key);
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte) {
            return ((Number) raw).longValue();
        }
        if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.floor(d)
                    || d < Long.MIN_VALUE || d > Long.MAX_VALUE) {
                return null;
            }
            return (long) d;
        }
        if (raw instanceof String) {
            try {
                return Long.parseLong(((String) raw).trim());
            } catch (NumberFormatException e) {
                Log.w(TAG, "Invalid long value for '" + key + "'", e);
                return null;
            }
        }
        return null;
    }

    private static String optTrimmedString(JSONObject obj, String key) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) {
            return "";
        }
        String val = obj.optString(key, "");
        return val != null ? val.trim() : "";
    }

    private static JSONObject errorResponse(Exception e) {
        String msg = e.getMessage();
        return errorResponse((msg != null && !msg.trim().isEmpty()) ? msg : e.getClass().getSimpleName());
    }

    private static JSONObject errorResponse(String message) {
        JSONObject resp = new JSONObject();
        try {
            resp.put("ok", false);
            resp.put("error", message != null ? message : "unknown error");
        } catch (Exception e) {
            Log.w(TAG, "Failed constructing error response JSON", e);
        }
        return resp;
    }
}
