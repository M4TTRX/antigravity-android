package com.agy.gateway.handlers;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.AlarmClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Gateway handler for Android Clock timers and alarms via AlarmClock intents.
 */
public final class ClockHandler {

    private static final String TAG = "ClockHandler";
    private static final int MAX_TRACKED_TIMERS = 20;

    private final Context context;
    private final List<TimerEntry> trackedTimers = new ArrayList<>();
    private final AtomicInteger timerSeq = new AtomicInteger(0);

    private static final class TimerEntry {
        final String id;
        final String label;
        final int durationSec;
        final long startedAtMs;

        TimerEntry(String id, String label, int durationSec, long startedAtMs) {
            this.id = id;
            this.label = label;
            this.durationSec = durationSec;
            this.startedAtMs = startedAtMs;
        }
    }

    public ClockHandler(Context context) {
        Context appCtx = context != null ? context.getApplicationContext() : null;
        this.context = appCtx != null ? appCtx : context;
    }

    public JSONObject handleTimerSet(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            Integer seconds = parseIntField(req, "seconds");
            if (seconds == null || seconds <= 0) {
                return errorResponse("'seconds' must be an integer > 0");
            }
            String label = optTrimmedString(req, "label");
            boolean skipUi = req.optBoolean("skip_ui", true);

            Intent intent = new Intent(AlarmClock.ACTION_SET_TIMER);
            intent.putExtra(AlarmClock.EXTRA_LENGTH, seconds.intValue());
            if (!label.isEmpty()) {
                intent.putExtra(AlarmClock.EXTRA_MESSAGE, label);
            }
            intent.putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);

