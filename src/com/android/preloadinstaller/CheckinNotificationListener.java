package com.android.preloadinstaller;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

/**
 * 拦截 GMS（com.google.android.gms）的签入完成通知：
 * 当 GMS 完成签入（获得 Android ID）时，取消其原始通知，
 * 并由 PreloadHelper 已有实例推送"签入成功"通知。
 *
 * 该服务由 BootReceiver.enableCheckinListener() 写入
 * Settings.Secure.ENABLED_NOTIFICATION_LISTENERS 自启用。
 */
public class CheckinNotificationListener extends NotificationListenerService {
    private static final String TAG = "CheckinListener";
    private static final String GMS_PKG = "com.google.android.gms";
    private static final String GSF_PKG = "com.google.android.gsf";

    @Override
    public void onListenerConnected() {
        Log.i(TAG, "Listener connected! Fetching active notifications...");
        try {
            StatusBarNotification[] activeNotifs = getActiveNotifications();
            if (activeNotifs != null) {
                Log.i(TAG, "Found " + activeNotifs.length + " active notifications");
                for (StatusBarNotification sbn : activeNotifs) {
                    onNotificationPosted(sbn);
                }
            } else {
                Log.i(TAG, "Active notifications array is null");
            }
        } catch (Exception e) {
            Log.e(TAG, "Error fetching active notifications", e);
        }
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        String pkg = sbn.getPackageName();
        if (!GMS_PKG.equals(pkg) && !GSF_PKG.equals(pkg)) {
            return;
        }
        Log.i(TAG, "GMS/GSF notification posted by: " + pkg);

        Notification notif = sbn.getNotification();
        if (notif == null || notif.extras == null) return;

        CharSequence titleCs = notif.extras.getCharSequence(Notification.EXTRA_TITLE);
        CharSequence textCs = notif.extras.getCharSequence(Notification.EXTRA_TEXT);

        String title = titleCs != null ? titleCs.toString() : "";
        String text = textCs != null ? textCs.toString() : "";

        Log.i(TAG, "GMS/GSF Notification: title=" + title + " / text=" + text);

        String lowerTitle = title.toLowerCase();
        String lowerText = text.toLowerCase();
        if (lowerTitle.contains("checkin") || lowerText.contains("checkin")
                || lowerTitle.contains("成功") || lowerText.contains("成功")
                || lowerTitle.contains("签入") || lowerText.contains("签入")) {

            Log.i(TAG, "Hijacking GMS/GSF checkin notification!");
            try {
                cancelNotification(sbn.getKey());
            } catch (Exception e) {
                Log.e(TAG, "cancelNotification error", e);
            }
            showCheckinDoneNotification();
        }
    }

    /**
     * 复用 PreloadHelper 已有实例/通知渠道推送"签入成功"通知。
     * 渠道与本应用 BootReceiver 的 CHANNEL_ID 一致，图标一致。
     */
    private void showCheckinDoneNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            nm.notify(1001, new Notification.Builder(this, "preload_installer")
                    .setSmallIcon(R.drawable.ic_swap_horiz)
                    .setContentTitle("预更新")
                    .setContentText("Google 服务签入已成功，后台组件更新已就绪。")
                    .setAutoCancel(true)
                    .build());
        } catch (Exception e) {
            Log.e(TAG, "showCheckinDoneNotification error", e);
        }
    }
}
