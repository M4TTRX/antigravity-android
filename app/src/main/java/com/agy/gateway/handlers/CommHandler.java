package com.agy.gateway.handlers;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.telephony.SmsManager;
import android.util.Log;

import com.agy.util.SensitiveDataRedactor;

import org.json.JSONObject;

import java.util.ArrayList;

/**
 * Gateway handler for phone dialing/calling, SMS composing/sending, and WhatsApp links.
 */
public final class CommHandler {

    private static final String TAG = "CommHandler";
    private static final int MAX_PREVIEW_CHARS = 120;

    private final Context context;

    public CommHandler(Context context) {
        Context appCtx = context != null ? context.getApplicationContext() : null;
        this.context = appCtx != null ? appCtx : context;
    }

    public static String sanitizePhoneNumber(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replaceAll("[^0-9+*#,-]", "");
    }

    public JSONObject handleCallDial(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String rawNumber = optTrimmedString(req, "number");
            String sanitized = sanitizePhoneNumber(rawNumber);
            if (!isValidPhoneNumber(sanitized)) {
                return errorResponse("valid 'number' is required");
            }
            String name = optTrimmedString(req, "name");

            Intent intent = new Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(sanitized)));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", "call_dial");
            resp.put("number", sanitized);
            if (!name.isEmpty()) {
                resp.put("name", name);
            }
            return resp;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "call_dial: no dialer app available", e);
            return errorResponse("no phone dialer app available");
        } catch (Exception e) {
            Log.w(TAG, "call_dial failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleCallPlace(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String rawNumber = optTrimmedString(req, "number");
            String sanitized = sanitizePhoneNumber(rawNumber);
            String name = optTrimmedString(req, "name");

            if (!isStrictlyConfirmed(req)) {
                return buildCallConfirmationRequiredResponse(sanitized, name);
            }

            if (!isValidPhoneNumber(sanitized)) {
                return errorResponse("valid 'number' is required");
            }

            if (!PhonePermissionHelper.hasPermission(context, Manifest.permission.CALL_PHONE)) {
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, Manifest.permission.CALL_PHONE, "call_place", false);
            }

            Intent intent = new Intent(Intent.ACTION_CALL, Uri.parse("tel:" + Uri.encode(sanitized)));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                context.startActivity(intent);
            } catch (SecurityException se) {
                Log.w(TAG, "call_place denied CALL_PHONE", se);
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, Manifest.permission.CALL_PHONE, "call_place", false);
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", "call_place");
            resp.put("number", sanitized);
            if (!name.isEmpty()) {
                resp.put("name", name);
            }
            return resp;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "call_place: no phone app available", e);
            return errorResponse("no phone app available to place call");
        } catch (Exception e) {
            Log.w(TAG, "call_place failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleSmsCompose(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String rawNumber = optTrimmedString(req, "number");
            String sanitized = sanitizePhoneNumber(rawNumber);
            if (!isValidPhoneNumber(sanitized)) {
                return errorResponse("valid 'number' is required");
            }

            String message = resolveMessageText(req, "message", "body");

            Intent intent = new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(sanitized)));
            if (!message.isEmpty()) {
                intent.putExtra("sms_body", message);
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", "sms_compose");
            resp.put("number", sanitized);
            resp.put("message_length", message.length());
            return resp;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "sms_compose: no SMS app available", e);
            return errorResponse("no SMS app available");
        } catch (Exception e) {
            Log.w(TAG, "sms_compose failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleSmsSend(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String rawNumber = optTrimmedString(req, "number");
            String sanitized = sanitizePhoneNumber(rawNumber);
            String message = resolveMessageText(req, "message", "body");

            if (!isStrictlyConfirmed(req)) {
                return buildSmsConfirmationRequiredResponse(sanitized, message);
            }

            if (!isValidPhoneNumber(sanitized)) {
                return errorResponse("valid 'number' is required");
            }
            if (message.isEmpty()) {
                return errorResponse("'message' is required");
            }

            if (!PhonePermissionHelper.hasPermission(context, Manifest.permission.SEND_SMS)) {
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, Manifest.permission.SEND_SMS, "sms_send", false);
            }

            SmsManager smsManager = resolveSmsManager();
            if (smsManager == null) {
                return errorResponse("SmsManager unavailable");
            }

            ArrayList<String> parts = smsManager.divideMessage(message);
            int partCount;
            try {
                if (parts != null && parts.size() > 1) {
                    partCount = parts.size();
                    smsManager.sendMultipartTextMessage(sanitized, null, parts, null, null);
                } else {
                    String single = (parts != null && !parts.isEmpty()) ? parts.get(0) : message;
                    partCount = 1;
                    smsManager.sendTextMessage(sanitized, null, single, null, null);
                }
            } catch (SecurityException se) {
                Log.w(TAG, "sms_send denied SEND_SMS", se);
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, Manifest.permission.SEND_SMS, "sms_send", false);
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", "sms_send");
            resp.put("number", sanitized);
            resp.put("parts", partCount);
            resp.put("message_length", message.length());
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "sms_send failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleWhatsappOpen(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String rawNumber = optTrimmedString(req, "number");
            String digits = rawNumber.replaceAll("[^0-9]", "");
            if (!rawNumber.isEmpty() && digits.isEmpty()) {
                return errorResponse("valid 'number' with digits is required");
            }

            String message = resolveMessageText(req, "message", "text");
            if (digits.isEmpty() && message.isEmpty()) {
                return errorResponse("'number' or 'message' is required");
            }

            StringBuilder url = new StringBuilder("https://wa.me/");
            if (!digits.isEmpty()) {
                url.append(digits);
            }
            if (!message.isEmpty()) {
                url.append("?text=").append(Uri.encode(message));
            }

            String urlStr = url.toString();
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(urlStr));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", "whatsapp_open");
            if (!digits.isEmpty()) {
                resp.put("number", digits);
            }
            resp.put("message_length", message.length());
            resp.put("url", urlStr);
            return resp;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "whatsapp_open: no WhatsApp or browser app available", e);
            return errorResponse("no WhatsApp or browser app available");
        } catch (Exception e) {
            Log.w(TAG, "whatsapp_open failed", e);
            return errorResponse(e);
        }
    }

    private SmsManager resolveSmsManager() {
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                SmsManager mgr = context.getSystemService(SmsManager.class);
                if (mgr != null) {
                    return mgr;
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed resolving SmsManager system service, falling back to getDefault()", e);
            }
        }
        return SmsManager.getDefault();
    }

    private static JSONObject buildCallConfirmationRequiredResponse(String sanitized, String name) {
        JSONObject resp = new JSONObject();
        try {
            resp.put("ok", false);
            resp.put("error", "confirmation_required");
            resp.put("confirmation_required", true);
            resp.put("action", "call_place");
            if (!sanitized.isEmpty()) {
                resp.put("number", sanitized);
            }
            if (!name.isEmpty()) {
                resp.put("name", name);
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed constructing call confirmation_required JSON", e);
        }
        return resp;
    }

    private static JSONObject buildSmsConfirmationRequiredResponse(String sanitized, String message) {
        JSONObject resp = new JSONObject();
        try {
            resp.put("ok", false);
            resp.put("error", "confirmation_required");
            resp.put("confirmation_required", true);
            resp.put("action", "sms_send");
            if (!sanitized.isEmpty()) {
                resp.put("number", sanitized);
            }
            resp.put("message_length", message.length());
            if (!message.isEmpty()) {
                resp.put("message_preview", buildSafePreview(message));
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed constructing sms confirmation_required JSON", e);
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

    private static boolean isValidPhoneNumber(String sanitized) {
        if (sanitized == null || sanitized.isEmpty()) {
            return false;
        }
        for (int i = 0; i < sanitized.length(); i++) {
            char c = sanitized.charAt(i);
            if (c >= '0' && c <= '9') {
                return true;
            }
        }
        return false;
    }

    private static String resolveMessageText(JSONObject req, String primaryKey, String fallbackKey) {
        String first = optTrimmedString(req, primaryKey);
        if (!first.isEmpty()) {
            return first;
        }
        return optTrimmedString(req, fallbackKey);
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
