package com.android.preloadinstaller;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

public class CheckinNotificationListener extends NotificationListenerService {
    private static final String TAG = "CheckinListener";
    private static final String GSF_PKG = "com.google.android.gsf";
    private static final String GMS_PKG = "com.google.android.gms";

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
        Log.i(TAG, "Notification posted by: " + pkg);
        
        if (GSF_PKG.equals(pkg) || GMS_PKG.equals(pkg)) {
            Notification notif = sbn.getNotification();
            CharSequence titleCs = notif.extras.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence textCs = notif.extras.getCharSequence(Notification.EXTRA_TEXT);
            
            String title = titleCs != null ? titleCs.toString() : "";
            String text = textCs != null ? textCs.toString() : "";
            
            Log.i(TAG, "GMS/GSF Notification: title=" + title + " / text=" + text);
            
            String lowerTitle = title.toLowerCase();
            String lowerText = text.toLowerCase();
            if (lowerTitle.contains("checkin") || lowerText.contains("checkin") ||
                lowerTitle.contains("成功") || lowerText.contains("成功") ||
                lowerTitle.contains("签入") || lowerText.contains("签入")) {
                
                Log.i(TAG, "Hijacking GSF checkin notification!");
                cancelNotification(sbn.getKey());
                showCustomNotification();
            }
        }
    }

    private void showCustomNotification() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        
        String channelId = "preload_checkin";
        NotificationChannel channel = new NotificationChannel(channelId, "System Setup", NotificationManager.IMPORTANCE_HIGH);
        channel.setDescription("System Setup Notifications");
        nm.createNotificationChannel(channel);
        
        Notification.Builder builder = new Notification.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("预更新")
            .setContentText("Google 服务签入已成功，后台组件更新已就绪。")
            .setAutoCancel(true);
            
        nm.notify(1001, builder.build());
    }
}
