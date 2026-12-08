package com.agy.addons;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.webkit.WebView;

import com.agy.assistant.AssistantContract;
import com.agy.assistant.AssistantPayload;
import com.agy.assistant.AssistantPayloadStore;
import com.agy.assistant.AssistantRoleHelper;

import org.json.JSONObject;

import java.io.File;

/**
 * Isolated Activity lifecycle delegate for fork add-ons (Digital Assistant payload
 * handoff, screenshot attachment transfer, and Phone Mode runtime permission prompts).
 * Keeps {@link com.agy.ui.MainActivity} limited to thin one-line seam calls.
 */
public final class ActivityAddonDelegate {

    private static final String TAG = "ActivityAddonDelegate";
    public static final int REQUEST_PHONE_PERMISSION = 2004;

    private final Activity activity;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private String pendingAssistantPayloadId = null;
    private volatile boolean destroying = false;

    public ActivityAddonDelegate(Activity activity) {
        this.activity = activity;
    }

    public void onCreate(Intent launchIntent) {
        AssistantPayloadStore.pruneStaleFilesAsync(activity);
        captureAssistantIntent(launchIntent, null, false);
    }

    public void onNewIntent(Intent intent, WebView webView, boolean appLoaded) {
        captureAssistantIntent(intent, webView, appLoaded);
    }

    public void onWebViewReady(WebView webView, boolean appLoaded) {
        flushPendingAssistantPayload(webView, appLoaded);
    }

    public boolean onActivityResult(int requestCode, int resultCode, Intent data, WebView webView) {
        if (requestCode == AssistantRoleHelper.REQUEST_ROLE_ASSISTANT) {
            notifyWebViewPhonePermissionsUpdated(webView);
            return true;
        }
        return false;
    }

    public boolean onRequestPermissionsResult(int requestCode, String[] permissions,
                                              int[] grantResults, WebView webView) {
        if (requestCode == REQUEST_PHONE_PERMISSION) {
            if (permissions != null && grantResults != null) {
                for (int i = 0; i < permissions.length && i < grantResults.length; i++) {
                    boolean granted = grantResults[i] == PackageManager.PERMISSION_GRANTED;
                    Log.i(TAG, "Phone permission result: " + permissions[i] + " granted=" + granted);
                }
            } else {
                Log.i(TAG, "Phone permission result received");
            }
            notifyWebViewPhonePermissionsUpdated(webView);
            return true;
        }
        return false;
    }

    public void onDestroy() {
        destroying = true;
        if (pendingAssistantPayloadId != null) {
            AssistantPayload stale = AssistantPayloadStore.take(pendingAssistantPayloadId);
            pendingAssistantPayloadId = null;
            if (stale != null) {
                AssistantPayloadStore.deleteQuietly(stale.screenshotFile);
            }
        }
    }

