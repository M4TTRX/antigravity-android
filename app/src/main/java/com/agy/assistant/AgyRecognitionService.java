package com.agy.assistant;

import android.content.Intent;
import android.os.RemoteException;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;
import android.util.Log;

/**
 * Minimal RecognitionService stub required by Android's VoiceInteractionService
 * metadata schema on Android 7-12 and certain OEM builds.
 */
public final class AgyRecognitionService extends RecognitionService {

    private static final String TAG = "AgyRecognitionService";

    @Override
    protected void onStartListening(Intent recognizerIntent, Callback listener) {
        Log.i(TAG, "onStartListening called on stub RecognitionService");
        if (listener != null) {
            try {
                listener.error(SpeechRecognizer.ERROR_CLIENT);
            } catch (RemoteException e) {
                Log.w(TAG, "failed reporting RecognitionService stub status", e);
            }
        }
    }

    @Override
    protected void onCancel(Callback listener) {
    }

    @Override
    protected void onStopListening(Callback listener) {
    }
}
