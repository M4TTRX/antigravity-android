package com.agy.addons;

import android.content.Context;
import android.webkit.WebView;

import com.agy.bridge.AndroidBridge;

/**
 * Central registration entry point for WebView add-on JavaScript interfaces.
 * Core {@link com.agy.ui.webview.WebViewFactory} invokes this with a single line.
 */
public final class AddonRegistry {

    public static final String JS_INTERFACE_NAME = "AndroidAddons";

    private AddonRegistry() {
    }

    public static void attachWebView(WebView view, Context context, AndroidBridge coreBridge) {
        if (view == null || context == null || coreBridge == null) {
            return;
        }
        view.addJavascriptInterface(new AddonBridge(context, coreBridge), JS_INTERFACE_NAME);
    }
}
