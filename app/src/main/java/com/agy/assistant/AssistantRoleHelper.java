package com.agy.assistant;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Helpers for checking keyguard state, querying default assistant status via
 * RoleManager (API 29+) or Settings.Secure, and opening assistant setup.
 */
public final class AssistantRoleHelper {

    private static final String TAG = "AssistantRoleHelper";
    public static final int REQUEST_ROLE_ASSISTANT = 2003;

    private AssistantRoleHelper() {
    }

    public static boolean isKeyguardLocked(Context context) {
        if (context == null) {
            return false;
        }
        try {
            KeyguardManager km = (KeyguardManager) context.getApplicationContext()
                    .getSystemService(Context.KEYGUARD_SERVICE);
            return km != null && km.isKeyguardLocked();
        } catch (Throwable t) {
            Log.w(TAG, "isKeyguardLocked check failed", t);
            return false;
        }
    }

    public static boolean isDefaultAssistant(Context context) {
        if (context == null) {
            return false;
        }
        Context appCtx = context.getApplicationContext();
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                Object roleManager = appCtx.getSystemService("role");
                if (roleManager != null) {
                    Method isHeld = roleManager.getClass().getMethod("isRoleHeld", String.class);
                    Object res = isHeld.invoke(roleManager, AssistantContract.ROLE_ASSISTANT);
                    if (res instanceof Boolean) {
                        return (Boolean) res;
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "RoleManager.isRoleHeld failed, falling back to Settings.Secure", t);
            }
        }
        return isDefaultAssistantInSettings(appCtx);
    }

    private static boolean isDefaultAssistantInSettings(Context appCtx) {
        String prefix = appCtx.getPackageName() + "/";
        try {
            String assist = Settings.Secure.getString(appCtx.getContentResolver(), "assistant");
            if (assist != null && assist.startsWith(prefix)) {
                return true;
            }
            String vis = Settings.Secure.getString(appCtx.getContentResolver(), "voice_interaction_service");
            if (vis != null && vis.startsWith(prefix)) {
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Settings.Secure assistant lookup failed", t);
        }
        return false;
    }

    public static void openAssistantSettings(Context context) {
        if (context == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 29 && context instanceof Activity) {
            Activity act = (Activity) context;
            try {
                Object roleManager = act.getSystemService("role");
                if (roleManager != null) {
                    Method isAvailable = roleManager.getClass().getMethod("isRoleAvailable", String.class);
                    Object availRes = isAvailable.invoke(roleManager, AssistantContract.ROLE_ASSISTANT);
                    boolean available = availRes instanceof Boolean && (Boolean) availRes;
                    if (available && !isDefaultAssistant(act)) {
                        Method createIntent = roleManager.getClass().getMethod("createRequestRoleIntent", String.class);
                        Object intentObj = createIntent.invoke(roleManager, AssistantContract.ROLE_ASSISTANT);
                        if (intentObj instanceof Intent) {
                            act.startActivityForResult((Intent) intentObj, REQUEST_ROLE_ASSISTANT);
                            return;
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "RoleManager prompt unavailable, falling back to voice settings", t);
            }
        }

        try {
            Intent intent = new Intent(Settings.ACTION_VOICE_INPUT_SETTINGS);
            if (!(context instanceof Activity)) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            context.startActivity(intent);
        } catch (Throwable t) {
            Log.w(TAG, "ACTION_VOICE_INPUT_SETTINGS failed, trying ACTION_MANAGE_DEFAULT_APPS_SETTINGS", t);
            try {
                Intent fallback = new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS);
                if (!(context instanceof Activity)) {
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                }
                context.startActivity(fallback);
            } catch (Throwable inner) {
                Log.w(TAG, "Unable to open assistant settings", inner);
            }
        }
    }
}
