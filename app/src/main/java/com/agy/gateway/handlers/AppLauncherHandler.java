package com.agy.gateway.handlers;

import android.Manifest;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Gateway handler for listing/launching installed apps, opening Maps, and opening Camera.
 */
public final class AppLauncherHandler {

    private static final String TAG = "AppLauncherHandler";
    private static final int DEFAULT_APP_LIST_LIMIT = 200;
    private static final int MIN_APP_LIST_LIMIT = 1;
    private static final int MAX_APP_LIST_LIMIT = 200;
    private static final int MAX_AMBIGUOUS_MATCHES = 10;
    private static final int MAX_CAMERA_TIMER_SECONDS = 30;

    private final Context context;

    private static final class AppEntry {
        final String packageName;
        final String label;
        final String activityName;

        AppEntry(String packageName, String label, String activityName) {
            this.packageName = packageName;
            this.label = label;
            this.activityName = activityName;
        }
    }

    public AppLauncherHandler(Context context) {
        Context appCtx = context != null ? context.getApplicationContext() : null;
        this.context = appCtx != null ? appCtx : context;
    }

    public JSONObject handleAppList(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) {
                return errorResponse("PackageManager unavailable");
            }

            String query = optTrimmedString(req, "query");
            int limit = DEFAULT_APP_LIST_LIMIT;
            if (req.has("limit") && !req.isNull("limit")) {
                Integer parsedLimit = parseIntField(req, "limit");
                if (parsedLimit == null) {
                    return errorResponse("'limit' must be an integer");
                }
                limit = Math.max(MIN_APP_LIST_LIMIT, Math.min(MAX_APP_LIST_LIMIT, parsedLimit.intValue()));
            }

            List<AppEntry> allApps = queryLauncherApps(pm);
            List<AppEntry> filtered = new ArrayList<>();
            for (AppEntry entry : allApps) {
                if (query.isEmpty()
                        || containsIgnoreCase(entry.label, query)
                        || containsIgnoreCase(entry.packageName, query)
                        || containsIgnoreCase(entry.activityName, query)) {
                    filtered.add(entry);
                }
            }

