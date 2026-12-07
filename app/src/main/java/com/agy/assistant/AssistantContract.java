package com.agy.assistant;

/** Intent and role constants shared between the assistant entry points and MainActivity. */
public final class AssistantContract {

    public static final String ACTION_OPEN_ASSISTANT = "com.agy.action.OPEN_ASSISTANT";
    public static final String EXTRA_PAYLOAD_ID = "com.agy.extra.ASSISTANT_PAYLOAD_ID";
    public static final String ROLE_ASSISTANT = "android.app.role.ASSISTANT";

    private AssistantContract() {
    }
}
