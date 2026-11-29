package com.agy.ui.webview;

import android.content.Context;
import android.net.Uri;
import android.util.Log;
import android.webkit.WebResourceResponse;

import com.agy.util.MimeTypes;
import com.agy.util.TrustedCoreOrigin;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Serves our extracted web assets from filesDir/web for loopback requests,
 * bypassing the core for static files. RPC/streaming endpoints are left alone.
 */
public final class LocalAssetServer {

    private static final String TAG = "WebViewHost";
    private static final int MIN_BUF_BYTES = 4 * 1024;
    private static final int MAX_BUF_BYTES = 64 * 1024;
    private static final int MAX_CACHED_ENTRIES = 64;
    private static final int MAX_CACHED_FILE_BYTES = 128 * 1024;
    private static final int MAX_CACHE_TOTAL_BYTES = 2 * 1024 * 1024;

    private static final class CachedAsset {
        final long length;
        final long lastModified;
        final String mime;
        final String encoding;
        final Map<String, String> headers;
        final byte[] bytes;

        CachedAsset(long length, long lastModified, String mime, String encoding,
                    Map<String, String> headers, byte[] bytes) {
            this.length = length;
            this.lastModified = lastModified;
            this.mime = mime;
            this.encoding = encoding;
            this.headers = headers;
            this.bytes = bytes;
        }
    }

    private volatile File cachedWebDir;
    private volatile String cachedCanonicalWeb;
    private final Object cacheLock = new Object();
    private int cachedTotalBytes = 0;
    private final LinkedHashMap<String, CachedAsset> assetCache =
            new LinkedHashMap<String, CachedAsset>(32, 0.75f, true);

    public LocalAssetServer() {
    }

    public LocalAssetServer(Context context) {
        initWebDir(context);
    }

    private void initWebDir(Context context) {
        if (cachedCanonicalWeb != null || context == null) {
            return;
        }
        synchronized (this) {
            if (cachedCanonicalWeb != null) {
                return;
            }
            try {
                File dir = new File(context.getFilesDir(), "web");
                cachedWebDir = dir;
                cachedCanonicalWeb = dir.getCanonicalPath();
            } catch (Exception ignored) {
            }
        }
    }

    public WebResourceResponse intercept(Context context, Uri uri, String method, int enginePort) {
        if (uri == null || !"GET".equalsIgnoreCase(method)) {
            return null;
        }
        if (!TrustedCoreOrigin.matches(uri, enginePort)) {
            return null;
        }
        String path = uri.getPath();
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return null;
        }
        // Do not intercept RPC or streaming API endpoints; renew the active wake lease on API traffic
        if (path.startsWith("/exa.") || path.startsWith("/jetski.") || path.contains("Service")
                || path.contains("connect-websocket")) {
            com.agy.core.WakeLockHolder.getShared().renewLeaseThrottled(
                    context, com.agy.core.WakeLockHolder.RPC_LEASE_MS, 5000L);
            return null;
        }
        if (path.contains("..") || path.indexOf('\0') >= 0) {
            return null;
        }
        initWebDir(context);
        File webDir = cachedWebDir != null ? cachedWebDir : new File(context.getFilesDir(), "web");
        String canonicalWeb = cachedCanonicalWeb;
        String relPath = path.startsWith("/") ? path.substring(1) : path;
        File target = new File(webDir, relPath);
        if (!target.isFile() || !target.canRead()) {
            return null;
        }
        long len = target.length();
        long mtime = target.lastModified();

        CachedAsset cached = getCached(relPath, len, mtime);
        if (cached != null) {
            return buildResponse(target, cached);
        }

        try {
            if (canonicalWeb == null) {
                canonicalWeb = webDir.getCanonicalPath();
                cachedCanonicalWeb = canonicalWeb;
            }
            String canonicalTarget = target.getCanonicalPath();
            if (!canonicalTarget.startsWith(canonicalWeb + File.separator)
                    && !canonicalTarget.equals(canonicalWeb)) {
                return null;
            }
        } catch (Exception e) {
            return null;
        }

        try {
            String mime = MimeTypes.getMimeType(target.getName());
            String encoding = MimeTypes.isTextMime(mime) ? "UTF-8" : null;
            Map<String, String> headers = new HashMap<>(4);
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Cache-Control", "public, max-age=31536000, immutable");
            headers.put("Content-Length", String.valueOf(len));
            Map<String, String> immutableHeaders = Collections.unmodifiableMap(headers);

            byte[] smallBytes = null;
            if (len > 0 && len <= MAX_CACHED_FILE_BYTES) {
                try (FileInputStream fis = new FileInputStream(target)) {
                    byte[] raw = new byte[(int) len];
                    int read = com.agy.util.IoUtil.readFully(fis, raw);
                    if (read == raw.length) {
                        smallBytes = raw;
                    }
                }
            }
            CachedAsset entry = new CachedAsset(len, mtime, mime, encoding, immutableHeaders, smallBytes);
            putCached(relPath, entry);
            return buildResponse(target, entry);
        } catch (Exception e) {
            Log.w(TAG, "intercept failed for " + path, e);
        }
        return null;
    }

    private CachedAsset getCached(String relPath, long len, long mtime) {
        synchronized (cacheLock) {
            CachedAsset entry = assetCache.get(relPath);
            if (entry != null && entry.length == len && entry.lastModified == mtime) {
                return entry;
            }
            return null;
        }
    }

    private void putCached(String relPath, CachedAsset entry) {
        synchronized (cacheLock) {
            CachedAsset prev = assetCache.remove(relPath);
            if (prev != null && prev.bytes != null) {
                cachedTotalBytes -= prev.bytes.length;
            }
            if (entry.bytes != null) {
                while (!assetCache.isEmpty()
                        && (assetCache.size() >= MAX_CACHED_ENTRIES
                        || cachedTotalBytes + entry.bytes.length > MAX_CACHE_TOTAL_BYTES)) {
                    Map.Entry<String, CachedAsset> eldest = assetCache.entrySet().iterator().next();
                    CachedAsset evicted = eldest.getValue();
                    if (evicted != null && evicted.bytes != null) {
                        cachedTotalBytes -= evicted.bytes.length;
                    }
                    assetCache.remove(eldest.getKey());
                }
                cachedTotalBytes += entry.bytes.length;
            } else {
                while (assetCache.size() >= MAX_CACHED_ENTRIES) {
                    Map.Entry<String, CachedAsset> eldest = assetCache.entrySet().iterator().next();
                    CachedAsset evicted = eldest.getValue();
                    if (evicted != null && evicted.bytes != null) {
                        cachedTotalBytes -= evicted.bytes.length;
                    }
                    assetCache.remove(eldest.getKey());
                }
            }
            assetCache.put(relPath, entry);
        }
    }

    private static WebResourceResponse buildResponse(File target, CachedAsset entry) {
        try {
            InputStream stream;
            if (entry.bytes != null) {
                stream = new ByteArrayInputStream(entry.bytes);
            } else {
                int bufSize = (int) Math.min(MAX_BUF_BYTES, Math.max(MIN_BUF_BYTES, entry.length));
                stream = new BufferedInputStream(new FileInputStream(target), bufSize);
            }
            return new WebResourceResponse(entry.mime, entry.encoding, 200, "OK", entry.headers, stream);
        } catch (Exception e) {
            return null;
        }
    }
}
