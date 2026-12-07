package com.agy.assistant;

import android.content.ComponentName;
import android.content.Context;
import android.os.Bundle;
import android.service.voice.VoiceInteractionService;
import android.service.voice.VoiceInteractionSession;
import android.util.Log;

import java.lang.ref.WeakReference;

/**
 * Lightweight system-bound VoiceInteractionService. Remains idle until the user
 * invokes the assistant so background RAM and battery stay near zero.
 */
public final class AgyVoiceInteractionService extends VoiceInteractionService {

    private static final String TAG = "AgyVoiceInteraction";
    private static volatile WeakReference<AgyVoiceInteractionService> activeInstance;

    @Override
    public void onReady() {
        super.onReady();
        activeInstance = new WeakReference<>(this);
        Log.i(TAG, "VoiceInteractionService ready");
    }

    @Override
    public void onShutdown() {
        activeInstance = null;
        super.onShutdown();
        Log.i(TAG, "VoiceInteractionService shutdown");
    }

    public static boolean tryShowSession(Context context, Bundle args) {
        if (context == null) {
            return false;
        }
        WeakReference<AgyVoiceInteractionService> ref = activeInstance;
        AgyVoiceInteractionService svc = ref != null ? ref.get() : null;
        if (svc == null) {
            return false;
        }
        try {
            if (!isActiveService(context, new ComponentName(context, AgyVoiceInteractionService.class))) {
                return false;
            }
            svc.showSession(
                    args != null ? args : new Bundle(),
                    VoiceInteractionSession.SHOW_WITH_ASSIST
                            | VoiceInteractionSession.SHOW_WITH_SCREENSHOT);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "tryShowSession failed", t);
            return false;
        }
    }
}
