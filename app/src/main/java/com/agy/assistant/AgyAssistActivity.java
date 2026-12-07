package com.agy.assistant;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

import com.agy.core.CoreServiceLauncher;
import com.agy.ui.MainActivity;

/**
 * Activity fallback and direct trampoline for ACTION_ASSIST and ACTION_VOICE_COMMAND.
 * Delegates to the active VoiceInteractionSession when available, or hands off to
 * MainActivity with any incoming assist package/text metadata.
 */
public final class AgyAssistActivity extends Activity {

    private static final String TAG = "AgyAssistActivity";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        handleAssistIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAssistIntent(intent);
    }

    private void handleAssistIntent(Intent intent) {
        if (AssistantRoleHelper.isKeyguardLocked(this)) {
            Log.i(TAG, "Ignoring assist launch while device is locked");
            finish();
            return;
        }

        String action = intent != null ? intent.getAction() : null;
        boolean voiceCommand = Intent.ACTION_VOICE_COMMAND.equals(action);

        if (!voiceCommand && AgyVoiceInteractionService.tryShowSession(this, new Bundle())) {
            finish();
            return;
        }

        String sourcePkg = "";
        String prompt = "";
        if (intent != null) {
            String pkgExtra = intent.getStringExtra(Intent.EXTRA_ASSIST_PACKAGE);
            if (pkgExtra != null) {
                sourcePkg = pkgExtra.trim();
            }
            CharSequence textExtra = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
            if (textExtra != null) {
                prompt = textExtra.toString().trim();
            } else {
                String queryExtra = intent.getStringExtra("query");
                if (queryExtra != null) {
                    prompt = queryExtra.trim();
                }
            }
        }

        try {
            CoreServiceLauncher.start(this);
        } catch (Exception e) {
            Log.w(TAG, "CoreServiceLauncher.start failed in assist trampoline", e);
        }

        AssistantPayload payload = new AssistantPayload(
                prompt,
                sourcePkg,
                "",
                "",
                null,
                voiceCommand,
                false,
                System.currentTimeMillis());
        String payloadId = AssistantPayloadStore.put(payload);

        Intent launch = new Intent(this, MainActivity.class);
        launch.setAction(AssistantContract.ACTION_OPEN_ASSISTANT);
        if (payloadId != null) {
            launch.putExtra(AssistantContract.EXTRA_PAYLOAD_ID, payloadId);
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            startActivity(launch);
        } catch (Throwable t) {
            Log.w(TAG, "Failed launching MainActivity from AgyAssistActivity", t);
        }
        finish();
    }
}
