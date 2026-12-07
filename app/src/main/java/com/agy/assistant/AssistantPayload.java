package com.agy.assistant;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;

/** Immutable handoff payload produced by the assistant overlay or activity trampoline. */
public final class AssistantPayload {

    public final String prompt;
    public final String sourcePackage;
    public final String webUrl;
    public final String screenText;
    public final File screenshotFile;
    public final boolean startVoice;
    public final boolean autoSend;
    public final long createdAtMs;

    public AssistantPayload(
            String prompt,
            String sourcePackage,
            String webUrl,
            String screenText,
            File screenshotFile,
            boolean startVoice,
            boolean autoSend,
            long createdAtMs) {
        this.prompt = prompt != null ? prompt : "";
        this.sourcePackage = sourcePackage != null ? sourcePackage : "";
        this.webUrl = webUrl != null ? webUrl : "";
        this.screenText = screenText != null ? screenText : "";
        this.screenshotFile = screenshotFile;
        this.startVoice = startVoice;
        this.autoSend = autoSend;
        this.createdAtMs = createdAtMs;
    }

    public JSONObject toJsonObject() throws JSONException {
        JSONObject obj = new JSONObject();
        obj.put("prompt", prompt);
        obj.put("sourcePackage", sourcePackage);
        obj.put("webUrl", webUrl);
        obj.put("screenText", screenText);
        obj.put("startVoice", startVoice);
        obj.put("autoSend", autoSend);
        return obj;
    }
}