            JSONArray appsArr = new JSONArray();
            int count = Math.min(limit, filtered.size());
            for (int i = 0; i < count; i++) {
                appsArr.put(appEntryToJson(filtered.get(i)));
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("count", appsArr.length());
            resp.put("total", filtered.size());
            if (!query.isEmpty()) {
                resp.put("query", query);
            }
            resp.put("apps", appsArr);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "app_list failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleAppLaunch(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            PackageManager pm = context.getPackageManager();
            if (pm == null) {
                return errorResponse("PackageManager unavailable");
            }

            String pkgHint = firstNonEmpty(
                    optTrimmedString(req, "package"),
                    optTrimmedString(req, "package_name"));
            String target = firstNonEmpty(
                    optTrimmedString(req, "app"),
                    optTrimmedString(req, "target"),
                    optTrimmedString(req, "name"),
                    optTrimmedString(req, "query"),
                    pkgHint);
            if (target.isEmpty()) {
                return errorResponse("'app' or 'package' is required");
            }

            List<AppEntry> allApps = queryLauncherApps(pm);

            // Priority 1a: Explicit package field exact match
            if (!pkgHint.isEmpty()) {
                AppEntry pkgMatch = findExactPackage(allApps, pkgHint);
                if (pkgMatch != null) {
                    return launchAppEntry(pm, pkgMatch, true);
                }
                Intent directPkgIntent = pm.getLaunchIntentForPackage(pkgHint);
                if (directPkgIntent != null) {
                    return launchDirectPackageIntent(pm, pkgHint, directPkgIntent);
                }
            }

            // Priority 1b: Exact package name match on target
            AppEntry exactPkg = findExactPackage(allApps, target);
            if (exactPkg != null) {
                return launchAppEntry(pm, exactPkg, true);
            }
            if (target.indexOf('.') >= 0) {
                Intent directTargetIntent = pm.getLaunchIntentForPackage(target);
                if (directTargetIntent != null) {
                    return launchDirectPackageIntent(pm, target, directTargetIntent);
                }
            }

            // Priority 2: Exact case-insensitive label match
            List<AppEntry> exactLabelMatches = new ArrayList<>();
            for (AppEntry entry : allApps) {
                if (entry.label.equalsIgnoreCase(target)) {
                    exactLabelMatches.add(entry);
                }
            }
            if (!exactLabelMatches.isEmpty()) {
                List<AppEntry> distinctByPkg = deduplicateByPackage(exactLabelMatches);
                if (distinctByPkg.size() == 1) {
                    return launchAppEntry(pm, exactLabelMatches.get(0), exactLabelMatches.size() > 1);
                }
                return ambiguousAppResponse(target, distinctByPkg);
            }

            // Priority 3: Case-insensitive substring match against label or package
            List<AppEntry> substringMatches = new ArrayList<>();
            for (AppEntry entry : allApps) {
                if (containsIgnoreCase(entry.label, target)
                        || containsIgnoreCase(entry.packageName, target)) {
                    substringMatches.add(entry);
                }
            }
            if (substringMatches.isEmpty()) {
                JSONObject notFound = new JSONObject();
                notFound.put("ok", false);
                notFound.put("error", "app_not_found");
                notFound.put("query", target);
                return notFound;
            }

            List<AppEntry> distinctSubMatches = deduplicateByPackage(substringMatches);
            if (distinctSubMatches.size() == 1) {
                return launchAppEntry(pm, substringMatches.get(0), substringMatches.size() > 1);
            }
            return ambiguousAppResponse(target, distinctSubMatches);
        } catch (Exception e) {
            Log.w(TAG, "app_launch failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleMapsOpen(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String query = firstNonEmpty(
                    optTrimmedString(req, "query"),
                    optTrimmedString(req, "destination"),
                    optTrimmedString(req, "address"),
                    optTrimmedString(req, "location"));
            if (query.isEmpty()) {
                return errorResponse("'query' or 'destination' is required");
            }

            String modeRaw = optTrimmedString(req, "mode").toLowerCase(Locale.US);
            boolean navigate;
            String canonicalMode;
            if (modeRaw.isEmpty() || "search".equals(modeRaw) || "view".equals(modeRaw)) {
                navigate = false;
                canonicalMode = "search";
            } else if ("navigate".equals(modeRaw)
                    || "navigation".equals(modeRaw)
                    || "nav".equals(modeRaw)
                    || "directions".equals(modeRaw)) {
                navigate = true;
                canonicalMode = "navigate";
            } else {
                return errorResponse("invalid 'mode': expected 'search', 'view', or 'navigate'");
            }

            String travelModeRaw = optTrimmedString(req, "travel_mode").toLowerCase(Locale.US);
            String travelMode = "";
            if (!travelModeRaw.isEmpty()) {
                travelMode = normalizeTravelMode(travelModeRaw);
                if (travelMode == null) {
                    return errorResponse("invalid 'travel_mode': expected 'd', 'w', 'b', or 'r'");
                }
            }

            String encodedQuery = Uri.encode(query);
            List<String> candidateUris = new ArrayList<>();
            if (navigate) {
                String navUri = "google.navigation:q=" + encodedQuery
                        + (!travelMode.isEmpty() ? "&mode=" + Uri.encode(travelMode) : "");
                candidateUris.add(navUri);
            }
            candidateUris.add("geo:0,0?q=" + encodedQuery);
            candidateUris.add("https://maps.google.com/?q=" + encodedQuery);

            String launchedUri = launchFirstAvailableViewUri(candidateUris);
            if (launchedUri == null) {
                return errorResponse("no maps or browser app available");
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", "maps_open");
            resp.put("query", query);
            resp.put("mode", canonicalMode);
            if (!travelMode.isEmpty()) {
                resp.put("travel_mode", travelMode);
            }
            resp.put("uri", launchedUri);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "maps_open failed", e);
            return errorResponse(e);
        }
    }

    public JSONObject handleCameraOpen(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String modeRaw = optTrimmedString(req, "mode").toLowerCase(Locale.US);
            if (modeRaw.isEmpty()) {
                modeRaw = "photo";
            }

            String intentAction;
            boolean selfie = false;
            switch (modeRaw) {
                case "photo":
                    intentAction = MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA;
                    break;
                case "selfie":
                    intentAction = MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA;
                    selfie = true;
                    break;
                case "video":
                    intentAction = MediaStore.INTENT_ACTION_VIDEO_CAMERA;
                    break;
                default:
                    return errorResponse("invalid 'mode': expected 'photo', 'video', or 'selfie'");
            }

            int timerSeconds = 0;
            if (req.has("timer_seconds") && !req.isNull("timer_seconds")) {
                Integer parsedTimer = parseIntField(req, "timer_seconds");
                if (parsedTimer == null
                        || parsedTimer.intValue() < 0
                        || parsedTimer.intValue() > MAX_CAMERA_TIMER_SECONDS) {
                    return errorResponse("'timer_seconds' must be an integer between 0 and " + MAX_CAMERA_TIMER_SECONDS);
                }
                timerSeconds = parsedTimer.intValue();
            }

            Intent intent = new Intent(intentAction);
            if (selfie) {
                intent.putExtra("android.intent.extras.CAMERA_FACING", 1);
                intent.putExtra("android.intent.extras.LENS_FACING_FRONT", 1);
                intent.putExtra("android.intent.extra.USE_FRONT_CAMERA", true);
            }
            if (timerSeconds > 0) {
                intent.putExtra("android.intent.extra.TIMER_DURATION_SECONDS", timerSeconds);
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            try {
                context.startActivity(intent);
            } catch (SecurityException se) {
                Log.w(TAG, "camera_open denied CAMERA permission", se);
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, Manifest.permission.CAMERA, "camera_open", false);
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("action", "camera_open");
            resp.put("mode", modeRaw);
            resp.put("intent_action", intentAction);
            if (timerSeconds > 0) {
                resp.put("timer_seconds", timerSeconds);
            }
            return resp;
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "camera_open: no camera app available", e);
            return errorResponse("no camera app available");
        } catch (Exception e) {
            Log.w(TAG, "camera_open failed", e);
            return errorResponse(e);
        }
    }

    private JSONObject launchAppEntry(PackageManager pm, AppEntry entry, boolean preferPackageLaunch)
            throws Exception {
        Intent intent = null;
        if (!preferPackageLaunch && !entry.activityName.isEmpty()) {
            intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            intent.setComponent(new ComponentName(entry.packageName, entry.activityName));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                context.startActivity(intent);
                return appLaunchedResponse(entry);
            } catch (ActivityNotFoundException | SecurityException e) {
                Log.w(TAG, "Explicit launcher component launch failed for package=" + entry.packageName, e);
                intent = null;
            }
        }

        if (intent == null) {
            intent = pm.getLaunchIntentForPackage(entry.packageName);
        }
        if (intent == null && !entry.activityName.isEmpty()) {
            intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            intent.setComponent(new ComponentName(entry.packageName, entry.activityName));
        }
        if (intent == null) {
            return errorResponse("no launch intent for package: " + entry.packageName);
        }

        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "app_launch activity not found for package=" + entry.packageName, e);
            return errorResponse("unable to launch package: " + entry.packageName);
        }
        return appLaunchedResponse(entry);
    }

    private JSONObject launchDirectPackageIntent(PackageManager pm, String packageName, Intent launchIntent)
            throws Exception {
        String label = packageName;
        try {
            CharSequence appLabel = pm.getApplicationLabel(
                    pm.getApplicationInfo(packageName, 0));
            if (appLabel != null && !appLabel.toString().trim().isEmpty()) {
                label = appLabel.toString().trim();
            }
        } catch (Exception e) {
            Log.w(TAG, "getApplicationLabel failed for package=" + packageName, e);
        }
        String activityName = "";
        if (launchIntent.getComponent() != null) {
            activityName = launchIntent.getComponent().getClassName();
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            context.startActivity(launchIntent);
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "Direct package launch failed for package=" + packageName, e);
            return errorResponse("unable to launch package: " + packageName);
        }
        return appLaunchedResponse(new AppEntry(packageName, label, activityName));
    }

    private static JSONObject appLaunchedResponse(AppEntry entry) throws Exception {
        JSONObject resp = new JSONObject();
        resp.put("ok", true);
        resp.put("action", "app_launch");
        resp.put("package", entry.packageName);
        resp.put("label", entry.label);
        if (!entry.activityName.isEmpty()) {
            resp.put("activity", entry.activityName);
        }
        return resp;
    }

    private static JSONObject ambiguousAppResponse(String query, List<AppEntry> matches) throws Exception {
        JSONArray arr = new JSONArray();
        int cap = Math.min(MAX_AMBIGUOUS_MATCHES, matches.size());
        for (int i = 0; i < cap; i++) {
            arr.put(appEntryToJson(matches.get(i)));
        }
        JSONObject resp = new JSONObject();
        resp.put("ok", false);
        resp.put("error", "ambiguous_app");
        resp.put("ambiguous_app", true);
        resp.put("query", query);
        resp.put("count", matches.size());
        resp.put("matches", arr);
        return resp;
    }

    private String launchFirstAvailableViewUri(List<String> candidateUris) {
        for (String uriStr : candidateUris) {
            if (uriStr == null || uriStr.isEmpty()) {
                continue;
            }
            try {
                Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(uriStr));
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
                return uriStr;
            } catch (ActivityNotFoundException e) {
                Log.w(TAG, "No handler for URI scheme in maps_open", e);
            } catch (Exception e) {
                Log.w(TAG, "Failed launching URI in maps_open", e);
            }
        }
        return null;
    }

    private List<AppEntry> queryLauncherApps(PackageManager pm) {
        Intent launcherIntent = new Intent(Intent.ACTION_MAIN);
        launcherIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> resolved = pm.queryIntentActivities(launcherIntent, 0);
        List<AppEntry> result = new ArrayList<>();
        if (resolved == null) {
            return result;
        }
        Set<String> seenComponents = new HashSet<>();
        for (ResolveInfo ri : resolved) {
            if (ri == null || ri.activityInfo == null || ri.activityInfo.packageName == null) {
                continue;
            }
            String pkg = ri.activityInfo.packageName.trim();
            if (pkg.isEmpty()) {
                continue;
            }
            String actName = ri.activityInfo.name != null ? ri.activityInfo.name.trim() : "";
            String componentKey = pkg + "/" + actName;
            if (!seenComponents.add(componentKey)) {
                continue;
            }

            String label = "";
            try {
                CharSequence cs = ri.loadLabel(pm);
                if (cs != null) {
                    label = cs.toString().trim();
                }
            } catch (Exception e) {
                Log.w(TAG, "loadLabel failed for package=" + pkg, e);
            }
            if (label.isEmpty() && ri.activityInfo.applicationInfo != null) {
                try {
                    CharSequence cs = pm.getApplicationLabel(ri.activityInfo.applicationInfo);
                    if (cs != null) {
                        label = cs.toString().trim();
                    }
                } catch (Exception e) {
                    Log.w(TAG, "getApplicationLabel failed for package=" + pkg, e);
                }
            }
            if (label.isEmpty()) {
                label = pkg;
            }
            result.add(new AppEntry(pkg, label, actName));
        }

        Collections.sort(result, new Comparator<AppEntry>() {
            @Override
            public int compare(AppEntry a, AppEntry b) {
                int cmp = a.label.compareToIgnoreCase(b.label);
                if (cmp != 0) {
                    return cmp;
                }
                cmp = a.label.compareTo(b.label);
                if (cmp != 0) {
                    return cmp;
                }
                cmp = a.packageName.compareTo(b.packageName);
                if (cmp != 0) {
                    return cmp;
                }
                return a.activityName.compareTo(b.activityName);
            }
        });
        return result;
    }

    private static AppEntry findExactPackage(List<AppEntry> apps, String candidate) {
        for (AppEntry entry : apps) {
            if (entry.packageName.equals(candidate)) {
                return entry;
            }
        }
        for (AppEntry entry : apps) {
            if (entry.packageName.equalsIgnoreCase(candidate)) {
                return entry;
            }
        }
        return null;
    }

    private static List<AppEntry> deduplicateByPackage(List<AppEntry> entries) {
        Map<String, AppEntry> byPkg = new LinkedHashMap<>();
        for (AppEntry entry : entries) {
            if (!byPkg.containsKey(entry.packageName)) {
                byPkg.put(entry.packageName, entry);
            }
        }
        return new ArrayList<>(byPkg.values());
    }

    private static JSONObject appEntryToJson(AppEntry entry) throws Exception {
        JSONObject item = new JSONObject();
        item.put("package", entry.packageName);
        item.put("label", entry.label);
        item.put("activity", entry.activityName);
        return item;
    }

    private static String normalizeTravelMode(String raw) {
        switch (raw) {
            case "d":
            case "drive":
            case "driving":
            case "car":
                return "d";
            case "w":
            case "walk":
            case "walking":
                return "w";
            case "b":
            case "bike":
            case "bicycling":
            case "cycling":
                return "b";
            case "r":
            case "transit":
            case "public_transit":
                return "r";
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
