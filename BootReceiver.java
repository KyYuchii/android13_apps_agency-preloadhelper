package com.android.preloadinstaller;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.net.wifi.WifiNetworkSuggestion;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemProperties;
import android.util.Log;
import android.util.Xml;
import android.widget.Toast;

import org.xmlpull.v1.XmlPullParser;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 开机预装 + WiFi 自动连接。
 *
 * 安装线程：仅首次开机执行，完成后写入 KEY_INSTALL_DONE，后续开机跳过。
 * WiFi 线程：每次开机都执行（delay 1s），读取 wifi_config.json 轮询连接。
 * 两条线程并行，均完成后 finish PendingResult。
 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "PreloadInstaller";

    // ---- 安装 ----
    private static final String PREFS_NAME = "preload_installer_prefs";
    private static final String KEY_INSTALL_DONE = "install_done";
    private static final String PRELOADS_DIR = "/product/etc/preloads";
    private static final String ACTION_INSTALL_RESULT = "com.android.preloadinstaller.INSTALL_RESULT";

    // ---- WiFi ----
    private static final String WIFI_CONFIG_PATH = "/product/etc/preloads/wifi_config.xml";
    private static final int WIFI_CONNECT_TIMEOUT_DEFAULT_S = 7;
    private static final int WIFI_MAX_ROUNDS_DEFAULT = 3;

    // ---- 环境部署 ----
    private static final String KEY_ENV_DONE = "env_done";
    private static final String ENV_SNAPSHOT_PATH = "/product/etc/preloads/env_mask_full_snapshot.tar.gz";

    // ---- 通知 ----
    private static final String CHANNEL_ID = "preload_installer";
    private static final int NOTIF_INSTALL = 1;
    private static final int NOTIF_WIFI = 2;
    private static final int NOTIF_ENV = 3;

    // 跨 onReceive 实例传递 PackageInstaller 回调结果
    private static CountDownLatch sResultLatch;
    private static boolean sInstallSuccess;

    // ==================== onReceive ====================

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();

        if (WifiManager.NETWORK_STATE_CHANGED_ACTION.equals(action)) {
            android.net.NetworkInfo netInfo = intent.getParcelableExtra(WifiManager.EXTRA_NETWORK_INFO);
            if (netInfo != null && netInfo.isConnected()) {
                WifiManager wm = context.getApplicationContext().getSystemService(WifiManager.class);
                if (wm != null) {
                    WifiInfo wifiInfo = wm.getConnectionInfo();
                    if (wifiInfo != null && wifiInfo.getNetworkId() != -1) {
                        String curSsid = wifiInfo.getSSID();
                        if (curSsid != null) {
                            curSsid = curSsid.replace("\"", "");
                            int[] timeoutHolder = new int[]{WIFI_CONNECT_TIMEOUT_DEFAULT_S};
                            int[] roundsHolder = new int[]{WIFI_MAX_ROUNDS_DEFAULT};
                            List<String[]> networks = readWifiConfig(context.getApplicationContext(), timeoutHolder, roundsHolder);
                            boolean isExpected = false;
                            if (networks != null) {
                                for (String[] net : networks) {
                                    if (net[0].equals(curSsid)) {
                                        isExpected = true;
                                        break;
                                    }
                                }
                            }
                            if (!isExpected) {
                                Log.i(TAG, "[WiFi] Broadcast caught external Wi-Fi: " + curSsid);
                                Context ctx = context.getApplicationContext();
                                SharedPreferences prefs = ctx.createDeviceProtectedStorageContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
                                Set<String> manualWifis = prefs.getStringSet("manual_wifis", new HashSet<>());
                                Set<String> newManualWifis = new HashSet<>(manualWifis);
                                if (newManualWifis.add(curSsid)) {
                                    prefs.edit().putStringSet("manual_wifis", newManualWifis).apply();
                                    Log.i(TAG, "[WiFi] Saved external Wi-Fi: " + curSsid);
                                }
                            }
                        }
                    }
                }
            }
            return;
        }

        // PackageInstaller 异步回调
        if (ACTION_INSTALL_RESULT.equals(action)) {
            int status = intent.getIntExtra(
                    PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
            String msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
            sInstallSuccess = (status == PackageInstaller.STATUS_SUCCESS);
            Log.i(TAG, "PkgInstaller callback: " + (sInstallSuccess ? "OK" : "FAIL " + status + " " + msg));
            if (sResultLatch != null) sResultLatch.countDown();
            return;
        }

        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action)) {
            return;
        }

        final boolean isFullBoot = Intent.ACTION_BOOT_COMPLETED.equals(action);

        final Context ctx = context.getApplicationContext();
        createNotificationChannel(ctx);

        Context deviceCtx = ctx.createDeviceProtectedStorageContext();
        SharedPreferences prefs = deviceCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        boolean installDone = prefs.getBoolean(KEY_INSTALL_DONE, false);
        boolean envDone = prefs.getBoolean(KEY_ENV_DONE, false);
        Log.i(TAG, "Boot detected. action=" + action + " installDone=" + installDone + " envDone=" + envDone);

        final PendingResult pendingResult = goAsync();

        // 关键线程数：安装(0或1) + 环境(0或1)，不含 WiFi
        int criticalCount = (installDone ? 0 : 1) + (envDone ? 0 : 1);
        final CountDownLatch doneLatch = new CountDownLatch(Math.max(criticalCount, 1));

        // 无关键线程时立即释放
        if (criticalCount == 0) doneLatch.countDown();

        // ---- 安装线程（仅首次开机，仅 LOCKED_BOOT_COMPLETED 提前启动） ----
        if (!installDone && !isFullBoot) {
            new Thread(() -> {
                PowerManager.WakeLock wl = acquireWakeLock(ctx, "PI:install");
                try {
                    runInstallStateMachine(ctx);
                } catch (Exception e) {
                    Log.e(TAG, "[Install] crash", e);
                } finally {
                    releaseWakeLock(wl);
                    doneLatch.countDown();
                }
            }, "PI-Install").start();
        }

        // ---- 环境部署线程（仅首次开机，仅 LOCKED_BOOT_COMPLETED 提前启动） ----
        if (!envDone && !isFullBoot) {
            new Thread(() -> {
                PowerManager.WakeLock wl = acquireWakeLock(ctx, "PI:env");
                try {
                    runEnvDeploy(ctx);
                } catch (Exception e) {
                    Log.e(TAG, "[Env] crash", e);
                } finally {
                    releaseWakeLock(wl);
                    doneLatch.countDown();
                }
            }, "PI-Env").start();
        }

        // ---- WiFi 线程（仅完全启动后 + 环境已部署） ----
        if (envDone && isFullBoot) {
            new Thread(() -> {
                PowerManager.WakeLock wl = acquireWakeLock(ctx, "PI:wifi");
                try {
                    notifyWifi(ctx, "WiFi 硬件正在初始化。", 0, 1, true, true);
                    Thread.sleep(5000);
                    runWifiStateMachine(ctx);
                } catch (Exception e) {
                    Log.e(TAG, "[WiFi] crash", e);
                } finally {
                    releaseWakeLock(wl);
                }
            }, "PI-WiFi").start();
        }

        // ---- 协调线程：等安装+环境完成后倒计时重启 ----
        final boolean needReboot = !envDone && !isFullBoot;
        new Thread(() -> {
            try {
                doneLatch.await(15, TimeUnit.MINUTES);
            } catch (InterruptedException ignored) { }
            Log.i(TAG, "Critical threads done.");

            if (needReboot) {
                Log.i(TAG, "[Coordinator] Env deployed, rebooting in 5s.");
                new Handler(Looper.getMainLooper()).post(() ->
                        Toast.makeText(ctx, "背景设置完成，5秒后重启", Toast.LENGTH_LONG).show());
                sleep(5000);
                Log.i(TAG, "[Coordinator] Rebooting now.");
                PowerManager pm = ctx.getSystemService(PowerManager.class);
                pm.reboot(null);
            } else {
                pendingResult.finish();
            }
        }, "PI-Coordinator").start();
    }

    // ==================== 安装状态机 ====================

    private void runInstallStateMachine(Context ctx) {
        Log.i(TAG, "[Install] SCAN");
        File[] datFiles = scanPreloads();
        if (datFiles == null || datFiles.length == 0) {
            Log.i(TAG, "[Install] No .dat files found.");
            markInstallDone(ctx);
            return;
        }

        int total = datFiles.length;
        int ok = 0;
        Log.i(TAG, "[Install] Found " + total + " file(s).");
        notifyInstall(ctx, "正在安装...", true, true);

        for (int i = 0; i < total; i++) {
            File dat = datFiles[i];
            String label = dat.getName() + " (" + (i + 1) + "/" + total + ")";
            Log.i(TAG, "[Install] Installing: " + label);
            notifyInstall(ctx, "正在安装: " + label, true, false);

            if (installWithPackageInstaller(ctx, dat)) {
                Log.i(TAG, "[Install] OK: " + dat.getName());
                ok++;
            } else {
                Log.e(TAG, "[Install] FAIL: " + dat.getName());
            }
        }

        if (ok == total) {
            markInstallDone(ctx);
            notifyInstall(ctx, "安装完成 (" + ok + "/" + total + ")", false, true);
            Log.i(TAG, "[Install] All done.");
        } else {
            notifyInstall(ctx, "安装失败 (" + ok + "/" + total + ")", false, true);
            Log.e(TAG, "[Install] Partial: " + ok + "/" + total);
        }
    }

    // ==================== 环境部署状态机 ====================

    private static final String PROP_ENV_TRIGGER = "sys.env.deploy";
    private static final String PROP_ENV_DONE = "sys.env.deploy.done";
    private static final int ENV_TIMEOUT_S = 120;

    private void runEnvDeploy(Context ctx) {
        Log.i(TAG, "[Env] START");

        File snapshot = new File(ENV_SNAPSHOT_PATH);
        if (!snapshot.exists()) {
            Log.w(TAG, "[Env] Snapshot not found: " + ENV_SNAPSHOT_PATH + ", skipping.");
            markEnvDone(ctx);
            return;
        }

        // 弹出通知
        notifyEnv(ctx, "正在拷贝背景文件", true, true);

        // 清除完成标志，触发 init 服务
        setProp(PROP_ENV_DONE, "");
        setProp(PROP_ENV_TRIGGER, "1");
        Log.i(TAG, "[Env] Triggered init service via property.");

        // 轮询等待完成
        boolean done = false;
        for (int i = 0; i < ENV_TIMEOUT_S; i++) {
            sleep(1000);
            if ("1".equals(SystemProperties.get(PROP_ENV_DONE, ""))) {
                done = true;
                break;
            }
        }

        if (done) {
            Log.i(TAG, "[Env] Init service completed.");
        } else {
            Log.e(TAG, "[Env] Timeout waiting for init service.");
        }

        // 标记完成
        markEnvDone(ctx);
        notifyEnv(ctx, "环境配置完成", false, true);
        Log.i(TAG, "[Env] DONE");
    }

    private void markEnvDone(Context ctx) {
        ctx.createDeviceProtectedStorageContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_ENV_DONE, true).apply();
        Log.i(TAG, "[Env] Marked done.");
    }

    /** 反射调用 SystemProperties.set（system_current SDK 不暴露 set 方法） */
    private void setProp(String key, String value) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method set = sp.getMethod("set", String.class, String.class);
            set.invoke(null, key, value);
        } catch (Exception e) {
            Log.e(TAG, "[Env] setProp failed: " + key, e);
        }
    }

    private void notifyEnv(Context ctx, String text, boolean ongoing, boolean alert) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        nm.notify(NOTIF_ENV, new Notification.Builder(ctx, CHANNEL_ID)
                .setContentTitle("预处理")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_swap_horiz)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(!alert)
                .build());
    }

    // ==================== WiFi 状态机 ====================

    private void runWifiStateMachine(Context ctx) {
        Log.i(TAG, "[WiFi] START");

        int[] timeoutHolder = new int[]{WIFI_CONNECT_TIMEOUT_DEFAULT_S};
        int[] roundsHolder = new int[]{WIFI_MAX_ROUNDS_DEFAULT};
        List<String[]> networks = readWifiConfig(ctx, timeoutHolder, roundsHolder);
        if (networks == null || networks.isEmpty()) {
            Log.e(TAG, "[WiFi] Config invalid or empty.");
            notifyWifi(ctx, "连接失败，当前配置无效。", 0, 1, false, true);
            return;
        }
        final int timeoutS = timeoutHolder[0];
        final int maxRounds = roundsHolder[0];
        Log.i(TAG, "[WiFi] Config loaded, " + networks.size() + " SSID(s), timeout=" + timeoutS + "s, rounds=" + maxRounds);
        for (String[] net : networks) {
            Log.i(TAG, "[WiFi]   - " + net[0]);
        }

        WifiManager wm = ctx.getSystemService(WifiManager.class);
        if (wm == null) {
            Log.e(TAG, "[WiFi] WifiManager null!");
            return;
        }

        // 已连接目标网络则跳过
        for (String[] net : networks) {
            if (isConnectedTo(wm, net[0])) {
                Log.i(TAG, "[WiFi] Already connected: " + net[0]);
                notifyWifi(ctx, "已连接: " + net[0], 1, 1, false, true);
                return;
            }
        }

        // 确保 WiFi 开启
        if (!wm.isWifiEnabled()) {
            Log.i(TAG, "[WiFi] Enabling WiFi...");
            wm.setWifiEnabled(true);
            sleep(3000);
        }
        Log.i(TAG, "[WiFi] WiFi enabled=" + wm.isWifiEnabled());

        int total = networks.size();
        int totalAttempts = maxRounds * total;
        int attempt = 0;
        boolean firstAttempt = true;

        // 逐个 SSID 尝试，全部试完算一轮
        for (int round = 1; round <= maxRounds; round++) {
            for (int i = 0; i < total; i++) {
                attempt++;
                String ssid = networks.get(i)[0];
                String psk  = networks.get(i)[1];
                Log.i(TAG, "[WiFi] Trying " + ssid
                        + " (" + attempt + "/" + totalAttempts + ")");
                // 第一个 SSID 弹出 head-up，后续静默更新
                notifyWifi(ctx, "正在尝试连接" + ssid
                        + "(" + round + "/" + maxRounds + ")",
                        i + 1, total, true, firstAttempt);
                firstAttempt = false;

                // 添加当前 SSID 的 suggestion
                WifiNetworkSuggestion suggestion = null;
                if (psk != null && !psk.isEmpty()) {
                    suggestion = new WifiNetworkSuggestion.Builder()
                            .setSsid(ssid)
                            .setWpa2Passphrase(psk)
                            .setIsAppInteractionRequired(false)
                            .build();
                    wm.addNetworkSuggestions(Arrays.asList(suggestion));
                }

                // 轮询等待连接
                for (int t = 0; t < timeoutS; t++) {
                    if (isEthernetLinkedUp()) {
                        Log.i(TAG, "[WiFi] Ethernet connected, exiting.");
                        notifyWifi(ctx, "连接到 Ethernet，WiFi 处理已自动退出", total, total, false, true);
                        if (suggestion != null) {
                            wm.removeNetworkSuggestions(Arrays.asList(suggestion));
                        }
                        return;
                    }

                    if (isConnectedTo(wm, ssid)) {
                        Log.i(TAG, "[WiFi] Connected: " + ssid);
                        notifyWifi(ctx, "已连接: " + ssid,
                                i + 1, total, false, true);
                        return;
                    }

                    WifiInfo info = wm.getConnectionInfo();
                    if (info != null && info.getNetworkId() != -1) {
                        String curSsid = info.getSSID();
                        if (curSsid != null) {
                            curSsid = curSsid.replace("\"", "");
                            boolean isExpected = false;
                            for (String[] net : networks) {
                                if (net[0].equals(curSsid)) {
                                    isExpected = true;
                                    break;
                                }
                            }
                            if (!isExpected) {
                                Log.i(TAG, "[WiFi] Connected to another source: " + curSsid + ", exiting thread.");
                                notifyWifi(ctx, "已连接: " + curSsid, total, total, false, true);
                                if (suggestion != null) {
                                    wm.removeNetworkSuggestions(Arrays.asList(suggestion));
                                }
                                return;
                            }
                        }
                    }

                    sleep(1000);
                }

                // 未连上，移除后试下一个
                if (suggestion != null) {
                    wm.removeNetworkSuggestions(Arrays.asList(suggestion));
                }
                Log.w(TAG, "[WiFi] Failed: " + ssid);
            }
            Log.w(TAG, "[WiFi] Round " + round + "/" + maxRounds + " done.");
        }

        notifyWifi(ctx, "WiFi 连接失败",
                total, total, false, true);
        Log.e(TAG, "[WiFi] All " + totalAttempts + " attempts failed.");
    }

    private boolean isConnectedTo(WifiManager wm, String ssid) {
        WifiInfo info = wm.getConnectionInfo();
        if (info != null && info.getNetworkId() != -1) {
            String cur = info.getSSID();
            if (cur != null) {
                return cur.replace("\"", "").equals(ssid);
            }
        }
        return false;
    }

    private List<String[]> readWifiConfig(Context ctx, int[] timeoutHolder, int[] roundsHolder) {
        List<String[]> list = new ArrayList<>();
        File f = new File(WIFI_CONFIG_PATH);
        if (!f.exists()) {
            Log.w(TAG, "[WiFi] Config not found: " + WIFI_CONFIG_PATH);
        } else {
            try (InputStream in = new FileInputStream(f)) {
                XmlPullParser parser = Xml.newPullParser();
                parser.setInput(in, "UTF-8");
                int event = parser.getEventType();
                String currentTag = null;
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG) {
                        currentTag = parser.getName();
                        if ("network".equals(currentTag)) {
                            String ssid = parser.getAttributeValue(null, "ssid");
                            String psk = parser.getAttributeValue(null, "psk");
                            if (ssid != null && psk != null) {
                                list.add(new String[]{ssid, psk});
                            }
                        }
                    } else if (event == XmlPullParser.TEXT && currentTag != null) {
                        String text = parser.getText().trim();
                        if (!text.isEmpty()) {
                            if ("timeout".equals(currentTag)) {
                                timeoutHolder[0] = Integer.parseInt(text);
                            } else if ("rounds".equals(currentTag)) {
                                roundsHolder[0] = Integer.parseInt(text);
                            }
                        }
                    } else if (event == XmlPullParser.END_TAG) {
                        currentTag = null;
                    }
                    event = parser.next();
                }
            } catch (Exception e) {
                Log.e(TAG, "[WiFi] Config parse error", e);
            }
        }

        SharedPreferences prefs = ctx.createDeviceProtectedStorageContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        Set<String> manualWifis = prefs.getStringSet("manual_wifis", null);
        if (manualWifis != null) {
            for (String ssid : manualWifis) {
                list.add(new String[]{ssid, ""});
            }
        }
        return list;
    }

    private boolean isEthernetLinkedUp() {
        try {
            File netDir = new File("/sys/class/net");
            File[] interfaces = netDir.listFiles();
            if (interfaces != null) {
                for (File iface : interfaces) {
                    String name = iface.getName();
                    if (name != null && name.startsWith("eth")) {
                        File carrier = new File(iface, "carrier");
                        if (carrier.exists()) {
                            try (BufferedReader cbr = new BufferedReader(new FileReader(carrier))) {
                                String c = cbr.readLine();
                                if ("1".equals(c)) {
                                    return true;
                                }
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "[WiFi] Error checking ethernet via sysfs", e);
        }
        return false;
    }

    // ==================== PackageInstaller ====================

    private boolean installWithPackageInstaller(Context ctx, File apkFile) {
        PackageInstaller pi = null;
        int sessionId = -1;
        try {
            pi = ctx.getPackageManager().getPackageInstaller();
            PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL);

            sessionId = pi.createSession(params);
            PackageInstaller.Session session = pi.openSession(sessionId);

            try (InputStream in = new FileInputStream(apkFile)) {
                OutputStream out = session.openWrite("preload.apk", 0, apkFile.length());
                byte[] buf = new byte[8192];
                int len;
                while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
                session.fsync(out);
                out.close();
            }

            sResultLatch = new CountDownLatch(1);
            sInstallSuccess = false;

            Intent ri = new Intent(ACTION_INSTALL_RESULT);
            ri.setPackage(ctx.getPackageName());
            PendingIntent pending = PendingIntent.getBroadcast(ctx, sessionId, ri,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);

            session.commit(pending.getIntentSender());
            session.close();

            if (!sResultLatch.await(5, TimeUnit.MINUTES)) {
                Log.e(TAG, "[Install] Timeout: " + apkFile.getName());
                return false;
            }
            return sInstallSuccess;
        } catch (Exception e) {
            Log.e(TAG, "[Install] Error: " + apkFile.getName(), e);
            if (pi != null && sessionId != -1) {
                try { pi.abandonSession(sessionId); } catch (Exception ignored) { }
            }
            return false;
        }
    }

    // ==================== 通知 ====================

    private void createNotificationChannel(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, "预装服务", NotificationManager.IMPORTANCE_HIGH));
    }

    /**
     * 安装通知。
     * @param alert true=弹出横幅（开始/结束），false=静默更新通知中心（过程中）
     */
    private void notifyInstall(Context ctx, String text, boolean ongoing, boolean alert) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        nm.notify(NOTIF_INSTALL, new Notification.Builder(ctx, CHANNEL_ID)
                .setContentTitle("预处理")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_swap_horiz)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(!alert)
                .build());
    }

    /**
     * WiFi 通知（连接中显示进度条，完成后隐藏）。
     * @param alert true=弹出横幅（开始/结束），false=静默更新通知中心（过程中）
     */
    private void notifyWifi(Context ctx, String text, int now, int total,
                            boolean ongoing, boolean alert) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        Notification.Builder builder = new Notification.Builder(ctx, CHANNEL_ID)
                .setContentTitle("预处理")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_swap_horiz)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(!alert);
        if (ongoing) {
            builder.setProgress(total, now, false);
        }
        nm.notify(NOTIF_WIFI, builder.build());
    }

    // ==================== SU 提权 ====================

    private static final String SU_AUTH_TOKEN =
            "RU5JVFZB=ENITVARLSUkxTLTEyMDYwNzA4LVIwN2wwNnJNMDgtVEFTUDEzLU9Ub2tlbg==";
    private static final String SEEK_PATH = "/system/bin/seek";

    /**
     * 通过 seek + Token 鉴权执行特权命令。
     * 直接调用 /system/bin/seek（setuid root），不可经 su 包装
     * （system_app 域被 neverallow 禁止执行 su_exec）。
     * @param command 需要 root 权限执行的 shell 命令
     * @return 命令标准输出（trim），失败返回 null
     */
    private String execSu(String command) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(SEEK_PATH, "0", command);
            pb.environment().put("SU_AUTH_TOKEN", SU_AUTH_TOKEN);
            pb.redirectErrorStream(true);
            process = pb.start();

            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append('\n');
                }
            }

            int exitCode = process.waitFor();
            String output = sb.toString().trim();
            if (exitCode == 0) {
                Log.i(TAG, "[SU] OK: " + command + " -> " + output);
                return output;
            } else {
                Log.e(TAG, "[SU] FAIL(" + exitCode + "): " + command + " -> " + output);
                return null;
            }
        } catch (Exception e) {
            Log.e(TAG, "[SU] Error: " + command, e);
            if (process != null) process.destroy();
            return null;
        }
    }

    // ==================== 辅助 ====================

    private File[] scanPreloads() {
        File dir = new File(PRELOADS_DIR);
        if (!dir.exists() || !dir.isDirectory()) return null;
        return dir.listFiles((d, name) -> name.endsWith(".dat"));
    }

    private void markInstallDone(Context ctx) {
        ctx.createDeviceProtectedStorageContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_INSTALL_DONE, true).apply();
        Log.i(TAG, "[Install] Marked done.");
    }

    private PowerManager.WakeLock acquireWakeLock(Context ctx, String tag) {
        PowerManager pm = ctx.getSystemService(PowerManager.class);
        if (pm != null) {
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag);
            wl.acquire(10 * 60 * 1000L);
            return wl;
        }
        return null;
    }

    private void releaseWakeLock(PowerManager.WakeLock wl) {
        if (wl != null && wl.isHeld()) wl.release();
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