            String id = "timer_" + timerSeq.incrementAndGet();
            long nowMs = System.currentTimeMillis();
            TimerEntry entry = new TimerEntry(id, label, seconds.intValue(), nowMs);
            synchronized (trackedTimers) {
                while (trackedTimers.size() >= MAX_TRACKED_TIMERS) {
                    trackedTimers.remove(0);
                }
                trackedTimers.add(entry);
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("id", id);
            resp.put("seconds", seconds.intValue());
            resp.put("label", label);
            resp.put("skip_ui", skipUi);
            return resp;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "timer_set: no Clock app available", e);
            return errorResponse("no Clock app available to set timer");
        } catch (Exception e) {
            Log.w(TAG, "timer_set failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleTimerStatus(JSONObject payload) {
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String filterId = optTrimmedString(req, "id");
            List<TimerEntry> snapshot;
            synchronized (trackedTimers) {
                snapshot = new ArrayList<>(trackedTimers);
            }

            long nowMs = System.currentTimeMillis();
            JSONArray timersArr = new JSONArray();
            for (TimerEntry entry : snapshot) {
                if (!filterId.isEmpty() && !filterId.equals(entry.id)) {
                    continue;
                }
                long endMs = entry.startedAtMs + (entry.durationSec * 1000L);
                long diffMs = endMs - nowMs;
                long remainingSec = diffMs > 0L ? (diffMs + 999L) / 1000L : 0L;
                boolean expired = remainingSec == 0L;

                JSONObject item = new JSONObject();
                item.put("id", entry.id);
                item.put("label", entry.label);
                item.put("seconds", entry.durationSec);
                item.put("started_at_ms", entry.startedAtMs);
                item.put("remaining_sec", remainingSec);
                item.put("expired", expired);
                timersArr.put(item);
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("timers", timersArr);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "timer_status failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleTimerShow() {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        try {
            String launchedAction;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                try {
                    Intent showTimers = new Intent(AlarmClock.ACTION_SHOW_TIMERS);
                    showTimers.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(showTimers);
                    launchedAction = AlarmClock.ACTION_SHOW_TIMERS;
                } catch (ActivityNotFoundException e) {
                    Log.w(TAG, "ACTION_SHOW_TIMERS unavailable, falling back to ACTION_SHOW_ALARMS", e);
                    Intent fallback = new Intent(AlarmClock.ACTION_SHOW_ALARMS);
                    fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(fallback);
                    launchedAction = AlarmClock.ACTION_SHOW_ALARMS;
                }
            } else {
                Intent fallback = new Intent(AlarmClock.ACTION_SHOW_ALARMS);
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(fallback);
                launchedAction = AlarmClock.ACTION_SHOW_ALARMS;
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", launchedAction);
            return resp;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "timer_show: no Clock app available", e);
            return errorResponse("no Clock app available to show timers");
        } catch (Exception e) {
            Log.w(TAG, "timer_show failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleTimerDismiss(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                Log.w(TAG, "timer_dismiss requires Android 8.0 (API 26+)");
                return errorResponse("timer_dismiss requires Android 8.0 (API 26+)");
            }

            String id = optTrimmedString(req, "id");
            String label = optTrimmedString(req, "label");

            Intent intent = new Intent(AlarmClock.ACTION_DISMISS_TIMER);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);

            int dismissedCount = 0;
            synchronized (trackedTimers) {
                if (!id.isEmpty()) {
                    for (Iterator<TimerEntry> it = trackedTimers.iterator(); it.hasNext(); ) {
                        if (id.equals(it.next().id)) {
                            it.remove();
                            dismissedCount++;
                        }
                    }
                } else if (!label.isEmpty()) {
                    for (Iterator<TimerEntry> it = trackedTimers.iterator(); it.hasNext(); ) {
                        if (label.equalsIgnoreCase(it.next().label)) {
                            it.remove();
                            dismissedCount++;
                        }
                    }
                } else {
                    dismissedCount = trackedTimers.size();
                    trackedTimers.clear();
                }
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", AlarmClock.ACTION_DISMISS_TIMER);
            resp.put("dismissed_count", dismissedCount);
            if (!id.isEmpty()) {
                resp.put("id", id);
            }
            if (!label.isEmpty()) {
                resp.put("label", label);
            }
            return resp;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "timer_dismiss: no Clock app available", e);
            return errorResponse("no Clock app available to dismiss timer");
        } catch (Exception e) {
            Log.w(TAG, "timer_dismiss failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleAlarmSet(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            Integer hour = parseIntField(req, "hour");
            if (hour == null || hour < 0 || hour > 23) {
                return errorResponse("'hour' must be an integer between 0 and 23");
            }
            Integer minute = parseIntField(req, "minute");
            if (minute == null || minute < 0 || minute > 59) {
                return errorResponse("'minute' must be an integer between 0 and 59");
            }

            String label = optTrimmedString(req, "label");
            boolean skipUi = req.optBoolean("skip_ui", true);

            ArrayList<Integer> daysList = new ArrayList<>();
            if (req.has("days") && !req.isNull("days")) {
                JSONArray daysArr = req.optJSONArray("days");
                if (daysArr == null) {
                    return errorResponse("'days' must be an array");
                }
                for (int i = 0; i < daysArr.length(); i++) {
                    Integer dayInt = parseCalendarDay(daysArr.opt(i));
                    if (dayInt == null) {
                        return errorResponse("invalid day in 'days' at index " + i);
                    }
                    if (!daysList.contains(dayInt)) {
                        daysList.add(dayInt);
                    }
                }
            }

            Intent intent = new Intent(AlarmClock.ACTION_SET_ALARM);
            intent.putExtra(AlarmClock.EXTRA_HOUR, hour.intValue());
            intent.putExtra(AlarmClock.EXTRA_MINUTES, minute.intValue());
            if (!daysList.isEmpty()) {
                intent.putIntegerArrayListExtra(AlarmClock.EXTRA_DAYS, daysList);
            }
            if (!label.isEmpty()) {
                intent.putExtra(AlarmClock.EXTRA_MESSAGE, label);
            }
            intent.putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("hour", hour.intValue());
            resp.put("minute", minute.intValue());
            resp.put("label", label);
            resp.put("skip_ui", skipUi);
            if (!daysList.isEmpty()) {
                JSONArray daysOut = new JSONArray();
                for (Integer d : daysList) {
                    daysOut.put(d);
                }
                resp.put("days", daysOut);
            }
            return resp;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "alarm_set: no Clock app available", e);
            return errorResponse("no Clock app available to set alarm");
        } catch (Exception e) {
            Log.w(TAG, "alarm_set failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleAlarmShow() {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        try {
            Intent intent = new Intent(AlarmClock.ACTION_SHOW_ALARMS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", AlarmClock.ACTION_SHOW_ALARMS);
            return resp;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "alarm_show: no Clock app available", e);
            return errorResponse("no Clock app available to show alarms");
        } catch (Exception e) {
            Log.w(TAG, "alarm_show failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleAlarmDismiss(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String label = optTrimmedString(req, "label");
            if (label.isEmpty()) {
                label = optTrimmedString(req, "message");
            }
            String searchModeRaw = optTrimmedString(req, "search_mode");
            if (searchModeRaw.isEmpty()) {
                searchModeRaw = optTrimmedString(req, "mode");
            }

            String searchMode = null;
            if (!searchModeRaw.isEmpty()) {
                searchMode = resolveAlarmSearchMode(searchModeRaw);
                if (searchMode == null) {
                    return errorResponse("invalid 'search_mode': " + searchModeRaw);
                }
            }

            Integer hour = null;
            Integer minute = null;
            if (req.has("hour") && !req.isNull("hour")) {
                hour = parseIntField(req, "hour");
                if (hour == null || hour < 0 || hour > 23) {
                    return errorResponse("'hour' must be an integer between 0 and 23");
                }
            }
            if (req.has("minute") && !req.isNull("minute")) {
                minute = parseIntField(req, "minute");
                if (minute == null || minute < 0 || minute > 59) {
                    return errorResponse("'minute' must be an integer between 0 and 59");
                }
            }

            if (searchMode == null) {
                if (hour != null) {
                    searchMode = AlarmClock.ALARM_SEARCH_MODE_TIME;
                } else if (!label.isEmpty()) {
                    searchMode = AlarmClock.ALARM_SEARCH_MODE_LABEL;
                }
            }

            Intent intent = new Intent(AlarmClock.ACTION_DISMISS_ALARM);
            if (searchMode != null) {
                intent.putExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE, searchMode);
            }
            if (!label.isEmpty()) {
                intent.putExtra(AlarmClock.EXTRA_MESSAGE, label);
            }
            if (hour != null) {
                intent.putExtra(AlarmClock.EXTRA_HOUR, hour.intValue());
            }
            if (minute != null) {
                intent.putExtra(AlarmClock.EXTRA_MINUTES, minute.intValue());
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", AlarmClock.ACTION_DISMISS_ALARM);
            if (searchMode != null) {
                resp.put("search_mode", searchMode);
            }
            if (!label.isEmpty()) {
                resp.put("label", label);
            }
            return resp;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "alarm_dismiss: no Clock app available", e);
            return errorResponse("no Clock app available to dismiss alarm");
        } catch (Exception e) {
            Log.w(TAG, "alarm_dismiss failed", e);
            return errorResponse(e);
        }
    }

    private static String resolveAlarmSearchMode(String raw) {
        String lower = raw.trim().toLowerCase(Locale.US);
        switch (lower) {
            case "all":
            case AlarmClock.ALARM_SEARCH_MODE_ALL:
                return AlarmClock.ALARM_SEARCH_MODE_ALL;
            case "label":
            case AlarmClock.ALARM_SEARCH_MODE_LABEL:
                return AlarmClock.ALARM_SEARCH_MODE_LABEL;
            case "next":
            case AlarmClock.ALARM_SEARCH_MODE_NEXT:
                return AlarmClock.ALARM_SEARCH_MODE_NEXT;
            case "time":
            case AlarmClock.ALARM_SEARCH_MODE_TIME:
                return AlarmClock.ALARM_SEARCH_MODE_TIME;
            default:
                return null;
        }
    }

    private static Integer parseCalendarDay(Object item) {
        if (item == null || item == JSONObject.NULL) {
            return null;
        }
        if (item instanceof Number) {
            if (item instanceof Double || item instanceof Float) {
                double d = ((Number) item).doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.floor(d)) {
                    return null;
                }
            }
            int d = ((Number) item).intValue();
            return (d >= Calendar.SUNDAY && d <= Calendar.SATURDAY) ? d : null;
        }
        if (item instanceof String) {
            String s = ((String) item).trim().toLowerCase(Locale.US);
            switch (s) {
                case "sun":
                case "sunday":
                case "1":
                    return Calendar.SUNDAY;
                case "mon":
                case "monday":
                case "2":
                    return Calendar.MONDAY;
                case "tue":
                case "tues":
                case "tuesday":
                case "3":
                    return Calendar.TUESDAY;
                case "wed":
                case "wednesday":
                case "4":
                    return Calendar.WEDNESDAY;
                case "thu":
                case "thur":
                case "thurs":
                case "thursday":
                case "5":
                    return Calendar.THURSDAY;
                case "fri":
                case "friday":
                case "6":
                    return Calendar.FRIDAY;
                case "sat":
                case "saturday":
                case "7":
                    return Calendar.SATURDAY;
                default:
                    return null;
            }
        }
        return null;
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
            } catch (NumberFormatException ignored) {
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
        } catch (Exception ignored) {
        }
        return resp;
    }
}
