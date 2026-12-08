package com.agy.addons;

import android.Manifest;
import android.content.Context;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;
import android.webkit.JavascriptInterface;

import com.agy.assistant.AssistantRoleHelper;
import com.agy.bridge.AndroidBridge;
import com.agy.gateway.handlers.PhonePermissionHelper;
import com.agy.shell.RootBridge;
import com.agy.shell.ShizukuBridge;
import com.agy.ui.MainActivity;

import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * Dedicated token-gated JavaScript interface ({@code window.AndroidAddons}) for
 * fork add-ons (Digital Assistant & Phone Mode). Keeps all add-on JS bridge methods
 * cleanly isolated from core {@link AndroidBridge}.
 */
public final class AddonBridge {

    private static final String TAG = "AddonBridge";

    private final Context appContext;
    private final AndroidBridge coreBridge;
    private final RootBridge rootBridge;
    private final ShizukuBridge shizukuBridge;

    public AddonBridge(Context context, AndroidBridge coreBridge) {
        Context resolved = context != null ? context.getApplicationContext() : null;
        this.appContext = resolved != null ? resolved : context;
        this.coreBridge = coreBridge;
        this.rootBridge = RootBridge.getShared(this.appContext);
        this.shizukuBridge = new ShizukuBridge(this.appContext);
    }

    /** Returns true if Antigravity currently holds Android's Digital Assistant role/setting. */
    @JavascriptInterface
    public boolean isDefaultAssistant(String token) {
        return matchesNativeBridgeToken(token)
                && AssistantRoleHelper.isDefaultAssistant(appContext);
    }

    /** Opens Android's Assistant role prompt (API 29+) or Voice Input / Default Apps settings. */
    @JavascriptInterface
    public void openAssistantSettings(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return;
        }
        final MainActivity act = MainActivity.activeActivity;
        final Context target = act != null ? act : appContext;
        if (act != null) {
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    AssistantRoleHelper.openAssistantSettings(act);
                }
            });
        } else {
            AssistantRoleHelper.openAssistantSettings(target);
        }
    }

    /**
     * Returns a JSON snapshot of Default Assistant, Phone Mode permissions,
     * special access states, and elevated controls availability.
     */
    @JavascriptInterface
    public String getPhoneCapabilities(String token) {
        if (!matchesNativeBridgeToken(token)) {
            return "{}";
        }
        try {
            return PhonePermissionHelper
                    .buildStatusJson(appContext, rootBridge, shizukuBridge)
                    .toString();
        } catch (Exception e) {
            Log.w(TAG, "getPhoneCapabilities failed", e);
            return "{}";
        }
    }

    /**
     * Dispatches a Phone Mode / Digital Assistant permission request or system settings
     * launch based on the normalized {@code target} key.
     */
    @JavascriptInterface
    public boolean openPhonePermissionSettings(String token, String target) {
        if (!matchesNativeBridgeToken(token)) {
            return false;
        }
        final String normalized = target != null
                ? target.trim().toLowerCase(Locale.US)
                : "";
        final MainActivity act = MainActivity.activeActivity;

        if ("assistant".equals(normalized) || "default_assistant".equals(normalized)) {
            try {
                if (act != null) {
                    act.runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                AssistantRoleHelper.openAssistantSettings(act);
                            } catch (Exception e) {
                                Log.w(TAG, "openAssistantSettings failed on UI thread", e);
                            }
                        }
                    });
                } else {
                    AssistantRoleHelper.openAssistantSettings(appContext);
                }
                return true;
            } catch (Exception e) {
                Log.w(TAG, "openPhonePermissionSettings(assistant) failed", e);
                return false;
            }
        }

        if ("notification_listener".equals(normalized)) {
            return PhonePermissionHelper.openSpecialSettings(
                    appContext, "notification_listener");
        }

        if ("write_settings".equals(normalized)) {
            return PhonePermissionHelper.openSpecialSettings(
                    appContext, Settings.ACTION_MANAGE_WRITE_SETTINGS);
        }

        if ("dnd".equals(normalized)
                || "dnd_access".equals(normalized)
                || "notification_policy".equals(normalized)) {
            return PhonePermissionHelper.openSpecialSettings(
                    appContext, Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS);
        }

        final String runtimePermission;
        if ("contacts".equals(normalized) || "read_contacts".equals(normalized)) {
            runtimePermission = Manifest.permission.READ_CONTACTS;
        } else if ("call".equals(normalized) || "call_phone".equals(normalized)) {
            runtimePermission = Manifest.permission.CALL_PHONE;
        } else if ("sms".equals(normalized) || "send_sms".equals(normalized)) {
            runtimePermission = Manifest.permission.SEND_SMS;
        } else if ("record_audio".equals(normalized) || "microphone".equals(normalized)) {
            runtimePermission = Manifest.permission.RECORD_AUDIO;
        } else {
            runtimePermission = null;
        }

        if (runtimePermission != null) {
            if (act != null && !act.isFinishing()
                    && !(Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) {
                try {
                    ActivityAddonDelegate.requestPhonePermission(act, runtimePermission);
                    return true;
                } catch (Exception e) {
                    Log.w(TAG, "requestPhonePermission failed for " + runtimePermission, e);
                }
            }
            return PhonePermissionHelper.openSpecialSettings(
                    appContext, Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        }

        return PhonePermissionHelper.openSpecialSettings(
                appContext, Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
    }

    private boolean matchesNativeBridgeToken(String candidate) {
        if (candidate == null || coreBridge == null) {
            return false;
        }
        String expectedToken = coreBridge.getBlobBridgeToken();
        if (expectedToken == null) {
            return false;
        }
        try {
            byte[] expected = expectedToken.getBytes(Charset.forName("UTF-8"));
            byte[] actual = candidate.getBytes(Charset.forName("UTF-8"));
            return MessageDigest.isEqual(expected, actual);
        } catch (Exception ignored) {
            return false;
        }
    }
}
