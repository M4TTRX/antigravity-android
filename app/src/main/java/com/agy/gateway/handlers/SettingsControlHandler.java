package com.agy.gateway.handlers;

import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import com.agy.runtime.TorchReceiver;
import com.agy.shell.RootBridge;
import com.agy.shell.ShizukuBridge;

import org.json.JSONObject;

import java.util.Locale;

/**
 * Gateway handler for device settings, torch, volume, brightness, auto-rotate,
 * Do Not Disturb, settings page navigation, and allowlisted elevated radio/mode toggles.
 */
public final class SettingsControlHandler {

    private static final String TAG = "SettingsControlHandler";
    private static final String PANEL_INTERNET_CONNECTIVITY =
            "android.settings.panel.action.INTERNET_CONNECTIVITY";
    private static final String PANEL_VOLUME =
            "android.settings.panel.action.VOLUME";

    private final Context context;
    private final RootBridge rootBridge;
    private final ShizukuBridge shizukuBridge;

    private volatile boolean torchEnabled = false;
    private volatile boolean flashCameraResolved = false;
    private volatile String primaryFlashCameraId = null;
    private CameraManager cameraManager;
    private CameraManager.TorchCallback torchCallback;

    public SettingsControlHandler(Context context, RootBridge rootBridge, ShizukuBridge shizukuBridge) {
        Context appCtx = context != null ? context.getApplicationContext() : null;
        this.context = appCtx != null ? appCtx : context;
        this.rootBridge = rootBridge;
        this.shizukuBridge = shizukuBridge;
        registerTorchCallbackBestEffort();
    }

