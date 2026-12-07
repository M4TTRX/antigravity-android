package com.agy.assistant;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * In-memory short-lived store for assistant handoff payloads and cache-scoped
 * temporary screenshot files. Payloads expire after 5 minutes and screenshots are
 * deleted immediately after being consumed or discarded.
 */
public final class AssistantPayloadStore {

    private static final String TAG = "AssistantPayloadStore";
    private static final String DIR_NAME = "assistant";
    private static final long PAYLOAD_TTL_MS = 5L * 60L * 1000L;
    private static final long STALE_FILE_MS = 10L * 60L * 1000L;
    private static final int MAX_SCREENSHOT_BYTES = 2 * 1024 * 1024;

    private static final Object LOCK = new Object();
    private static final Map<String, AssistantPayload> STORE = new HashMap<>();
    private static final SecureRandom RNG = new SecureRandom();

    private AssistantPayloadStore() {
    }

    public static String put(AssistantPayload payload) {
        if (payload == null) {
            return null;
        }
        String id = randomHex(16);
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            pruneExpiredLocked(now);
            STORE.put(id, payload);
        }
        return id;
    }

    public static AssistantPayload take(String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            pruneExpiredLocked(now);
            AssistantPayload payload = STORE.remove(id);
            if (payload == null) {
                return null;
            }
            if (now - payload.createdAtMs > PAYLOAD_TTL_MS) {
                deleteQuietly(payload.screenshotFile);
                return null;
            }
            return payload;
        }
    }

    public static File createScreenshotTempFile(Context context) {
        if (context == null) {
            return null;
        }
        File dir = new File(context.getApplicationContext().getCacheDir(), DIR_NAME);
        if (!dir.exists() && !dir.mkdirs()) {
            Log.w(TAG, "failed creating assistant cache directory: " + dir.getAbsolutePath());
            return null;
        }
        File file = new File(dir, "screen_" + randomHex(8) + ".png");
        try {
            if (file.createNewFile()) {
                file.setReadable(false, false);
                file.setReadable(true, true);
                file.setWritable(true, true);
            }
        } catch (IOException e) {
            Log.w(TAG, "failed creating temp screenshot file", e);
            return null;
        }
        return file;
    }

    public static String readScreenshotBase64AndDelete(Context context, File file) {
        if (context == null || file == null) {
            return null;
        }
        try {
            File baseDir = new File(context.getApplicationContext().getCacheDir(), DIR_NAME);
            String baseCanon = baseDir.getCanonicalPath() + File.separator;
            String fileCanon = file.getCanonicalPath();
            if (!fileCanon.startsWith(baseCanon) || !file.isFile()) {
                Log.w(TAG, "rejected invalid screenshot temp path");
                return null;
            }
            long len = file.length();
            if (len <= 0 || len > MAX_SCREENSHOT_BYTES) {
                Log.w(TAG, "screenshot size out of bounds: " + len);
                return null;
            }
            byte[] buf = new byte[8192];
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) len);
            try (FileInputStream in = new FileInputStream(file)) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    if (out.size() > MAX_SCREENSHOT_BYTES) {
                        Log.w(TAG, "screenshot exceeded max byte cap during read");
                        return null;
                    }
                }
            }
            return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            Log.w(TAG, "failed reading temp screenshot", e);
            return null;
        } finally {
            deleteQuietly(file);
        }
    }

    public static void deleteQuietly(File file) {
        if (file == null) {
            return;
        }
        try {
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "failed deleting temp screenshot: " + file.getName());
            }
        } catch (Exception e) {
            Log.w(TAG, "error deleting temp screenshot", e);
        }
    }

    public static void pruneStaleFilesAsync(final Context context) {
        if (context == null) {
            return;
        }
        final Context appCtx = context.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    File dir = new File(appCtx.getCacheDir(), DIR_NAME);
                    if (!dir.isDirectory()) {
                        return;
                    }
                    File[] files = dir.listFiles();
                    if (files == null) {
                        return;
                    }
                    long cutoff = System.currentTimeMillis() - STALE_FILE_MS;
                    for (File f : files) {
                        if (f.isFile() && f.lastModified() < cutoff) {
                            deleteQuietly(f);
                        }
                    }
                } catch (Exception e) {
                    Log.w(TAG, "error pruning stale assistant files", e);
                }
            }
        }, "AgyAssistPrune");
        t.setDaemon(true);
        t.start();
    }

    private static void pruneExpiredLocked(long now) {
        Iterator<Map.Entry<String, AssistantPayload>> it = STORE.entrySet().iterator();
        while (it.hasNext()) {
            AssistantPayload p = it.next().getValue();
            if (p == null || now - p.createdAtMs > PAYLOAD_TTL_MS) {
                if (p != null) {
                    deleteQuietly(p.screenshotFile);
                }
                it.remove();
            }
        }
    }

    private static String randomHex(int byteCount) {
        byte[] bytes = new byte[byteCount];
        RNG.nextBytes(bytes);
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(out);
    }
}
