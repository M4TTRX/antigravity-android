package com.agy.addons;

import android.content.Context;

import com.agy.gateway.handlers.AppLauncherHandler;
import com.agy.gateway.handlers.ClockHandler;
import com.agy.gateway.handlers.CommHandler;
import com.agy.gateway.handlers.ContactsHandler;
import com.agy.gateway.handlers.MediaControlHandler;
import com.agy.gateway.handlers.NotificationsBridgeHandler;
import com.agy.gateway.handlers.PhonePermissionHelper;
import com.agy.gateway.handlers.SettingsControlHandler;
import com.agy.shell.RootBridge;
import com.agy.shell.ShizukuBridge;

import org.json.JSONObject;

/**
 * Isolated gateway router for fork add-ons (Phone Mode & Assistant).
 * Core {@link com.agy.gateway.GatewayDispatcher} delegates unknown commands here
 * so new add-on commands never require modifying core gateway code.
 */
public final class AddonGatewayRouter {

    private final Context context;
    private final RootBridge rootBridge;
    private final ShizukuBridge shizukuBridge;
    private final ClockHandler clockHandler;
    private final SettingsControlHandler settingsControlHandler;
    private final ContactsHandler contactsHandler;
    private final CommHandler commHandler;
    private final AppLauncherHandler appLauncherHandler;
    private final MediaControlHandler mediaControlHandler;
    private final NotificationsBridgeHandler notificationsBridgeHandler;

    public AddonGatewayRouter(Context context, RootBridge rootBridge, ShizukuBridge shizukuBridge) {
        Context appCtx = context != null ? context.getApplicationContext() : null;
        this.context = appCtx != null ? appCtx : context;
        this.rootBridge = rootBridge != null ? rootBridge : RootBridge.getShared(this.context);
        this.shizukuBridge = shizukuBridge != null ? shizukuBridge : new ShizukuBridge(this.context);
        this.clockHandler = new ClockHandler(this.context);
        this.settingsControlHandler = new SettingsControlHandler(this.context, this.rootBridge, this.shizukuBridge);
        this.contactsHandler = new ContactsHandler(this.context);
        this.commHandler = new CommHandler(this.context);
        this.appLauncherHandler = new AppLauncherHandler(this.context);
        this.mediaControlHandler = new MediaControlHandler(this.context);
        this.notificationsBridgeHandler = new NotificationsBridgeHandler(this.context);
    }

    /**
     * Dispatches an add-on gateway command. Returns {@code null} if {@code command}
     * is not owned by any add-on so the core dispatcher can return its standard error.
     */
    public JSONObject dispatch(String command, JSONObject payload) {
        if (command == null) {
            return null;
        }
        if (payload == null) {
            payload = new JSONObject();
        }
        switch (command) {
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
                return null;
        }
    }

    public void releaseResources() {
        settingsControlHandler.release();
    }
}