    /**
     * Requests a Phone Mode runtime permission directly on the active host Activity
     * without requiring add-on helper methods on {@link com.agy.ui.MainActivity}.
     */
    public static void requestPhonePermission(final Activity act, final String permission) {
        if (act == null || permission == null || permission.trim().isEmpty()) {
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }
        final String trimmed = permission.trim();
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override
            public void run() {
                if (!act.isFinishing() && !(Build.VERSION.SDK_INT >= 17 && act.isDestroyed())) {
                    try {
                        if (act.checkSelfPermission(trimmed) != PackageManager.PERMISSION_GRANTED) {
                            act.requestPermissions(new String[]{trimmed}, REQUEST_PHONE_PERMISSION);
                        }
                    } catch (Exception e) {
                        Log.w(TAG, "Failed requesting phone permission: " + trimmed, e);
                    }
                }
            }
        });
    }

    private void captureAssistantIntent(Intent intent, WebView webView, boolean appLoaded) {
        if (intent == null) {
            return;
        }
        String payloadId = intent.getStringExtra(AssistantContract.EXTRA_PAYLOAD_ID);
        if (payloadId != null && !payloadId.trim().isEmpty()) {
            String trimmed = payloadId.trim();
            if (pendingAssistantPayloadId != null && !pendingAssistantPayloadId.equals(trimmed)) {
                AssistantPayload stale = AssistantPayloadStore.take(pendingAssistantPayloadId);
                if (stale != null) {
                    AssistantPayloadStore.deleteQuietly(stale.screenshotFile);
                }
            }
            pendingAssistantPayloadId = trimmed;
            intent.removeExtra(AssistantContract.EXTRA_PAYLOAD_ID);
            flushPendingAssistantPayload(webView, appLoaded);
        }
    }

    private void flushPendingAssistantPayload(final WebView wv, boolean appLoaded) {
        if (pendingAssistantPayloadId == null || !appLoaded || wv == null) {
            return;
        }
        final String payloadId = pendingAssistantPayloadId;
        pendingAssistantPayloadId = null;
        final AssistantPayload payload = AssistantPayloadStore.take(payloadId);
        if (payload == null) {
            return;
        }

        final String jsonPayload;
        try {
            jsonPayload = payload.toJsonObject().toString();
        } catch (Exception e) {
            Log.w(TAG, "failed serializing assistant payload", e);
            AssistantPayloadStore.deleteQuietly(payload.screenshotFile);
            return;
        }

        wv.post(new Runnable() {
            @Override
            public void run() {
                try {
                    String js = "(function(raw){ try { "
                            + "var p = JSON.parse(raw); "
                            + "if (typeof window.__agHandleAssistantPayload === 'function') { "
                            + "window.__agHandleAssistantPayload(p); "
                            + "} else { "
                            + "window.__AG_PENDING_ASSISTANT_PAYLOAD__ = p; "
                            + "} } catch(e){} })(" + JSONObject.quote(jsonPayload) + ");";
                    wv.evaluateJavascript(js, null);
                } catch (Exception e) {
                    Log.w(TAG, "failed to dispatch assistant payload", e);
                }
            }
        });

        if (payload.screenshotFile != null) {
            final Context appCtx = activity.getApplicationContext();
            final File shotFile = payload.screenshotFile;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    final String b64 = AssistantPayloadStore
                            .readScreenshotBase64AndDelete(appCtx, shotFile);
                    if (b64 == null || b64.isEmpty()) {
                        return;
                    }
                    mainHandler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (destroying) {
                                return;
                            }
                            try {
                                String imgJs = "(function(b64){ try { "
                                        + "if (typeof window.__agQueueAssistantImage === 'function') { "
                                        + "window.__agQueueAssistantImage(b64, 'image/png', 'assistant_screen.png'); "
                                        + "} else { "
                                        + "window.__AG_PENDING_ASSISTANT_IMAGE__ = { base64: b64, mimeType: 'image/png', filename: 'assistant_screen.png' }; "
                                        + "} } catch(e){} })(" + JSONObject.quote(b64) + ");";
                                wv.evaluateJavascript(imgJs, null);
                            } catch (Exception e) {
                                Log.w(TAG, "failed to dispatch assistant screenshot", e);
                            }
                        }
                    });
                }
            }, "AgyAssistShotRead");
            t.setDaemon(true);
            t.start();
        }
    }

    private void notifyWebViewPhonePermissionsUpdated(final WebView wv) {
        if (wv == null) {
            return;
        }
        wv.post(new Runnable() {
            @Override
            public void run() {
                if (destroying) {
                    return;
                }
                try {
                    wv.evaluateJavascript(
                            "(function(){ try { "
                                    + "window.dispatchEvent(new CustomEvent('agy:phone-permissions-updated')); "
                                    + "} catch(e){} })();",
                            null);
                } catch (Exception e) {
                    Log.w(TAG, "failed to dispatch phone-permissions-updated to webView", e);
                }
            }
        });
    }
}
