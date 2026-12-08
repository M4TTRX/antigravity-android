package com.agy.gateway.handlers;

import android.Manifest;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import com.agy.assistant.AssistantRoleHelper;
import com.agy.phone.AgyNotificationListenerService;
import com.agy.shell.RootBridge;
import com.agy.shell.RootManagerInfo;
import com.agy.shell.ShizukuBridge;
import com.agy.ui.MainActivity;

import org.json.JSONObject;

/**
 * Runtime and special-access permission helper for Phone Mode gateway handlers.
 */
public final class PhonePermissionHelper {

    private static final String TAG = "PhonePermissionHelper";
    private static final String ENABLED_NOTIFICATION_LISTENERS = "enabled_notification_listeners";
    private static final String ACTION_NOTIFICATION_LISTENER_SETTINGS_LITERAL =
            "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS";

    private PhonePermissionHelper() {
    }

    public static boolean hasPermission(Context context, String permission) {
        if (context == null || permission == null || permission.trim().isEmpty()) {
            return false;
        }
        Context appCtx = resolveAppContext(context);
        String perm = permission.trim();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                return appCtx.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
            }
            PackageManager pm = appCtx.getPackageManager();
            return pm != null
                    && pm.checkPermission(perm, appCtx.getPackageName()) == PackageManager.PERMISSION_GRANTED;
        } catch (Exception e) {
            Log.w(TAG, "hasPermission check failed for " + perm, e);
            return false;
        }
    }

    public static boolean canWriteSettings(Context context) {
        if (context == null) {
            return false;
        }
        Context appCtx = resolveAppContext(context);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                return Settings.System.canWrite(appCtx);
            }
            return hasPermission(appCtx, Manifest.permission.WRITE_SETTINGS);
        } catch (Exception e) {
            Log.w(TAG, "canWriteSettings check failed", e);
            return false;
        }
    }

    public static boolean hasDndAccess(Context context) {
        if (context == null) {
            return false;
        }
        Context appCtx = resolveAppContext(context);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                NotificationManager nm =
                        (NotificationManager) appCtx.getSystemService(Context.NOTIFICATION_SERVICE);
                return nm != null && nm.isNotificationPolicyAccessGranted();
            }
            return true;
        } catch (Exception e) {
            Log.w(TAG, "hasDndAccess check failed", e);
            return false;
        }
    }

    public static boolean isNotificationListenerEnabled(Context context) {
        if (context == null) {
            return false;
        }
        Context appCtx = resolveAppContext(context);
        try {
            ContentResolver cr = appCtx.getContentResolver();
            if (cr == null) {
                return false;
            }
            String enabled = Settings.Secure.getString(cr, ENABLED_NOTIFICATION_LISTENERS);
            if (enabled == null || enabled.trim().isEmpty()) {
                return false;
            }
            String prefix = appCtx.getPackageName() + "/";
            String[] entries = enabled.split(":");
            for (String entry : entries) {
                if (entry != null && entry.trim().startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            Log.w(TAG, "isNotificationListenerEnabled check failed", e);
            return false;
        }
    }

    public static JSONObject permissionRequiredResponse(
            Context context, String permission, String settingsAction, boolean triggerPrompt) {
        String cleanPermission = (permission != null && !permission.trim().isEmpty())
                ? permission.trim() : null;
        String cleanSettingsAction = (settingsAction != null && !settingsAction.trim().isEmpty())
                ? settingsAction.trim() : null;

        if (triggerPrompt && cleanPermission != null) {
            if ("notification_listener".equalsIgnoreCase(cleanPermission)) {
                openSpecialSettings(context, cleanPermission);
            } else {
                MainActivity act = MainActivity.activeActivity;
                if (act != null) {
                    com.agy.addons.ActivityAddonDelegate.requestPhonePermission(act, cleanPermission);
                }
            }
        }

        JSONObject resp = new JSONObject();
        try {
            resp.put("ok", false);
            resp.put("error", "permission_required");
            resp.put("permission", cleanPermission != null ? cleanPermission : JSONObject.NULL);
            resp.put("settings_action", cleanSettingsAction != null ? cleanSettingsAction : JSONObject.NULL);
        } catch (Exception e) {
            Log.w(TAG, "Failed to construct permissionRequiredResponse JSON", e);
        }
        return resp;
    }

    public static boolean openSpecialSettings(Context context, String action) {
        if (context == null || action == null || action.trim().isEmpty()) {
            return false;
        }
        Context appCtx = resolveAppContext(context);
        String act = action.trim();
        if ("notification_listener".equalsIgnoreCase(act)
                || ACTION_NOTIFICATION_LISTENER_SETTINGS_LITERAL.equals(act)) {
            act = Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS;
        }

        Intent intent = new Intent(act);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Settings.ACTION_MANAGE_WRITE_SETTINGS.equals(act)
                || Settings.ACTION_APPLICATION_DETAILS_SETTINGS.equals(act)) {
            intent.setData(Uri.parse("package:" + appCtx.getPackageName()));
        }

        try {
            appCtx.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "Settings activity not found for action: " + act, e);
            return trySpecialSettingsFallback(appCtx, act);
        } catch (Exception e) {
            Log.w(TAG, "Failed opening special settings for action: " + act, e);
            return false;
        }
    }

    private static boolean trySpecialSettingsFallback(Context appCtx, String act) {
        if (Settings.ACTION_MANAGE_WRITE_SETTINGS.equals(act)) {
            if (tryStartNewTask(appCtx, new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS))) {
                return true;
            }
            Intent appDetails = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            appDetails.setData(Uri.parse("package:" + appCtx.getPackageName()));
            return tryStartNewTask(appCtx, appDetails);
        }
        if (Settings.ACTION_VOICE_INPUT_SETTINGS.equals(act)) {
            if (tryStartNewTask(appCtx, new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))) {
                return true;
            }
            return tryStartNewTask(appCtx, new Intent(Settings.ACTION_SETTINGS));
        }
        if (Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS.equals(act)
                || Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS.equals(act)
                || ACTION_NOTIFICATION_LISTENER_SETTINGS_LITERAL.equals(act)
                || Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS.equals(act)
                || Settings.ACTION_APPLICATION_DETAILS_SETTINGS.equals(act)) {
            return tryStartNewTask(appCtx, new Intent(Settings.ACTION_SETTINGS));
        }
        return false;
    }

    private static boolean tryStartNewTask(Context appCtx, Intent intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "Fallback settings activity not found for action: " + intent.getAction(), e);
            return false;
        } catch (Exception e) {
            Log.w(TAG, "Fallback settings launch failed for action: " + intent.getAction(), e);
            return false;
        }
    }

    public static JSONObject buildStatusJson(
            Context context, RootBridge rootBridge, ShizukuBridge shizukuBridge) {
        JSONObject resp = new JSONObject();
        if (context == null) {
            try {
                resp.put("ok", false);
                resp.put("error", "context unavailable");
            } catch (Exception ignored) {
            }
            return resp;
        }
        Context appCtx = resolveAppContext(context);
        try {
            JSONObject permissions = new JSONObject();
            permissions.put("read_contacts", hasPermission(appCtx, Manifest.permission.READ_CONTACTS));
            permissions.put("call_phone", hasPermission(appCtx, Manifest.permission.CALL_PHONE));
            permissions.put("send_sms", hasPermission(appCtx, Manifest.permission.SEND_SMS));
            permissions.put("record_audio", hasPermission(appCtx, Manifest.permission.RECORD_AUDIO));
            permissions.put("write_settings", canWriteSettings(appCtx));
            permissions.put("dnd_access", hasDndAccess(appCtx));
            permissions.put("notification_listener", isNotificationListenerEnabled(appCtx));

            boolean rootAvailable = false;
            if (rootBridge != null) {
                RootManagerInfo rootInfo = rootBridge.getCachedOrFastInfo();
                rootAvailable = rootInfo != null && rootInfo.granted;
            }
            boolean shizukuAvailable = shizukuBridge != null && shizukuBridge.isAvailable();

            JSONObject elevation = new JSONObject();
            elevation.put("root_available", rootAvailable);
            elevation.put("shizuku_available", shizukuAvailable);

            resp.put("ok", true);
            resp.put("default_assistant", AssistantRoleHelper.isDefaultAssistant(appCtx));
            resp.put("notification_listener_connected", AgyNotificationListenerService.isConnected());
            resp.put("permissions", permissions);
            resp.put("elevation", elevation);
        } catch (Exception e) {
            Log.w(TAG, "Failed to build phone status JSON", e);
            try {
                resp.put("ok", false);
                resp.put("error", e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            } catch (Exception ignored) {
            }
        }
        return resp;
    }

    private static Context resolveAppContext(Context context) {
        Context appCtx = context.getApplicationContext();
        return appCtx != null ? appCtx : context;
    }
}
