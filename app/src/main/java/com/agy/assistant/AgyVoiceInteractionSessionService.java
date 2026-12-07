package com.agy.assistant;

import android.os.Bundle;
import android.service.voice.VoiceInteractionSession;
import android.service.voice.VoiceInteractionSessionService;

/** Instantiates a fresh AgyVoiceInteractionSession on each assistant invocation. */
public final class AgyVoiceInteractionSessionService extends VoiceInteractionSessionService {

    @Override
    public VoiceInteractionSession onNewSession(Bundle args) {
        return new AgyVoiceInteractionSession(this);
    }
}
