package com.agy.phone;

import android.annotation.TargetApi;
import android.app.Notification;
import android.app.PendingIntent;
import android.app.Person;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Parcelable;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import com.agy.util.SensitiveDataRedactor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Opt-in NotificationListenerService providing active notification inspection,
 * inline RemoteInput replies, notification dismissal, and MediaSession binding.
 */
public class AgyNotificationListenerService extends NotificationListenerService {

    private static final String TAG = "AgyNotifListener";
    public static final int MIN_LIMIT = 1;
    public static final int MAX_LIMIT = 50;
    public static final int DEFAULT_LIMIT = 20;
    private static final int MAX_TITLE_CHARS = 200;
    private static final int MAX_TEXT_CHARS = 500;
    private static final int MAX_EXTRACTED_MESSAGES = 6;

    private static volatile WeakReference<AgyNotificationListenerService> sInstanceRef = null;
    private static volatile boolean sConnected = false;

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        synchronized (AgyNotificationListenerService.class) {
            sInstanceRef = new WeakReference<>(this);
            sConnected = true;
        }
        Log.i(TAG, "Notification listener connected");
    }

    @Override
    public void onListenerDisconnected() {
        synchronized (AgyNotificationListenerService.class) {
            WeakReference<AgyNotificationListenerService> ref = sInstanceRef;
            if (ref == null || ref.get() == this) {
                sConnected = false;
                sInstanceRef = null;
            }
        }
        Log.i(TAG, "Notification listener disconnected");
        super.onListenerDisconnected();
    }

    @Override
    public void onDestroy() {
        synchronized (AgyNotificationListenerService.class) {
            WeakReference<AgyNotificationListenerService> ref = sInstanceRef;
            if (ref == null || ref.get() == this) {
                sConnected = false;
                sInstanceRef = null;
            }
        }
        Log.i(TAG, "Notification listener destroyed");
        super.onDestroy();
    }

    public static AgyNotificationListenerService getInstance() {
        if (!sConnected) {
            return null;
        }
        WeakReference<AgyNotificationListenerService> ref = sInstanceRef;
        return ref != null ? ref.get() : null;
    }

    public static boolean isConnected() {
        return getInstance() != null;
    }

    public static ComponentName getComponentName(Context context) {
        if (context == null) {
            return null;
        }
        Context appCtx = context.getApplicationContext();
        Context targetCtx = appCtx != null ? appCtx : context;
        return new ComponentName(targetCtx, AgyNotificationListenerService.class);
    }

    public JSONObject listActiveNotifications(String packageFilter, int limit) {
        if (!isConnected()) {
            return retryableNotConnectedError();
        }
        int clampedLimit = Math.max(MIN_LIMIT, Math.min(MAX_LIMIT, limit));
        String cleanFilter = packageFilter != null ? packageFilter.trim() : "";

        StatusBarNotification[] rawActive;
        try {
            rawActive = getActiveNotifications();
        } catch (SecurityException se) {
            Log.w(TAG, "getActiveNotifications denied", se);
            return errorResponse("notification listener permission denied");
        } catch (Exception e) {
            Log.w(TAG, "getActiveNotifications failed", e);
            return errorResponse(e);
        }

        String ownPackage = getPackageName();
        Context appCtx = getApplicationContext();
        String appPackage = appCtx != null ? appCtx.getPackageName() : ownPackage;

        List<StatusBarNotification> filtered = new ArrayList<>();
        if (rawActive != null) {
            for (StatusBarNotification sbn : rawActive) {
                if (sbn == null) {
                    continue;
                }
                String pkg = sbn.getPackageName();
                if (pkg == null || pkg.trim().isEmpty()) {
                    continue;
                }
                if (pkg.equals(ownPackage) || (appPackage != null && pkg.equals(appPackage))) {
                    continue;
                }
                if (!cleanFilter.isEmpty() && !pkg.equalsIgnoreCase(cleanFilter)) {
                    continue;
                }
                filtered.add(sbn);
            }
        }

        Collections.sort(filtered, new Comparator<StatusBarNotification>() {
            @Override
            public int compare(StatusBarNotification a, StatusBarNotification b) {
                return Long.compare(b.getPostTime(), a.getPostTime());
            }
        });

        PackageManager pm = getPackageManager();
        JSONArray arr = new JSONArray();
        int count = Math.min(clampedLimit, filtered.size());
        try {
            for (int i = 0; i < count; i++) {
                StatusBarNotification sbn = filtered.get(i);
                arr.put(serializeNotification(pm, sbn));
            }
            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("count", arr.length());
            resp.put("total", filtered.size());
            if (!cleanFilter.isEmpty()) {
                resp.put("package", cleanFilter);
            }
            resp.put("notifications", arr);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "Failed serializing active notifications", e);
            return errorResponse(e);
        }
    }

    public JSONObject replyToNotification(String key, String message) {
        if (!isConnected()) {
            return retryableNotConnectedError();
        }
        String cleanKey = key != null ? key.trim() : "";
        String cleanMessage = message != null ? message.trim() : "";
        if (cleanKey.isEmpty()) {
            return errorResponse("'key' is required");
        }
        if (cleanMessage.isEmpty()) {
            return errorResponse("'message' is required");
        }

        StatusBarNotification target;
        try {
            target = findActiveByKey(cleanKey);
        } catch (SecurityException se) {
            Log.w(TAG, "findActiveByKey denied during reply", se);
            return errorResponse("notification listener permission denied");
        } catch (Exception e) {
            Log.w(TAG, "findActiveByKey failed during reply", e);
            return errorResponse(e);
        }

        if (target == null) {
            return errorResponse("notification_not_found");
        }

        Notification notification = target.getNotification();
        Notification.Action replyAction = findReplyAction(notification);
        if (replyAction == null || replyAction.actionIntent == null) {
            return errorResponse("reply_not_supported");
        }

        RemoteInput[] remoteInputs = replyAction.getRemoteInputs();
        if (remoteInputs == null || remoteInputs.length == 0) {
            return errorResponse("reply_not_supported");
        }

        Bundle resultsBundle = new Bundle();
        boolean populated = false;
        for (RemoteInput ri : remoteInputs) {
            if (ri == null) {
                continue;
            }
            String resultKey = ri.getResultKey();
            if (resultKey == null || resultKey.trim().isEmpty()) {
                continue;
            }
            if (isDataOnlyCompat(ri)) {
                continue;
            }
            if (ri.getAllowFreeFormInput()) {
                resultsBundle.putCharSequence(resultKey, cleanMessage);
                populated = true;
            }
        }
        if (!populated) {
            for (RemoteInput ri : remoteInputs) {
                if (ri == null) {
                    continue;
                }
                String resultKey = ri.getResultKey();
                if (resultKey != null && !resultKey.trim().isEmpty()) {
                    resultsBundle.putCharSequence(resultKey, cleanMessage);
                    populated = true;
                    break;
                }
            }
        }
        if (!populated) {
            return errorResponse("reply_not_supported");
        }

        Intent fillInIntent = new Intent();
        RemoteInput.addResultsToIntent(remoteInputs, fillInIntent, resultsBundle);
        if (Build.VERSION.SDK_INT >= 28) {
            setResultsSourceFreeForm(fillInIntent);
        }

        try {
            replyAction.actionIntent.send(this, 0, fillInIntent);
        } catch (PendingIntent.CanceledException ce) {
            Log.w(TAG, "Notification reply PendingIntent was canceled for key=" + cleanKey, ce);
            return errorResponse("reply action intent was canceled");
        } catch (SecurityException se) {
            Log.w(TAG, "Notification reply PendingIntent denied for key=" + cleanKey, se);
            return errorResponse("reply action permission denied");
        } catch (Exception e) {
            Log.w(TAG, "Failed sending notification reply for key=" + cleanKey, e);
            return errorResponse(e);
        }

        try {
            String pkg = target.getPackageName() != null ? target.getPackageName() : "";
            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", "notifications_reply");
            resp.put("key", cleanKey);
            resp.put("package", pkg);
            resp.put("app_label", resolveAppLabel(getPackageManager(), pkg));
            resp.put("message_length", cleanMessage.length());
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "Failed building notifications_reply response JSON", e);
            return errorResponse(e);
        }
    }

    public JSONObject dismissNotification(String key) {
        if (!isConnected()) {
            return retryableNotConnectedError();
        }
        String cleanKey = key != null ? key.trim() : "";
        if (cleanKey.isEmpty()) {
            return errorResponse("'key' is required");
        }

        StatusBarNotification target;
        try {
            target = findActiveByKey(cleanKey);
        } catch (SecurityException se) {
            Log.w(TAG, "findActiveByKey denied during dismiss", se);
            return errorResponse("notification listener permission denied");
        } catch (Exception e) {
            Log.w(TAG, "findActiveByKey failed during dismiss", e);
            return errorResponse(e);
        }

        if (target == null) {
            return errorResponse("notification_not_found");
        }
        if (!target.isClearable()) {
            return errorResponse("notification_not_clearable");
        }

        try {
            cancelNotification(cleanKey);
        } catch (SecurityException se) {
            Log.w(TAG, "cancelNotification denied for key=" + cleanKey, se);
            return errorResponse("notification listener permission denied");
        } catch (Exception e) {
            Log.w(TAG, "cancelNotification failed for key=" + cleanKey, e);
            return errorResponse(e);
        }

        try {
            String pkg = target.getPackageName() != null ? target.getPackageName() : "";
            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", "notifications_dismiss");
            resp.put("key", cleanKey);
            resp.put("package", pkg);
            resp.put("app_label", resolveAppLabel(getPackageManager(), pkg));
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "Failed building notifications_dismiss response JSON", e);
            return errorResponse(e);
        }
    }

    private StatusBarNotification findActiveByKey(String key) {
        StatusBarNotification[] active = getActiveNotifications();
        if (active == null) {
            return null;
        }
        for (StatusBarNotification sbn : active) {
            if (sbn != null && key.equals(sbn.getKey())) {
                return sbn;
            }
        }
        return null;
    }

    private JSONObject serializeNotification(PackageManager pm, StatusBarNotification sbn) throws Exception {
        String pkg = sbn.getPackageName() != null ? sbn.getPackageName() : "";
        String key = sbn.getKey() != null ? sbn.getKey() : "";
        Notification n = sbn.getNotification();
        String category = (n != null && n.category != null) ? n.category : "";
        String title = extractSafeTitle(n);
        String text = extractSafeText(n);
        boolean canReply = n != null && findReplyAction(n) != null;

        JSONObject item = new JSONObject();
        item.put("key", key);
        item.put("package", pkg);
        item.put("app_label", resolveAppLabel(pm, pkg));
        item.put("post_time", sbn.getPostTime());
        item.put("ongoing", sbn.isOngoing());
        item.put("clearable", sbn.isClearable());
        item.put("category", category);
        item.put("title", title);
        item.put("text", text);
        item.put("can_reply", canReply);
        return item;
    }

    private static String extractSafeTitle(Notification notification) {
        if (notification == null || notification.extras == null) {
            return "";
        }
        Bundle extras = notification.extras;
        CharSequence raw = extras.getCharSequence(Notification.EXTRA_TITLE);
        if (isBlankCharSeq(raw)) {
            raw = extras.getCharSequence(Notification.EXTRA_TITLE_BIG);
        }
        if (isBlankCharSeq(raw)) {
            raw = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE);
        }
        if (isBlankCharSeq(raw)) {
            return "";
        }
        String redacted = redactMultiline(raw.toString().trim());
        return truncate(redacted, MAX_TITLE_CHARS);
    }

    private static String extractSafeText(Notification notification) {
        if (notification == null || notification.extras == null) {
            return "";
        }
        Bundle extras = notification.extras;

        String messagingText = extractMessagesText(extras);
        if (!messagingText.isEmpty()) {
            return truncate(redactMultiline(messagingText), MAX_TEXT_CHARS);
        }

        CharSequence bigText = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
        if (!isBlankCharSeq(bigText)) {
            return truncate(redactMultiline(bigText.toString().trim()), MAX_TEXT_CHARS);
        }

        CharSequence text = extras.getCharSequence(Notification.EXTRA_TEXT);
        if (!isBlankCharSeq(text)) {
            return truncate(redactMultiline(text.toString().trim()), MAX_TEXT_CHARS);
        }

        CharSequence[] lines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (lines != null && lines.length > 0) {
            StringBuilder sb = new StringBuilder();
            for (CharSequence line : lines) {
                if (isBlankCharSeq(line)) {
                    continue;
                }
                String safeLine = redactMultiline(line.toString().trim());
                if (safeLine.isEmpty()) {
                    continue;
                }
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(safeLine);
            }
            if (sb.length() > 0) {
                return truncate(redactMultiline(sb.toString()), MAX_TEXT_CHARS);
            }
        }
        return "";
    }

    private static String extractMessagesText(Bundle extras) {
        Parcelable[] rawMessages = getParcelableArrayCompat(extras, Notification.EXTRA_MESSAGES);
        if (rawMessages == null || rawMessages.length == 0) {
            return "";
        }
        int startIdx = Math.max(0, rawMessages.length - MAX_EXTRACTED_MESSAGES);
        StringBuilder sb = new StringBuilder();
        for (int i = startIdx; i < rawMessages.length; i++) {
            Parcelable p = rawMessages[i];
            if (!(p instanceof Bundle)) {
                continue;
            }
            Bundle msgBundle = (Bundle) p;
            CharSequence msgText = msgBundle.getCharSequence("text");
            CharSequence sender = msgBundle.getCharSequence("sender");
            if (isBlankCharSeq(sender) && Build.VERSION.SDK_INT >= 28) {
                sender = extractPersonName(msgBundle);
            }

            String safeMsg = !isBlankCharSeq(msgText) ? redactMultiline(msgText.toString().trim()) : "";
            if (safeMsg.isEmpty()) {
                String mimeType = msgBundle.getString("type");
                if (mimeType != null && !mimeType.trim().isEmpty()) {
                    safeMsg = "[media]";
                } else {
                    continue;
                }
            }
            String safeSender = !isBlankCharSeq(sender) ? redactMultiline(sender.toString().trim()) : "";
            if (sb.length() > 0) {
                sb.append('\n');
            }
            if (!safeSender.isEmpty()) {
                sb.append(safeSender).append(": ").append(safeMsg);
            } else {
                sb.append(safeMsg);
            }
        }
        return sb.toString();
    }

    @TargetApi(28)
    private static CharSequence extractPersonName(Bundle msgBundle) {
        try {
            Person person = getParcelableCompat(msgBundle, "sender_person", Person.class);
            if (person != null) {
                return person.getName();
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed reading sender_person from notification message bundle", e);
        }
        return null;
    }

    private static Notification.Action findReplyAction(Notification notification) {
        if (notification == null || notification.actions == null) {
            return null;
        }
        // Pass 1: Prefer actions with free-form RemoteInput and valid resultKey.
        for (Notification.Action action : notification.actions) {
            if (action == null || action.actionIntent == null) {
                continue;
            }
            RemoteInput[] inputs = action.getRemoteInputs();
            if (inputs == null || inputs.length == 0) {
                continue;
            }
            for (RemoteInput ri : inputs) {
                if (ri != null && !isDataOnlyCompat(ri)
                        && ri.getAllowFreeFormInput() && hasValidResultKey(ri)) {
                    return action;
                }
            }
        }
        // Pass 2: Fallback to first action with non-empty RemoteInput[] and valid resultKey.
        for (Notification.Action action : notification.actions) {
            if (action == null || action.actionIntent == null) {
                continue;
            }
            RemoteInput[] inputs = action.getRemoteInputs();
            if (inputs == null || inputs.length == 0) {
                continue;
            }
            for (RemoteInput ri : inputs) {
                if (ri != null && hasValidResultKey(ri)) {
                    return action;
                }
            }
        }
        return null;
    }

    private static boolean hasValidResultKey(RemoteInput ri) {
        String key = ri.getResultKey();
        return key != null && !key.trim().isEmpty();
    }

    private static boolean isDataOnlyCompat(RemoteInput ri) {
        if (Build.VERSION.SDK_INT >= 26) {
            return ri.isDataOnly();
        }
        return false;
    }

    @TargetApi(28)
    private static void setResultsSourceFreeForm(Intent intent) {
        RemoteInput.setResultsSource(intent, RemoteInput.SOURCE_FREE_FORM_INPUT);
    }

    @SuppressWarnings("deprecation")
    private static Parcelable[] getParcelableArrayCompat(Bundle extras, String key) {
        if (Build.VERSION.SDK_INT >= 33) {
            return extras.getParcelableArray(key, Parcelable.class);
        }
        return extras.getParcelableArray(key);
    }

    @SuppressWarnings("deprecation")
    private static <T extends Parcelable> T getParcelableCompat(Bundle bundle, String key, Class<T> clazz) {
        if (Build.VERSION.SDK_INT >= 33) {
            return bundle.getParcelable(key, clazz);
        }
        Parcelable p = bundle.getParcelable(key);
        return clazz.isInstance(p) ? clazz.cast(p) : null;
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

    private static String redactMultiline(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String[] lines = input.split("\\r?\\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) {
                sb.append('\n');
            }
            String redactedLine = SensitiveDataRedactor.redactLine(lines[i]);
            if (redactedLine != null) {
                sb.append(redactedLine);
            }
        }
        String finalRedacted = SensitiveDataRedactor.redactLine(sb.toString());
        return finalRedacted != null ? finalRedacted.trim() : "";
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        if (s.length() <= maxLen) {
            return s;
        }
        return s.substring(0, maxLen);
    }

    private static boolean isBlankCharSeq(CharSequence cs) {
        return cs == null || cs.toString().trim().isEmpty();
    }

    private static JSONObject retryableNotConnectedError() {
        JSONObject resp = new JSONObject();
        try {
            resp.put("ok", false);
            resp.put("error", "notification_listener_not_connected");
            resp.put("retryable", true);
            resp.put("message", "Notification listener is not bound yet; please retry shortly.");
        } catch (Exception e) {
            Log.w(TAG, "Failed constructing retryable error JSON", e);
        }
        return resp;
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