    private void registerTorchCallbackBestEffort() {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }
        try {
            final CameraManager cm = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            if (cm == null) {
                return;
            }
            Looper mainLooper = Looper.getMainLooper();
            Handler handler = mainLooper != null ? new Handler(mainLooper) : null;
            CameraManager.TorchCallback cb = new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeChanged(String cameraId, boolean enabled) {
                    if (isPrimaryFlashCamera(cm, cameraId)) {
                        torchEnabled = enabled;
                    }
                }

                @Override
                public void onTorchModeUnavailable(String cameraId) {
                    if (isPrimaryFlashCamera(cm, cameraId)) {
                        torchEnabled = false;
                    }
                }
            };
            cm.registerTorchCallback(cb, handler);
            this.cameraManager = cm;
            this.torchCallback = cb;
        } catch (Exception e) {
            Log.w(TAG, "Failed to register CameraManager.TorchCallback", e);
        }
    }

    private boolean isPrimaryFlashCamera(CameraManager cm, String cameraId) {
        if (cameraId == null) {
            return false;
        }
        if (!flashCameraResolved) {
            resolvePrimaryFlashCamera(cm);
        }
        return cameraId.equals(primaryFlashCameraId);
    }

    private synchronized void resolvePrimaryFlashCamera(CameraManager cm) {
        if (flashCameraResolved) {
            return;
        }
        try {
            String[] ids = cm.getCameraIdList();
            for (String id : ids) {
                try {
                    CameraCharacteristics chars = cm.getCameraCharacteristics(id);
                    Boolean flashAvailable = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                    if (flashAvailable != null && flashAvailable) {
                        primaryFlashCameraId = id;
                        break;
                    }
                } catch (Exception e) {
                    Log.w(TAG, "Failed reading camera characteristics for id=" + id, e);
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed listing cameras for torch callback", e);
        } finally {
            flashCameraResolved = true;
        }
    }

    public void release() {
        if (cameraManager != null && torchCallback != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                cameraManager.unregisterTorchCallback(torchCallback);
            } catch (Exception e) {
                Log.w(TAG, "Failed to unregister CameraManager.TorchCallback", e);
            }
        }
        torchCallback = null;
    }

    public JSONObject handleTorch(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            boolean nextState;
            String stateRaw = optTrimmedString(req, "state").toLowerCase(Locale.US);
            if (!stateRaw.isEmpty()) {
                if ("on".equals(stateRaw)) {
                    nextState = true;
                } else if ("off".equals(stateRaw)) {
                    nextState = false;
                } else if ("toggle".equals(stateRaw)) {
                    nextState = !torchEnabled;
                } else {
                    return errorResponse("invalid 'state': expected 'on', 'off', or 'toggle'");
                }
            } else if (req.has("enabled") && !req.isNull("enabled")) {
                Boolean enabledVal = parseBooleanField(req, "enabled");
                if (enabledVal == null) {
                    return errorResponse("invalid 'enabled': expected boolean");
                }
                nextState = enabledVal.booleanValue();
            } else {
                nextState = !torchEnabled;
            }

            torchEnabled = nextState;
            TorchReceiver.setTorchMode(context, nextState);

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("enabled", nextState);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "torch failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleVolumeGet(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return errorResponse("AudioManager unavailable");
            }

            String streamRaw = optTrimmedString(req, "stream").toLowerCase(Locale.US);
            if (streamRaw.isEmpty()) {
                streamRaw = "all";
            }

            String ringerMode = mapRingerMode(am.getRingerMode());

            if ("all".equals(streamRaw)) {
                JSONObject streams = new JSONObject();
                streams.put("music", buildStreamVolumeJson(am, AudioManager.STREAM_MUSIC));
                streams.put("ring", buildStreamVolumeJson(am, AudioManager.STREAM_RING));
                streams.put("alarm", buildStreamVolumeJson(am, AudioManager.STREAM_ALARM));
                streams.put("notification", buildStreamVolumeJson(am, AudioManager.STREAM_NOTIFICATION));
                streams.put("call", buildStreamVolumeJson(am, AudioManager.STREAM_VOICE_CALL));

                JSONObject resp = new JSONObject();
                resp.put("ok", true);
                resp.put("stream", "all");
                resp.put("streams", streams);
                resp.put("ringer_mode", ringerMode);
                return resp;
            }

            String canonical = canonicalStreamName(streamRaw);
            Integer streamType = resolveAudioStream(canonical);
            if (streamType == null) {
                return errorResponse("invalid 'stream': " + streamRaw);
            }

            JSONObject single = buildStreamVolumeJson(am, streamType.intValue());
            JSONObject streams = new JSONObject();
            streams.put(canonical, single);

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("stream", canonical);
            resp.put("current", single.getInt("current"));
            resp.put("max", single.getInt("max"));
            resp.put("percent", single.getInt("percent"));
            if (single.has("muted")) {
                resp.put("muted", single.getBoolean("muted"));
            }
            resp.put("ringer_mode", ringerMode);
            resp.put("streams", streams);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "volume_get failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleVolumeSet(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return errorResponse("AudioManager unavailable");
            }

            String streamRaw = optTrimmedString(req, "stream").toLowerCase(Locale.US);
            if (streamRaw.isEmpty()) {
                streamRaw = "music";
            }
            String canonical = canonicalStreamName(streamRaw);
            Integer streamTypeObj = resolveAudioStream(canonical);
            if (streamTypeObj == null) {
                return errorResponse("invalid 'stream': " + streamRaw);
            }
            int streamType = streamTypeObj.intValue();

            Double percentVal = null;
            if (req.has("percent") && !req.isNull("percent")) {
                percentVal = parseNumberField(req, "percent");
                if (percentVal == null) {
                    return errorResponse("invalid 'percent' value");
                }
            }

            Double deltaVal = null;
            if (req.has("delta") && !req.isNull("delta")) {
                deltaVal = parseNumberField(req, "delta");
                if (deltaVal == null) {
                    return errorResponse("invalid 'delta' value");
                }
            }

            if (percentVal != null && deltaVal != null) {
                return errorResponse("specify either 'percent' or 'delta', not both");
            }

            Boolean muteVal = null;
            if (req.has("mute") && !req.isNull("mute")) {
                muteVal = parseBooleanField(req, "mute");
                if (muteVal == null) {
                    return errorResponse("invalid 'mute': expected boolean");
                }
            }

            Integer targetRingerMode = null;
            if (req.has("ringer_mode") && !req.isNull("ringer_mode")) {
                String rmRaw = optTrimmedString(req, "ringer_mode").toLowerCase(Locale.US);
                if (rmRaw.isEmpty()) {
                    return errorResponse("invalid 'ringer_mode': expected 'normal', 'vibrate', or 'silent'");
                }
                targetRingerMode = resolveRingerMode(rmRaw);
                if (targetRingerMode == null) {
                    return errorResponse("invalid 'ringer_mode': " + rmRaw);
                }
            }

            if (percentVal == null && deltaVal == null && muteVal == null && targetRingerMode == null) {
                return errorResponse("at least one of 'percent', 'delta', 'mute', or 'ringer_mode' is required");
            }

            if (targetRingerMode != null
                    && targetRingerMode.intValue() == AudioManager.RINGER_MODE_SILENT
                    && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    && !PhonePermissionHelper.hasDndAccess(context)) {
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, null, Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, false);
            }

            try {
                if (targetRingerMode != null) {
                    am.setRingerMode(targetRingerMode.intValue());
                }

                if (Boolean.FALSE.equals(muteVal)) {
                    applyStreamMute(am, streamType, false);
                }

                if (percentVal != null) {
                    int max = am.getStreamMaxVolume(streamType);
                    double clampedPct = Math.max(0.0, Math.min(100.0, percentVal.doubleValue()));
                    int targetVol = max > 0
                            ? clamp((int) Math.round((clampedPct * max) / 100.0), 0, max)
                            : 0;
                    am.setStreamVolume(streamType, targetVol, 0);
                } else if (deltaVal != null) {
                    int max = am.getStreamMaxVolume(streamType);
                    int cur = am.getStreamVolume(streamType);
                    int curPct = computePercent(cur, max);
                    double clampedDelta = Math.max(-100.0, Math.min(100.0, deltaVal.doubleValue()));
                    double targetPct = Math.max(0.0, Math.min(100.0, curPct + clampedDelta));
                    int targetVol = max > 0
                            ? clamp((int) Math.round((targetPct * max) / 100.0), 0, max)
                            : 0;
                    if (clampedDelta > 0.0 && targetVol == cur && cur < max) {
                        targetVol = cur + 1;
                    } else if (clampedDelta < 0.0 && targetVol == cur && cur > 0) {
                        targetVol = cur - 1;
                    }
                    am.setStreamVolume(streamType, targetVol, 0);
                }

                if (Boolean.TRUE.equals(muteVal)) {
                    applyStreamMute(am, streamType, true);
                }
            } catch (SecurityException se) {
                Log.w(TAG, "volume_set denied by DND policy", se);
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, null, Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, false);
            }

            JSONObject updated = buildStreamVolumeJson(am, streamType);
            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("stream", canonical);
            resp.put("current", updated.getInt("current"));
            resp.put("max", updated.getInt("max"));
            resp.put("percent", updated.getInt("percent"));
            if (updated.has("muted")) {
                resp.put("muted", updated.getBoolean("muted"));
            }
            resp.put("ringer_mode", mapRingerMode(am.getRingerMode()));
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "volume_set failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleBrightnessGet() {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        try {
            ContentResolver cr = context.getContentResolver();
            if (cr == null) {
                return errorResponse("ContentResolver unavailable");
            }
            int raw = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128);
            int mode = Settings.System.getInt(
                    cr,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            boolean isAuto = (mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC);
            int pct = computePercent(clamp(raw, 0, 255), 255);

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("percent", pct);
            resp.put("raw", raw);
            resp.put("auto", isAuto);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "brightness_get failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleBrightnessSet(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        if (!PhonePermissionHelper.canWriteSettings(context)) {
            return PhonePermissionHelper.permissionRequiredResponse(
                    context, null, Settings.ACTION_MANAGE_WRITE_SETTINGS, false);
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            Boolean autoVal = null;
            if (req.has("auto") && !req.isNull("auto")) {
                autoVal = parseBooleanField(req, "auto");
                if (autoVal == null) {
                    return errorResponse("invalid 'auto': expected boolean");
                }
            }

            Double percentVal = null;
            if (req.has("percent") && !req.isNull("percent")) {
                percentVal = parseNumberField(req, "percent");
                if (percentVal == null) {
                    return errorResponse("invalid 'percent' value");
                }
            }

            if (autoVal == null && percentVal == null) {
                return errorResponse("at least one of 'percent' or 'auto' is required");
            }

            ContentResolver cr = context.getContentResolver();
            if (cr == null) {
                return errorResponse("ContentResolver unavailable");
            }

            try {
                if (autoVal != null) {
                    int mode = autoVal.booleanValue()
                            ? Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                            : Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL;
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, mode);
                }
                if (percentVal != null) {
                    double clampedPct = Math.max(0.0, Math.min(100.0, percentVal.doubleValue()));
                    int raw = clamp((int) Math.round((clampedPct * 255.0) / 100.0), 0, 255);
                    Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, raw);
                }
            } catch (SecurityException se) {
                Log.w(TAG, "brightness_set WRITE_SETTINGS denied", se);
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, null, Settings.ACTION_MANAGE_WRITE_SETTINGS, false);
            }

            int resultRaw = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128);
            int resultMode = Settings.System.getInt(
                    cr,
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            boolean resultAuto = (resultMode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC);
            int resultPct = computePercent(clamp(resultRaw, 0, 255), 255);

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("percent", resultPct);
            resp.put("raw", resultRaw);
            resp.put("auto", resultAuto);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "brightness_set failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleAutorotateGet() {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        try {
            ContentResolver cr = context.getContentResolver();
            if (cr == null) {
                return errorResponse("ContentResolver unavailable");
            }
            int val = Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0);
            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("enabled", val == 1);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "autorotate_get failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleAutorotateSet(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        if (!PhonePermissionHelper.canWriteSettings(context)) {
            return PhonePermissionHelper.permissionRequiredResponse(
                    context, null, Settings.ACTION_MANAGE_WRITE_SETTINGS, false);
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            ContentResolver cr = context.getContentResolver();
            if (cr == null) {
                return errorResponse("ContentResolver unavailable");
            }

            boolean targetEnabled;
            if (req.has("enabled") && !req.isNull("enabled")) {
                Boolean enabledVal = parseBooleanField(req, "enabled");
                if (enabledVal == null) {
                    return errorResponse("'enabled' boolean required");
                }
                targetEnabled = enabledVal.booleanValue();
            } else if (req.has("state") && !req.isNull("state")) {
                String stateRaw = optTrimmedString(req, "state").toLowerCase(Locale.US);
                if ("on".equals(stateRaw)) {
                    targetEnabled = true;
                } else if ("off".equals(stateRaw)) {
                    targetEnabled = false;
                } else if ("toggle".equals(stateRaw)) {
                    int cur = Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0);
                    targetEnabled = (cur != 1);
                } else {
                    return errorResponse("invalid 'state': expected 'on', 'off', or 'toggle'");
                }
            } else {
                return errorResponse("'enabled' boolean required");
            }

            try {
                boolean written = Settings.System.putInt(
                        cr, Settings.System.ACCELEROMETER_ROTATION, targetEnabled ? 1 : 0);
                if (!written) {
                    Log.w(TAG, "Settings.System.putInt returned false for ACCELEROMETER_ROTATION");
                    return errorResponse("failed to update auto-rotate setting");
                }
            } catch (SecurityException se) {
                Log.w(TAG, "autorotate_set WRITE_SETTINGS denied", se);
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, null, Settings.ACTION_MANAGE_WRITE_SETTINGS, false);
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("enabled", targetEnabled);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "autorotate_set failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleDndGet() {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return errorResponse("NotificationManager unavailable");
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                return errorResponse("DND status requires Android 6.0 (API 23+)");
            }
            int filter = nm.getCurrentInterruptionFilter();
            String mode = mapInterruptionFilter(filter);
            boolean enabled = filter != NotificationManager.INTERRUPTION_FILTER_ALL
                    && filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN;

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("mode", mode);
            resp.put("enabled", enabled);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "dnd_get failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleDndSet(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        if (!PhonePermissionHelper.hasDndAccess(context)) {
            return PhonePermissionHelper.permissionRequiredResponse(
                    context, null, Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, false);
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            NotificationManager nm =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return errorResponse("NotificationManager unavailable");
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                return errorResponse("DND control requires Android 6.0 (API 23+)");
            }

            int targetFilter;
            String canonicalMode;
            String modeRaw = optTrimmedString(req, "mode").toLowerCase(Locale.US);
            if (!modeRaw.isEmpty()) {
                switch (modeRaw) {
                    case "off":
                    case "all":
                        targetFilter = NotificationManager.INTERRUPTION_FILTER_ALL;
                        canonicalMode = "off";
                        break;
                    case "priority":
                    case "on":
                        targetFilter = NotificationManager.INTERRUPTION_FILTER_PRIORITY;
                        canonicalMode = "priority";
                        break;
                    case "alarms":
                        targetFilter = NotificationManager.INTERRUPTION_FILTER_ALARMS;
                        canonicalMode = "alarms";
                        break;
                    case "none":
                        targetFilter = NotificationManager.INTERRUPTION_FILTER_NONE;
                        canonicalMode = "none";
                        break;
                    default:
                        return errorResponse("invalid 'mode': expected 'off', 'priority', 'alarms', or 'none'");
                }
            } else if (req.has("enabled") && !req.isNull("enabled")) {
                Boolean enabledVal = parseBooleanField(req, "enabled");
                if (enabledVal == null) {
                    return errorResponse("invalid 'enabled': expected boolean");
                }
                if (enabledVal.booleanValue()) {
                    targetFilter = NotificationManager.INTERRUPTION_FILTER_PRIORITY;
                    canonicalMode = "priority";
                } else {
                    targetFilter = NotificationManager.INTERRUPTION_FILTER_ALL;
                    canonicalMode = "off";
                }
            } else {
                return errorResponse("'mode' or 'enabled' is required");
            }

            try {
                nm.setInterruptionFilter(targetFilter);
            } catch (SecurityException se) {
                Log.w(TAG, "dnd_set policy access denied", se);
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, null, Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS, false);
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("mode", canonicalMode);
            resp.put("enabled", targetFilter != NotificationManager.INTERRUPTION_FILTER_ALL);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "dnd_set failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleSettingOpen(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String page = optTrimmedString(req, "page").toLowerCase(Locale.US);
            if (page.isEmpty()) {
                return errorResponse("'page' is required");
            }

            String[] candidateActions;
            switch (page) {
                case "wifi":
                    candidateActions = new String[]{Settings.ACTION_WIFI_SETTINGS};
                    break;
                case "bluetooth":
                    candidateActions = new String[]{Settings.ACTION_BLUETOOTH_SETTINGS};
                    break;
                case "display":
                    candidateActions = new String[]{Settings.ACTION_DISPLAY_SETTINGS};
                    break;
                case "battery":
                    candidateActions = new String[]{
                            Intent.ACTION_POWER_USAGE_SUMMARY,
                            Settings.ACTION_BATTERY_SAVER_SETTINGS,
                            Settings.ACTION_SETTINGS
                    };
                    break;
                case "battery_saver":
                    candidateActions = new String[]{
                            Settings.ACTION_BATTERY_SAVER_SETTINGS,
                            Intent.ACTION_POWER_USAGE_SUMMARY,
                            Settings.ACTION_SETTINGS
                    };
                    break;
                case "sound":
                    candidateActions = new String[]{Settings.ACTION_SOUND_SETTINGS};
                    break;
                case "dnd":
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        candidateActions = new String[]{
                                Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS,
                                Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS,
                                Settings.ACTION_SOUND_SETTINGS
                        };
                    } else {
                        candidateActions = new String[]{
                                Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS,
                                Settings.ACTION_SOUND_SETTINGS
                        };
                    }
                    break;
                case "location":
                    candidateActions = new String[]{Settings.ACTION_LOCATION_SOURCE_SETTINGS};
                    break;
                case "apps":
                    candidateActions = new String[]{
                            Settings.ACTION_APPLICATION_SETTINGS,
                            Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS
                    };
                    break;
                case "notifications":
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        candidateActions = new String[]{
                                Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS,
                                Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                                Settings.ACTION_SETTINGS
                        };
                    } else {
                        candidateActions = new String[]{
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Settings.ACTION_SETTINGS
                        };
                    }
                    break;
                case "airplane":
                    candidateActions = new String[]{
                            Settings.ACTION_AIRPLANE_MODE_SETTINGS,
                            Settings.ACTION_WIRELESS_SETTINGS
                    };
                    break;
                case "accessibility":
                    candidateActions = new String[]{Settings.ACTION_ACCESSIBILITY_SETTINGS};
                    break;
                case "voice_input":
                    candidateActions = new String[]{
                            Settings.ACTION_VOICE_INPUT_SETTINGS,
                            Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
                            Settings.ACTION_SETTINGS
                    };
                    break;
                case "default_apps":
                    candidateActions = new String[]{
                            Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
                            Settings.ACTION_SETTINGS
                    };
                    break;
                case "panel_internet":
                    if (Build.VERSION.SDK_INT >= 29) {
                        candidateActions = new String[]{
                                PANEL_INTERNET_CONNECTIVITY,
                                Settings.ACTION_WIFI_SETTINGS
                        };
                    } else {
                        candidateActions = new String[]{Settings.ACTION_WIFI_SETTINGS};
                    }
                    break;
                case "panel_volume":
                    if (Build.VERSION.SDK_INT >= 29) {
                        candidateActions = new String[]{
                                PANEL_VOLUME,
                                Settings.ACTION_SOUND_SETTINGS
                        };
                    } else {
                        candidateActions = new String[]{Settings.ACTION_SOUND_SETTINGS};
                    }
                    break;
                case "nfc":
                    candidateActions = new String[]{
                            Settings.ACTION_NFC_SETTINGS,
                            Settings.ACTION_WIRELESS_SETTINGS
                    };
                    break;
                case "main":
                    candidateActions = new String[]{Settings.ACTION_SETTINGS};
                    break;
                default:
                    return errorResponse("unknown 'page': " + page);
            }

            String launchedAction = launchFirstAvailableSettingsAction(candidateActions);
            if (launchedAction == null) {
                return errorResponse("no settings activity found for page: " + page);
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("page", page);
            resp.put("action", launchedAction);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "setting_open failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleSettingToggle(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String target = optTrimmedString(req, "target").toLowerCase(Locale.US);
            if (target.isEmpty()) {
                return errorResponse("'target' is required");
            }

            Boolean enabledObj = parseBooleanField(req, "enabled");
            if (enabledObj == null) {
                return errorResponse("'enabled' boolean required");
            }
            boolean enabled = enabledObj.booleanValue();

            String cmd = resolveToggleCommand(target, enabled);
            if (cmd == null) {
                return errorResponse("unknown 'target': " + target);
            }

            if (rootBridge != null && rootBridge.isAvailable()) {
                RootBridge.ExecResult res = rootBridge.exec(cmd, false, 5000L, null);
                if (res != null && res.isSuccess()) {
                    JSONObject resp = new JSONObject();
                    resp.put("ok", true);
                    resp.put("mode", "root");
                    resp.put("target", target);
                    resp.put("enabled", enabled);
                    return resp;
                }
                Log.w(TAG, "setting_toggle via root failed for target=" + target
                        + " exit=" + (res != null ? res.exitCode : -1)
                        + " stderr=" + (res != null ? res.stderr : "null"));
            }

            if (shizukuBridge != null && shizukuBridge.isAvailable()) {
                String out = shizukuBridge.exec(cmd);
                if (out != null && !out.startsWith("error:")) {
                    JSONObject resp = new JSONObject();
                    resp.put("ok", true);
                    resp.put("mode", "shizuku");
                    resp.put("target", target);
                    resp.put("enabled", enabled);
                    resp.put("output", out);
                    return resp;
                }
                Log.w(TAG, "setting_toggle via shizuku failed for target=" + target + ": " + out);
            }

            String fallbackPage = resolveToggleFallbackPage(target);
            JSONObject openPayload = new JSONObject();
            openPayload.put("page", fallbackPage);
            JSONObject openResp = handleSettingOpen(openPayload);
            if (!openResp.optBoolean("ok", false)) {
                return openResp;
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("mode", "opened_settings_fallback");
            resp.put("target", target);
            resp.put("enabled", enabled);
            resp.put("page", fallbackPage);
            resp.put("action", openResp.optString("action", ""));
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "setting_toggle failed", e);
            return errorResponse(e);
        }
    }

    private String launchFirstAvailableSettingsAction(String[] candidateActions) {
        for (String action : candidateActions) {
            if (action == null || action.isEmpty()) {
                continue;
            }
            Intent intent = new Intent(action);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && Settings.ACTION_APP_NOTIFICATION_SETTINGS.equals(action)) {
                intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.getPackageName());
            } else if (Settings.ACTION_APPLICATION_DETAILS_SETTINGS.equals(action)) {
                intent.setData(Uri.parse("package:" + context.getPackageName()));
            }
            try {
                context.startActivity(intent);
                return action;
            } catch (ActivityNotFoundException e) {
                Log.w(TAG, "Settings activity not found for action=" + action, e);
            } catch (Exception e) {
                Log.w(TAG, "Failed starting settings activity for action=" + action, e);
            }
        }
        return null;
    }

    private static String resolveToggleCommand(String target, boolean enabled) {
        switch (target) {
            case "wifi":
                return enabled ? "svc wifi enable" : "svc wifi disable";
            case "bluetooth":
                return enabled ? "cmd bluetooth_manager enable" : "cmd bluetooth_manager disable";
            case "mobile_data":
                return enabled ? "svc data enable" : "svc data disable";
            case "battery_saver":
                return enabled ? "settings put global low_power 1" : "settings put global low_power 0";
            case "airplane_mode":
                return enabled ? "cmd connectivity airplane-mode enable" : "cmd connectivity airplane-mode disable";
            case "nfc":
                return enabled ? "svc nfc enable" : "svc nfc disable";
            case "dark_mode":
                return enabled ? "cmd uimode night yes" : "cmd uimode night no";
            default:
                return null;
        }
    }

    private static String resolveToggleFallbackPage(String target) {
        switch (target) {
            case "wifi":
            case "mobile_data":
                return "panel_internet";
            case "bluetooth":
                return "bluetooth";
            case "battery_saver":
                return "battery_saver";
            case "airplane_mode":
                return "airplane";
            case "nfc":
                return "nfc";
            case "dark_mode":
                return "display";
            default:
                return "main";
        }
    }

    private static JSONObject buildStreamVolumeJson(AudioManager am, int streamType) throws Exception {
        int cur = am.getStreamVolume(streamType);
        int max = am.getStreamMaxVolume(streamType);
        int pct = computePercent(cur, max);
        JSONObject item = new JSONObject();
        item.put("current", cur);
        item.put("max", max);
        item.put("percent", pct);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                item.put("muted", am.isStreamMute(streamType));
            } catch (Exception e) {
                Log.w(TAG, "isStreamMute failed for stream=" + streamType, e);
            }
        }
        return item;
    }

    private static void applyStreamMute(AudioManager am, int streamType, boolean mute) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.adjustStreamVolume(
                    streamType,
                    mute ? AudioManager.ADJUST_MUTE : AudioManager.ADJUST_UNMUTE,
                    0);
        } else {
            am.setStreamMute(streamType, mute);
        }
    }

    private static String canonicalStreamName(String raw) {
        if ("voice_call".equals(raw)) {
            return "call";
        }
        return raw;
    }

    private static Integer resolveAudioStream(String stream) {
        switch (stream) {
            case "music":
                return AudioManager.STREAM_MUSIC;
            case "ring":
                return AudioManager.STREAM_RING;
            case "alarm":
                return AudioManager.STREAM_ALARM;
            case "notification":
                return AudioManager.STREAM_NOTIFICATION;
            case "call":
                return AudioManager.STREAM_VOICE_CALL;
            default:
                return null;
        }
    }

    private static Integer resolveRingerMode(String mode) {
        switch (mode) {
            case "normal":
                return AudioManager.RINGER_MODE_NORMAL;
            case "vibrate":
                return AudioManager.RINGER_MODE_VIBRATE;
            case "silent":
                return AudioManager.RINGER_MODE_SILENT;
            default:
                return null;
        }
    }

    private static String mapRingerMode(int mode) {
        switch (mode) {
            case AudioManager.RINGER_MODE_NORMAL:
                return "normal";
            case AudioManager.RINGER_MODE_VIBRATE:
                return "vibrate";
            case AudioManager.RINGER_MODE_SILENT:
                return "silent";
            default:
                return "unknown";
        }
    }

    private static String mapInterruptionFilter(int filter) {
        switch (filter) {
            case NotificationManager.INTERRUPTION_FILTER_ALL:
                return "off";
            case NotificationManager.INTERRUPTION_FILTER_PRIORITY:
                return "priority";
            case NotificationManager.INTERRUPTION_FILTER_ALARMS:
                return "alarms";
            case NotificationManager.INTERRUPTION_FILTER_NONE:
                return "none";
            default:
                return "unknown";
        }
    }

    private static int computePercent(int current, int max) {
        if (max <= 0) {
            return 0;
        }
        return clamp((int) Math.round((current * 100.0) / max), 0, 100);
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    private static Boolean parseBooleanField(JSONObject obj, String key) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) {
            return null;
        }
        Object raw = obj.opt(key);
        if (raw instanceof Boolean) {
            return (Boolean) raw;
        }
        if (raw instanceof String) {
            String s = ((String) raw).trim().toLowerCase(Locale.US);
            if ("true".equals(s) || "1".equals(s) || "on".equals(s) || "yes".equals(s)) {
                return Boolean.TRUE;
            }
            if ("false".equals(s) || "0".equals(s) || "off".equals(s) || "no".equals(s)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    private static Double parseNumberField(JSONObject obj, String key) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) {
            return null;
        }
        Object raw = obj.opt(key);
        if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                return null;
            }
            return d;
        }
        if (raw instanceof String) {
            try {
                double d = Double.parseDouble(((String) raw).trim());
                if (Double.isNaN(d) || Double.isInfinite(d)) {
                    return null;
                }
                return d;
            } catch (NumberFormatException e) {
                Log.w(TAG, "Invalid numeric value for '" + key + "'", e);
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
