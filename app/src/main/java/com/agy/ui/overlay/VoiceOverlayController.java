package com.agy.ui.overlay;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.webkit.JavascriptInterface;
import android.webkit.SslErrorHandler;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import com.agy.core.CoreReadyProbe;
import com.agy.ui.webview.LocalAssetServer;
import com.agy.util.TrustedCoreOrigin;

import org.json.JSONObject;

/**
 * Floating draggable overlay that hosts a transparent WebView rendering the exact
 * extracted [data-testid="voice-pill"] HTML + Tailwind/Jetbox CSS from the app.
 */
public final class VoiceOverlayController {

    private static final String TAG = "VoiceOverlay";
    private static final int OVERLAY_WIDTH_DP = 184;
    private static final int OVERLAY_HEIGHT_DP = 52;
    private static final int EDGE_MARGIN_DP = 12;

    public interface Listener {
        void onOrbTapped();
        void onMuteTapped();
        void onEndTapped();
    }

    private final Context appContext;
    private final WindowManager windowManager;
    private final LocalAssetServer assetServer;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Listener listener;

    private DragFrameLayout container;
    private WebView overlayWebView;
    private WindowManager.LayoutParams layoutParams;
    private boolean showing = false;
    private boolean pageLoaded = false;

    private int lastEnginePort = 0;
    private String lastBaseUrl = "https://127.0.0.1/";
    private String lastPillHtml = "";
    private String lastHtmlClass = "dark";
    private String lastHtmlStyle = "";

    public VoiceOverlayController(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.windowManager = (WindowManager) this.appContext.getSystemService(Context.WINDOW_SERVICE);
        this.assetServer = new LocalAssetServer(this.appContext);
        this.listener = listener;
    }

