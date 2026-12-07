package com.agy.gateway;

import android.content.Context;
import com.agy.gateway.handlers.*;
import com.agy.log.CrashRecorder;
import com.agy.log.LogRingBuffer;
import com.agy.shell.RootBridge;
import com.agy.shell.RootManagerInfo;
import com.agy.shell.ShizukuBridge;
import org.json.JSONObject;

/**
 * Dispatches incoming JSON commands from the environment layer to specialized handlers.
 */
public final class GatewayDispatcher {

    private final Context context;
    private final NotificationHandler notificationHandler;
    private final BrowserHandler browserHandler;
    private final PowerHandler powerHandler;
    private final ClipboardHandler clipboardHandler;
    private final DeviceHandler deviceHandler;
    private final ClockHandler clockHandler;
    private final LogRingBuffer logBuffer;
    private final com.agy.log.CommandHistory commandHistory;
    private final RootBridge rootBridge;
    private final ShizukuBridge shizukuBridge;
    private final ExecHandler execHandler;
    private final SettingsControlHandler settingsControlHandler;
    private final ContactsHandler contactsHandler;
    private final CommHandler commHandler;
    private final AppLauncherHandler appLauncherHandler;
    private final MediaControlHandler mediaControlHandler;
    private final NotificationsBridgeHandler notificationsBridgeHandler;

    public GatewayDispatcher(Context context, LogRingBuffer logBuffer) {
        Context appCtx = context != null ? context.getApplicationContext() : null;
        this.context = appCtx != null ? appCtx : context;
        this.notificationHandler = new NotificationHandler(context);
        this.browserHandler = new BrowserHandler(context);
        this.powerHandler = new PowerHandler(context);
        this.clipboardHandler = new ClipboardHandler(context);
        this.deviceHandler = new DeviceHandler(context);
        this.clockHandler = new ClockHandler(this.context);
        this.logBuffer = logBuffer;
        this.commandHistory = new com.agy.log.CommandHistory();
        this.rootBridge = RootBridge.getShared(context);
        this.shizukuBridge = new ShizukuBridge(context);
        this.execHandler = new ExecHandler(context, this.commandHistory, logBuffer);
        this.settingsControlHandler = new SettingsControlHandler(this.context, this.rootBridge, this.shizukuBridge);
        this.contactsHandler = new ContactsHandler(this.context);
        this.commHandler = new CommHandler(this.context);
        this.appLauncherHandler = new AppLauncherHandler(this.context);
        this.mediaControlHandler = new MediaControlHandler(this.context);
        this.notificationsBridgeHandler = new NotificationsBridgeHandler(this.context);
    }

