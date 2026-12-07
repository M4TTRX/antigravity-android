package com.agy.gateway.handlers;

import android.Manifest;
import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.provider.ContactsContract;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Gateway handler for searching device contacts via ContentResolver.
 */
public final class ContactsHandler {

    private static final String TAG = "ContactsHandler";
    private static final int DEFAULT_LIMIT = 10;
    private static final int MIN_LIMIT = 1;
    private static final int MAX_LIMIT = 25;

    private final Context context;

    public ContactsHandler(Context context) {
        Context appCtx = context != null ? context.getApplicationContext() : null;
        this.context = appCtx != null ? appCtx : context;
    }

    public JSONObject handleContactsSearch(JSONObject payload) {
        if (context == null) {
            return errorResponse("context unavailable");
        }
        JSONObject req = payload != null ? payload : new JSONObject();
        try {
            String query = optTrimmedString(req, "query");
            if (query.isEmpty()) {
                return errorResponse("'query' is required");
            }

            int limit = DEFAULT_LIMIT;
            if (req.has("limit") && !req.isNull("limit")) {
                Integer parsedLimit = parseIntField(req, "limit");
                if (parsedLimit == null) {
                    return errorResponse("'limit' must be an integer");
                }
                limit = Math.max(MIN_LIMIT, Math.min(MAX_LIMIT, parsedLimit.intValue()));
            }

            if (!PhonePermissionHelper.hasPermission(context, Manifest.permission.READ_CONTACTS)) {
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, Manifest.permission.READ_CONTACTS, "contacts_search", false);
            }

            ContentResolver cr = context.getContentResolver();
            if (cr == null) {
                return errorResponse("ContentResolver unavailable");
            }

            String[] projection = new String[]{
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                    ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER,
                    ContactsContract.CommonDataKinds.Phone.TYPE,
                    ContactsContract.CommonDataKinds.Phone.LABEL
            };

            String likePattern = "%" + query + "%";
            String digitsOnly = stripNonDigits(query);
            String selection;
            String[] selectionArgs;
            if (digitsOnly.length() >= 3 && !digitsOnly.equals(query)) {
                selection = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ? OR "
                        + ContactsContract.CommonDataKinds.Phone.NUMBER + " LIKE ? OR "
                        + ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER + " LIKE ? OR "
                        + ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER + " LIKE ?";
                selectionArgs = new String[]{likePattern, likePattern, likePattern, "%" + digitsOnly + "%"};
            } else {
                selection = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ? OR "
                        + ContactsContract.CommonDataKinds.Phone.NUMBER + " LIKE ? OR "
                        + ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER + " LIKE ?";
                selectionArgs = new String[]{likePattern, likePattern, likePattern};
            }

            String sortOrder = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " COLLATE NOCASE ASC";
            boolean verifyWildcardChars = query.indexOf('%') >= 0 || query.indexOf('_') >= 0;

            JSONArray contactsArr = new JSONArray();
            Set<String> seen = new HashSet<>();
            Cursor cursor = null;
            try {
                cursor = cr.query(
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        projection,
                        selection,
                        selectionArgs,
                        sortOrder);
                if (cursor != null) {
                    int nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME);
                    int numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER);
                    int normIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER);
                    int typeIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE);
                    int labelIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL);

                    while (cursor.moveToNext() && contactsArr.length() < limit) {
                        String name = readTrimmedColumn(cursor, nameIdx);
                        String number = readTrimmedColumn(cursor, numIdx);
                        String normalized = readTrimmedColumn(cursor, normIdx);

                        if (number.isEmpty() && normalized.isEmpty()) {
                            continue;
                        }
                        if (verifyWildcardChars && !matchesLiteralQuery(query, name, number, normalized)) {
                            continue;
                        }

                        int typeCode = ContactsContract.CommonDataKinds.Phone.TYPE_OTHER;
                        if (typeIdx >= 0 && !cursor.isNull(typeIdx)) {
                            typeCode = cursor.getInt(typeIdx);
                        }
                        String customLabel = readTrimmedColumn(cursor, labelIdx);
                        String typeName = mapPhoneType(typeCode, customLabel);

                        String dedupNumber = !normalized.isEmpty() ? normalized : stripNonDialable(number);
                        String dedupKey = name.toLowerCase(Locale.US) + "|" + dedupNumber;
                        if (!seen.add(dedupKey)) {
                            continue;
                        }

                        JSONObject item = new JSONObject();
                        item.put("name", name);
                        item.put("number", number);
                        item.put("normalized_number", normalized);
                        item.put("type", typeName);
                        contactsArr.put(item);
                    }
                }
            } catch (SecurityException se) {
                Log.w(TAG, "contacts_search denied READ_CONTACTS", se);
                return PhonePermissionHelper.permissionRequiredResponse(
                        context, Manifest.permission.READ_CONTACTS, "contacts_search", false);
            } finally {
                if (cursor != null) {
                    try {
                        cursor.close();
                    } catch (Exception e) {
                        Log.w(TAG, "Failed closing contacts cursor", e);
                    }
                }
            }

            JSONObject resp = new JSONObject();
            resp.put("ok", true);
            resp.put("query", query);
            resp.put("count", contactsArr.length());
            resp.put("contacts", contactsArr);
            return resp;
        } catch (Exception e) {
            Log.w(TAG, "contacts_search failed", e);
            return errorResponse(e);
        }
    }

    private static boolean matchesLiteralQuery(String query, String name, String number, String normalized) {
        return containsIgnoreCase(name, query)
                || containsIgnoreCase(number, query)
                || containsIgnoreCase(normalized, query);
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

    private static String readTrimmedColumn(Cursor cursor, int idx) {
        if (idx < 0 || cursor.isNull(idx)) {
            return "";
        }
        String val = cursor.getString(idx);
        return val != null ? val.trim() : "";
    }

    private static String stripNonDigits(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replaceAll("[^0-9]", "");
    }

    private static String stripNonDialable(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replaceAll("[^0-9+*#]", "");
    }

    private static String mapPhoneType(int type, String customLabel) {
        switch (type) {
            case ContactsContract.CommonDataKinds.Phone.TYPE_CUSTOM:
                return !customLabel.isEmpty() ? customLabel.toLowerCase(Locale.US) : "custom";
            case ContactsContract.CommonDataKinds.Phone.TYPE_HOME:
                return "home";
            case ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE:
                return "mobile";
            case ContactsContract.CommonDataKinds.Phone.TYPE_WORK:
                return "work";
            case ContactsContract.CommonDataKinds.Phone.TYPE_FAX_WORK:
                return "fax_work";
            case ContactsContract.CommonDataKinds.Phone.TYPE_FAX_HOME:
                return "fax_home";
            case ContactsContract.CommonDataKinds.Phone.TYPE_PAGER:
                return "pager";
            case ContactsContract.CommonDataKinds.Phone.TYPE_CALLBACK:
                return "callback";
            case ContactsContract.CommonDataKinds.Phone.TYPE_CAR:
                return "car";
            case ContactsContract.CommonDataKinds.Phone.TYPE_COMPANY_MAIN:
                return "company_main";
            case ContactsContract.CommonDataKinds.Phone.TYPE_ISDN:
                return "isdn";
            case ContactsContract.CommonDataKinds.Phone.TYPE_MAIN:
                return "main";
            case ContactsContract.CommonDataKinds.Phone.TYPE_OTHER_FAX:
                return "other_fax";
            case ContactsContract.CommonDataKinds.Phone.TYPE_RADIO:
                return "radio";
            case ContactsContract.CommonDataKinds.Phone.TYPE_TELEX:
                return "telex";
            case ContactsContract.CommonDataKinds.Phone.TYPE_TTY_TDD:
                return "tty_tdd";
            case ContactsContract.CommonDataKinds.Phone.TYPE_WORK_MOBILE:
                return "work_mobile";
            case ContactsContract.CommonDataKinds.Phone.TYPE_WORK_PAGER:
                return "work_pager";
            case ContactsContract.CommonDataKinds.Phone.TYPE_ASSISTANT:
                return "assistant";
            case ContactsContract.CommonDataKinds.Phone.TYPE_MMS:
                return "mms";
            case ContactsContract.CommonDataKinds.Phone.TYPE_OTHER:
            default:
                return "other";
        }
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