    public static boolean canDrawOverlays(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return true;
        }
        try {
            return Settings.canDrawOverlays(context);
        } catch (Throwable t) {
            return false;
        }
    }

    public void show(final int enginePort, final String baseUrl, final String pillHtml,
                     final String htmlClass, final String htmlStyle) {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                if (enginePort > 0) {
                    lastEnginePort = enginePort;
                }
                if (baseUrl != null && !baseUrl.isEmpty()) {
                    lastBaseUrl = baseUrl.endsWith("/") ? baseUrl : (baseUrl + "/");
                }
                if (pillHtml != null) {
                    lastPillHtml = pillHtml;
                }
                if (htmlClass != null) {
                    lastHtmlClass = htmlClass;
                }
                if (htmlStyle != null) {
                    lastHtmlStyle = htmlStyle;
                }

                if (showing) {
                    pushUpdateToWebView();
                    return;
                }
                if (windowManager == null) {
                    Log.w(TAG, "show skipped: windowManager is null");
                    return;
                }
                if (!canDrawOverlays(appContext)) {
                    Log.w(TAG, "show skipped: SYSTEM_ALERT_WINDOW not granted");
                    return;
                }
                try {
                    int wPx = dp(OVERLAY_WIDTH_DP);
                    int hPx = dp(OVERLAY_HEIGHT_DP);
                    int marginPx = dp(EDGE_MARGIN_DP);
                    DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
                    int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                            : WindowManager.LayoutParams.TYPE_PHONE;
                    int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;

                    layoutParams = new WindowManager.LayoutParams(
                            wPx, hPx, type, flags, PixelFormat.TRANSLUCENT);
                    layoutParams.gravity = Gravity.TOP | Gravity.START;
                    layoutParams.x = Math.max(marginPx, dm.widthPixels - wPx - marginPx);
                    layoutParams.y = Math.max(marginPx, dm.heightPixels / 3);

                    container = new DragFrameLayout(appContext);
                    overlayWebView = buildOverlayWebView();
                    container.addView(overlayWebView, new FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT));

                    pageLoaded = false;
                    overlayWebView.loadDataWithBaseURL(
                            lastBaseUrl,
                            buildShellHtml(lastHtmlClass, lastHtmlStyle, lastPillHtml),
                            "text/html",
                            "UTF-8",
                            null);

                    windowManager.addView(container, layoutParams);
                    showing = true;
                    Log.i(TAG, "Voice overlay shown (port=" + lastEnginePort + ")");
                } catch (Throwable t) {
                    Log.w(TAG, "Failed to show voice overlay: " + t.getMessage(), t);
                    cleanupView();
                }
            }
        });
    }

    public void updateContent(final String pillHtml, final String htmlClass, final String htmlStyle) {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                if (pillHtml != null) {
                    lastPillHtml = pillHtml;
                }
                if (htmlClass != null) {
                    lastHtmlClass = htmlClass;
                }
                if (htmlStyle != null) {
                    lastHtmlStyle = htmlStyle;
                }
                if (showing) {
                    pushUpdateToWebView();
                }
            }
        });
    }

    public void hide() {
        runOnMain(new Runnable() {
            @Override
            public void run() {
                cleanupView();
            }
        });
    }

    public boolean isShowing() {
        return showing;
    }

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    private WebView buildOverlayWebView() {
        WebView wv = new WebView(appContext);
        wv.setBackgroundColor(Color.TRANSPARENT);
        wv.setVerticalScrollBarEnabled(false);
        wv.setHorizontalScrollBarEnabled(false);

        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(false);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);

        wv.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                if (request == null || request.getUrl() == null || lastEnginePort <= 0) {
                    return null;
                }
                return assetServer.intercept(appContext, request.getUrl(), request.getMethod(), lastEnginePort);
            }

            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                String rawUrl = error != null ? error.getUrl() : null;
                if (rawUrl != null && lastEnginePort > 0) {
                    try {
                        Uri uri = Uri.parse(rawUrl);
                        if (TrustedCoreOrigin.matches(uri, lastEnginePort)
                                && CoreReadyProbe.matchesCert(appContext, error.getCertificate())) {
                            handler.proceed();
                            return;
                        }
                    } catch (Exception ignored) {
                    }
                }
                handler.cancel();
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageLoaded = true;
                pushUpdateToWebView();
            }
        });

        wv.addJavascriptInterface(new OverlayJsBridge(), "AgyOverlayBridge");
        return wv;
    }

    private void pushUpdateToWebView() {
        if (overlayWebView == null || !pageLoaded) {
            return;
        }
        try {
            String js = "window.__setOverlayPill && window.__setOverlayPill("
                    + JSONObject.quote(lastPillHtml) + ","
                    + JSONObject.quote(lastHtmlClass) + ","
                    + JSONObject.quote(lastHtmlStyle) + ");";
            overlayWebView.evaluateJavascript(js, null);
        } catch (Throwable ignored) {
        }
    }

    private String buildShellHtml(String htmlClass, String htmlStyle, String initialPillHtml) {
        String safeClass = htmlClass != null ? htmlClass.replace("\"", "") : "dark";
        String safeStyle = htmlStyle != null ? htmlStyle.replace("\"", "'") : "";
        String initialQuoted = JSONObject.quote(initialPillHtml != null ? initialPillHtml : "");
        return "<!doctype html>"
                + "<html class=\"" + safeClass + "\" style=\"" + safeStyle + "\">"
                + "<head><meta charset=\"UTF-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0\">"
                + "<link rel=\"stylesheet\" href=\"./jetbox.css\">"
                + "<link rel=\"stylesheet\" href=\"./compiled_tailwind.css\">"
                + "<style>"
                + "html,body{background:transparent!important;margin:0;padding:0;width:100%;height:100%;overflow:hidden;display:flex;align-items:center;justify-content:flex-end;}"
                + "#overlay-root{display:inline-flex;align-items:center;padding:4px;filter:drop-shadow(0 4px 12px rgba(0,0,0,0.45));}"
                + "</style></head>"
                + "<body><div id=\"overlay-root\"></div>"
                + "<script>"
                + "window.__setOverlayPill=function(html,cls,sty){"
                + "try{var r=document.documentElement;if(cls!=null)r.className=cls;if(sty!=null)r.setAttribute('style',sty);"
                + "var root=document.getElementById('overlay-root');if(root)root.innerHTML=html||'';}catch(e){}"
                + "};"
                + "window.__setOverlayPill(" + initialQuoted + ",null,null);"
                + "document.addEventListener('click',function(e){"
                + "var t=e.target;"
                + "if(t&&t.closest&&t.closest('[data-testid=\"voice-mute-button\"]')){e.preventDefault();AgyOverlayBridge.onMute();return;}"
                + "if(t&&t.closest&&t.closest('[data-testid=\"voice-end-button\"]')){e.preventDefault();AgyOverlayBridge.onEnd();return;}"
                + "AgyOverlayBridge.onReturn();"
                + "},true);"
                + "</script></body></html>";
    }

    private void cleanupView() {
        if (container != null) {
            if (showing && windowManager != null) {
                try {
                    windowManager.removeViewImmediate(container);
                } catch (Throwable ignored) {
                }
            }
            container.removeAllViews();
        }
        if (overlayWebView != null) {
            try {
                overlayWebView.stopLoading();
                overlayWebView.destroy();
            } catch (Throwable ignored) {
            }
        }
        container = null;
        overlayWebView = null;
        layoutParams = null;
        showing = false;
        pageLoaded = false;
    }

    private void snapToEdge(final View view, int wPx, int marginPx) {
        if (layoutParams == null || windowManager == null) {
            return;
        }
        DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
        int midX = (dm.widthPixels - wPx) / 2;
        int targetX = layoutParams.x < midX
                ? marginPx
                : Math.max(marginPx, dm.widthPixels - wPx - marginPx);
        final int fromX = layoutParams.x;
        ValueAnimator anim = ValueAnimator.ofInt(fromX, targetX);
        anim.setDuration(180L);
        anim.setInterpolator(new DecelerateInterpolator());
        anim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator animation) {
                if (!showing || layoutParams == null || windowManager == null) {
                    return;
                }
                layoutParams.x = (Integer) animation.getAnimatedValue();
                try {
                    windowManager.updateViewLayout(view, layoutParams);
                } catch (Throwable ignored) {
                }
            }
        });
        anim.start();
    }

    private void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            mainHandler.post(r);
        }
    }

    private int dp(int dp) {
        return Math.round(dp * appContext.getResources().getDisplayMetrics().density);
    }

    private static int clamp(int val, int min, int max) {
        return Math.max(min, Math.min(max, val));
    }

    private final class OverlayJsBridge {
        @JavascriptInterface
        public void onMute() {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    if (listener != null) listener.onMuteTapped();
                }
            });
        }

        @JavascriptInterface
        public void onEnd() {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    if (listener != null) listener.onEndTapped();
                }
            });
        }

        @JavascriptInterface
        public void onReturn() {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    if (listener != null) listener.onOrbTapped();
                }
            });
        }
    }

    /** Intercepts drag gestures to move the floating window while passing taps to the WebView. */
    private final class DragFrameLayout extends FrameLayout {
        private final int touchSlop;
        private final int wPx;
        private final int hPx;
        private final int marginPx;
        private int startX, startY;
        private float downRawX, downRawY;
        private boolean dragging = false;

        DragFrameLayout(Context context) {
            super(context);
            touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
            wPx = dp(OVERLAY_WIDTH_DP);
            hPx = dp(OVERLAY_HEIGHT_DP);
            marginPx = dp(EDGE_MARGIN_DP);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            if (layoutParams == null || windowManager == null) {
                return false;
            }
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    startX = layoutParams.x;
                    startY = layoutParams.y;
                    downRawX = ev.getRawX();
                    downRawY = ev.getRawY();
                    dragging = false;
                    return false;
                case MotionEvent.ACTION_MOVE:
                    float dx = ev.getRawX() - downRawX;
                    float dy = ev.getRawY() - downRawY;
                    if ((dx * dx + dy * dy) > (touchSlop * touchSlop)) {
                        dragging = true;
                        return true;
                    }
                    return false;
                default:
                    return false;
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (!dragging || layoutParams == null || windowManager == null) {
                return super.onTouchEvent(ev);
            }
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    float dx = ev.getRawX() - downRawX;
                    float dy = ev.getRawY() - downRawY;
                    DisplayMetrics dm = appContext.getResources().getDisplayMetrics();
                    layoutParams.x = clamp(Math.round(startX + dx), 0, Math.max(0, dm.widthPixels - wPx));
                    layoutParams.y = clamp(Math.round(startY + dy), marginPx, Math.max(marginPx, dm.heightPixels - hPx - marginPx));
                    try {
                        windowManager.updateViewLayout(this, layoutParams);
                    } catch (Throwable ignored) {
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragging = false;
                    snapToEdge(this, wPx, marginPx);
                    return true;
                default:
                    return super.onTouchEvent(ev);
            }
        }
    }
}