    public JSONObject dispatch(String command, JSONObject payload) {
        if (command == null) {
            command = "";
        }
        if (payload == null) {
            payload = new JSONObject();
        }

        switch (command) {
            case "notify":
                return notificationHandler.handle(payload);
            case "open_url":
                return browserHandler.handle(payload);
            case "wakelock":
                return powerHandler.handle(payload);
            case "clipboard":
            case "clipboard_set":
                return clipboardHandler.handle(payload);
            case "system_info":
                return deviceHandler.handleSystemInfo();
            case "vibrate":
                return deviceHandler.handleVibrate(payload);
            case "toast":
                return deviceHandler.handleToast(payload);
            case "logs":
                JSONObject logsResp = new JSONObject();
                try {
                    int tail = payload.optInt("tail", 50);
                    logsResp.put("ok", true);
                    logsResp.put("logs", LogRingBuffer.toJsonArray(logBuffer.getRecent(tail)));
                } catch (Exception ignored) {}
                return logsResp;
            case "exec":
                return execHandler.handle(payload);
            case "root_status":
                JSONObject rootResp = new JSONObject();
                try {
                    boolean refresh = payload.optBoolean("refresh", false);
                    RootManagerInfo info = rootBridge.probe(refresh);
                    rootResp.put("ok", true);
                    rootResp.put("root", info.toJson());
                    rootResp.put("shizukuAvailable", shizukuBridge.isAvailable());
                } catch (Exception e) {
                    try {
                        rootResp.put("ok", false);
                        rootResp.put("error", e.getMessage());
                    } catch (Exception ignored) {}
                }
                return rootResp;
            case "commands":
                JSONObject cmdResp = new JSONObject();
                try {
                    int limit = payload.optInt("limit", 20);
                    cmdResp.put("ok", true);
                    cmdResp.put("commands", com.agy.log.CommandHistory.toJsonArray(commandHistory.getRecent(limit)));
                } catch (Exception ignored) {}
                return cmdResp;
            case "command_get":
                JSONObject singleResp = new JSONObject();
                try {
                    String id = payload.optString("id", "");
                    com.agy.log.CommandRecord rec = commandHistory.getById(id);
                    singleResp.put("ok", rec != null);
                    singleResp.put("command", rec != null ? rec.toJson() : JSONObject.NULL);
                } catch (Exception ignored) {}
                return singleResp;
            case "crash":
                JSONObject crashResp = new JSONObject();
                try {
                    JSONObject latest = CrashRecorder.getLatestCrash();
                    crashResp.put("ok", true);
                    crashResp.put("crash", latest != null ? latest : JSONObject.NULL);
                } catch (Exception ignored) {}
                return crashResp;
            case "phone_status":
                return PhonePermissionHelper.buildStatusJson(context, rootBridge, shizukuBridge);
            case "timer_set":
                return clockHandler.handleTimerSet(payload);
            case "timer_status":
                return clockHandler.handleTimerStatus(payload);
            case "timer_show":
                return clockHandler.handleTimerShow();
            case "timer_dismiss":
                return clockHandler.handleTimerDismiss(payload);
            case "alarm_set":
                return clockHandler.handleAlarmSet(payload);
            case "alarm_show":
                return clockHandler.handleAlarmShow();
            case "alarm_dismiss":
                return clockHandler.handleAlarmDismiss(payload);
            case "torch":
                return settingsControlHandler.handleTorch(payload);
            case "volume_get":
                return settingsControlHandler.handleVolumeGet(payload);
            case "volume_set":
                return settingsControlHandler.handleVolumeSet(payload);
            case "brightness_get":
                return settingsControlHandler.handleBrightnessGet();
            case "brightness_set":
                return settingsControlHandler.handleBrightnessSet(payload);
            case "autorotate_get":
                return settingsControlHandler.handleAutorotateGet();
            case "autorotate_set":
                return settingsControlHandler.handleAutorotateSet(payload);
            case "dnd_get":
                return settingsControlHandler.handleDndGet();
            case "dnd_set":
                return settingsControlHandler.handleDndSet(payload);
            case "setting_open":
                return settingsControlHandler.handleSettingOpen(payload);
            case "setting_toggle":
                return settingsControlHandler.handleSettingToggle(payload);
            case "contacts_search":
                return contactsHandler.handleContactsSearch(payload);
            case "call_dial":
                return commHandler.handleCallDial(payload);
            case "call_place":
                return commHandler.handleCallPlace(payload);
            case "sms_compose":
                return commHandler.handleSmsCompose(payload);
            case "sms_send":
                return commHandler.handleSmsSend(payload);
            case "whatsapp_open":
                return commHandler.handleWhatsappOpen(payload);
            case "app_list":
                return appLauncherHandler.handleAppList(payload);
            case "app_launch":
                return appLauncherHandler.handleAppLaunch(payload);
            case "maps_open":
                return appLauncherHandler.handleMapsOpen(payload);
            case "camera_open":
                return appLauncherHandler.handleCameraOpen(payload);
            case "media_status":
                return mediaControlHandler.handleMediaStatus(payload);
            case "media_control":
                return mediaControlHandler.handleMediaControl(payload);
            case "media_play_search":
                return mediaControlHandler.handleMediaPlaySearch(payload);
            case "notifications_list":
                return notificationsBridgeHandler.handleNotificationsList(payload);
            case "notifications_reply":
                return notificationsBridgeHandler.handleNotificationsReply(payload);
            case "notifications_dismiss":
                return notificationsBridgeHandler.handleNotificationsDismiss(payload);
            default:
                JSONObject err = new JSONObject();
                try {
                    err.put("ok", false);
                    err.put("error", "unknown command: " + command);
                } catch (Exception ignored) {}
                return err;
        }
    }

    public com.agy.log.CommandHistory getCommandHistory() {
        return commandHistory;
    }

    public void releaseResources() {
        powerHandler.releaseAll();
        settingsControlHandler.release();
    }
}
