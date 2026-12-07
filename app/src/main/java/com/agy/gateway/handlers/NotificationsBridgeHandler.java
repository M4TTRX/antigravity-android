package com.agy.gateway.handlers;

import android.content.ComponentName;
import android.content.Context;
import android.os.Build;
import android.service.notification.NotificationListenerService;
import android.util.Log;

import com.agy.phone.AgyNotificationListenerService;
import com.agy.util.SensitiveDataRedactor;

import org.json.JSONObject;

/**
 * Gateway handler for listing active notifications, sending inline RemoteInput
 * replies (fail-closed behind confirmation), and dismissing clearable notifications.
 */
public final class NotificationsBridgeHandler {

    private static final String TAG = "NotificationsBridge";
    private static final int MAX_PREVIEW_CHARS = 120;

    private final Context context;

    public NotificationsBridgeHandler(Context context) {
        Context appCtx = context != null ? context.getApplicationContext() : null;
        this.context = appCtx != null ? appCtx : context;
    }

    public JSONObject handleNotificationsList(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String packageFilter = optTrimmedString(req, "package");
            int limit = AgyNotificationListenerService.DEFAULT_LIMIT;
            if (req.has("limit") && !req.isNull("limit")) {
                Integer parsedLimit = parseIntField(req, "limit");
                if (parsedLimit == null) {
                    return errorResponse("'limit' must be an integer");
                }
                limit = Math.max(
                        AgyNotificationListenerService.MIN_LIMIT,
                        Math.min(AgyNotificationListenerService.MAX_LIMIT, parsedLimit.intValue()));
            }

            if (!PhonePermissionHelper.isNotificationListenerEnabled(context)) {
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, "notification_listener", "notifications_list", true);
            }

            AgyNotificationListenerService service = resolveConnectedService();
            if (service == null) {
                return buildNotBoundRetryableResponse();
            }

            return service.listActiveNotifications(packageFilter, limit);
        } catch (Exception e) {
            Log.w(TAG, "notifications_list failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleNotificationsReply(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String key = optTrimmedString(req, "key");
            String message = resolveMessageText(req, "message", "text");

            if (!isStrictlyConfirmed(req)) {
                return buildReplyConfirmationRequiredResponse(key, message);
            }

            if (key.isEmpty()) {
                return errorResponse("'key' is required");
            }
            if (message.isEmpty()) {
                return errorResponse("'message' is required");
            }

            if (!PhonePermissionHelper.isNotificationListenerEnabled(context)) {
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, "notification_listener", "notifications_reply", true);
            }

            AgyNotificationListenerService service = resolveConnectedService();
            if (service == null) {
                return buildNotBoundRetryableResponse();
            }

            return service.replyToNotification(key, message);
        } catch (Exception e) {
            Log.w(TAG, "notifications_reply failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleNotificationsDismiss(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String key = optTrimmedString(req, "key");
            if (key.isEmpty()) {
                return errorResponse("'key' is required");
            }

            if (!PhonePermissionHelper.isNotificationListenerEnabled(context)) {
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, "notification_listener", "notifications_dismiss", true);
            }

            AgyNotificationListenerService service = resolveConnectedService();
            if (service == null) {
                return buildNotBoundRetryableResponse();
            }

            return service.dismissNotification(key);
        } catch (Exception e) {
            Log.w(TAG, "notifications_dismiss failed", e);
            return errorResponse(e);
        }
    }

    private AgyNotificationListenerService resolveConnectedService() {
        AgyNotificationListenerService service = AgyNotificationListenerService.getInstance();
        if (service != null && AgyNotificationListenerService.isConnected()) {
            return service;
        }
        requestRebindBestEffort();
        return null;
    }

    private void requestRebindBestEffort() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            return;
        }
        try {
            ComponentName cn = AgyNotificationListenerService.getComponentName(context);
            if (cn != null) {
                NotificationListenerService.requestRebind(cn);
            }
        } catch (Exception e) {
            Log.w(TAG, "requestRebind failed for AgyNotificationListenerService", e);
        }
    }

    private static JSONObject buildNotBoundRetryableResponse() {
        JSONObject resp = new JSONObject();
        try {
            resp.put("ok", false);
            resp.put("error", "notification_listener_not_connected");
            resp.put("retryable", true);
            resp.put("message", "Notification listener is enabled in Settings but not bound yet; please retry shortly.");
        } catch (Exception e) {
            Log.w(TAG, "Failed constructing notification_listener_not_connected JSON", e);
        }
        return resp;
    }

    private static JSONObject buildReplyConfirmationRequiredResponse(String key, String message) {
        JSONObject resp = new JSONObject();
        try {
            resp.put("ok", false);
            resp.put("error", "confirmation_required");
            resp.put("confirmation_required", true);
            resp.put("action", "notifications_reply");
            if (!key.isEmpty()) {
                resp.put("key", key);
            }
            resp.put("message_length", message.length());
            if (!message.isEmpty()) {
                resp.put("message_preview", buildSafePreview(message));
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed constructing notifications_reply confirmation_required JSON", e);
        }
        return resp;
    }

    private static String buildSafePreview(String message) {
        String redacted = SensitiveDataRedactor.redactLine(message);
        if (redacted == null) {
            return "";
        }
        if (redacted.length() <= MAX_PREVIEW_CHARS) {
            return redacted;
        }
        return redacted.substring(0, MAX_PREVIEW_CHARS) + "...";
    }

    private static boolean isStrictlyConfirmed(JSONObject req) {
        if (req == null || !req.has("confirmed") || req.isNull("confirmed")) {
            return false;
        }
        Object raw = req.opt("confirmed");
        return (raw instanceof Boolean) && ((Boolean) raw).booleanValue();
    }

    private static String resolveMessageText(JSONObject req, String primaryKey, String fallbackKey) {
        String first = optTrimmedString(req, primaryKey);
        if (!first.isEmpty()) {
            return first;
        }
        return optTrimmedString(req, fallbackKey);
    }

    private static Integer parseIntField(JSONObject obj, String key) {
        if (obj == null || key == null || !obj.has(key) || obj.isNull(key)) {
            return null;
        }
        Object raw = obj.opt(key);
        if (raw instanceof Integer || raw instanceof Short || raw instanceof Byte) {
            return ((Number) raw).intValue();
        }
        if (raw instanceof Long) {
            long val = ((Long) raw).longValue();
            if (val < Integer.MIN_VALUE || val > Integer.MAX_VALUE) {
                return null;
            }
            return (int) val;
        }
        if (raw instanceof Number) {
            double d = ((Number) raw).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.floor(d)
                    || d < Integer.MIN_VALUE || d > Integer.MAX_VALUE) {
                return null;
            }
            return (int) d;
        }
        if (raw instanceof String) {
            try {
                return Integer.parseInt(((String) raw).trim());
            } catch (NumberFormatException e) {
                Log.w(TAG, "Invalid integer value for '" + key + "'", e);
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
