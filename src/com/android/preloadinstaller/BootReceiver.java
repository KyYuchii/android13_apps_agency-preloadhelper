package com.android.preloadinstaller;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.wifi.SupplicantState;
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
import java.util.ArrayList;
import java.util.Arrays;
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
    private static final long CONFIG_CACHE_TTL_MS = 30_000L;
    // 关联成功但 DHCP 尚未完成时的额外等待窗口（秒），避免拿到 IP 前就被切换断开
    private static final int WIFI_DHCP_GRACE_S = 15;

    // ---- 网络源监测（非 WiFi/蜂窝的互联网接入）----
    private static final long NETMON_POLL_INTERVAL_MS = 1000L;
    private static volatile boolean sExternalNetDetected;
    private static volatile boolean sNetMonStopRequested;
    private static volatile boolean sSysfsNotReadableLogged;
    // 以太网断开后触发 WiFi 重连的去重标志（NetMon 轮询/回调可能多次触发）
    private static volatile boolean sWifiReconnectPending;

    // ---- 环境部署 ----
    private static final String KEY_ENV_DONE = "env_done";
    private static final String ENV_SNAPSHOT_PATH = "/product/etc/preloads/env_mask_full_snapshot.tar.gz";

    // ---- Play Store 系统应用自动更新 ----
    private static final String KEY_PLAY_UPDATE_DONE = "play_update_done";

    // ---- 通知 ----
    private static final String CHANNEL_ID = "preload_installer";
    private static final int NOTIF_INSTALL = 1;
    private static final int NOTIF_WIFI = 2;
    private static final int NOTIF_ENV = 3;

    // 跨 onReceive 实例传递 PackageInstaller 回调结果
    private static CountDownLatch sResultLatch;
    private static boolean sInstallSuccess;

    // wifi_config.xml 解析缓存（避免每次 STATE_CHANGE 广播重复读盘）
    private static final Object CONFIG_LOCK = new Object();
    private static volatile long sConfigParsedAt;
    private static volatile List<String[]> sCachedConfig = new ArrayList<>();
    private static volatile int sCachedTimeout = WIFI_CONNECT_TIMEOUT_DEFAULT_S;
    private static volatile int sCachedRounds = WIFI_MAX_ROUNDS_DEFAULT;

    // 动态注册的 STATE_CHANGE receiver（进程存活期间接收手动连接的 WiFi 广播）
    private static BroadcastReceiver sWifiStateReceiver;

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
                    if (wifiInfo != null && wifiInfo.getNetworkId() != -1
                            && wifiInfo.getSupplicantState() == SupplicantState.COMPLETED) {
                        String curSsid = wifiInfo.getSSID();
                        if (curSsid != null) {
                            curSsid = curSsid.replace("\"", "");
                            if (isExpectedSsid(context.getApplicationContext(), curSsid)) {
                                Log.i(TAG, "[WiFi] STATE_CHANGE connected to expected: " + curSsid);
                            } else {
                                Log.i(TAG, "[WiFi] STATE_CHANGE caught external Wi-Fi: " + curSsid);
                                rememberManualWifi(context.getApplicationContext(), curSsid);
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

        // 自启用 GMS/GSF 签入通知监听：写 ENABLED_NOTIFICATION_LISTENERS，
        // 使 CheckinNotificationListener 能被系统绑定并拦截签入完成通知。
        enableCheckinListener(ctx);

        // 动态注册 WiFi 连接广播 receiver。
        // Android 8+ 限制 manifest 静态注册的隐式广播（日志可见
        // "Background execution not allowed ... STATE_CHANGE"），STATIC 的 STATE_CHANGE 收不到。
        // 动态注册只要 app 进程存活即可收到，用于及时记录手动连接的非预期 SSID。
        registerWifiStateReceiver(ctx);

        Context deviceCtx = ctx.createDeviceProtectedStorageContext();
        SharedPreferences prefs = deviceCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        boolean installDone = prefs.getBoolean(KEY_INSTALL_DONE, false);
        boolean envDone = prefs.getBoolean(KEY_ENV_DONE, false);
        boolean playUpdateDone = prefs.getBoolean(KEY_PLAY_UPDATE_DONE, false);
        Log.i(TAG, "Boot detected. action=" + action + " installDone=" + installDone + " envDone=" + envDone + " playUpdateDone=" + playUpdateDone);

        final PendingResult pendingResult = goAsync();

        // 关键线程数：安装(0或1) + 环境(0或1) + Play Store 自动更新(0或1)，不含 WiFi
        boolean playUpdateRuns = envDone && isFullBoot && !playUpdateDone;
        int criticalCount = (installDone ? 0 : 1) + (envDone ? 0 : 1) + (playUpdateRuns ? 1 : 0);
        final CountDownLatch doneLatch = new CountDownLatch(Math.max(criticalCount, 1));

        // WiFi 线程是否启动的同步 latch（协调线程需等 WiFi 完成后才停止 NetMon）
        final CountDownLatch wifiLatch = new CountDownLatch(1);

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
                    // 启动以太网/非 WiFi 互联网源监测线程，独立于 WiFi 状态机运行：
                    // 即使 WiFi 已连（终态），以太网插入时仍会被监测到，以太网优先级高于 WiFi。
                    sExternalNetDetected = false;
                    sNetMonStopRequested = false;
                    startNetworkSourceMonitor(ctx);

                    // 立即接管 WiFi：关闭 WiFi，阻止系统自动重连，再统一开启按序连接。
                    takeOverWifiControl(ctx);
                    notifyWifi(ctx, "WiFi 硬件正在初始化。", 0, 1, true, true);
                    Thread.sleep(5000);
                    runWifiStateMachine(ctx);
                } catch (Exception e) {
                    Log.e(TAG, "[WiFi] crash", e);
                } finally {
                    // 注意：不在此停止 NetMon。NetMon 独立持续监测以太网，
                    // 生命周期与整个开机流程（协调线程）一致。
                    releaseWakeLock(wl);
                    wifiLatch.countDown();
                }
            }, "PI-WiFi").start();
        } else {
            // 未启动 WiFi 线程（首次开机等场景），立即释放 wifiLatch
            wifiLatch.countDown();
        }

        // ---- Play Store 自动更新线程（仅完全启动后 + 环境已部署 + 尚未执行过） ----
        // 独立于 WiFi 线程运行：双状态限位（联网+ping google）满足后
        // 用 dumpsys 模拟 AC/不限流量/force-idle，踹 Finsky job scheduler
        // 完成系统应用更新，等 Finsky 流量跑完才 reset dumpsys。
        // 成功后才写入完成标志，后续开机自动跳过。
        if (playUpdateRuns) {
            new Thread(() -> {
                // 更新流程包含无限期等待（双状态限位），wakelock 由工作类自身
                // 定期续期，这里只保证线程启动期间不熄屏即可。
                PowerManager pm = ctx.getSystemService(PowerManager.class);
                PowerManager.WakeLock wl = pm != null
                        ? pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PI:playupdate")
                        : null;
                if (wl != null) wl.acquire(30 * 60 * 1000L);
                try {
                    PlayStoreAutoUpdater updater = new PlayStoreAutoUpdater(ctx);
                    updater.run();
                    if (updater.isSuccess()) {
                        ctx.createDeviceProtectedStorageContext()
                                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                                .edit().putBoolean(KEY_PLAY_UPDATE_DONE, true).apply();
                        Log.i(TAG, "[PlayUpdate] Marked done.");
                    } else {
                        Log.w(TAG, "[PlayUpdate] Not completed, will retry on next boot.");
                    }
                } catch (Exception e) {
                    Log.e(TAG, "[PlayUpdate] crash", e);
                } finally {
                    releaseWakeLock(wl);
                    doneLatch.countDown();
                }
            }, "PI-PlayUpdate").start();
        }

        // ---- 协调线程：等安装+环境+WiFi 完成后收尾 ----
        final boolean needReboot = !envDone && !isFullBoot;
        new Thread(() -> {
            try {
                doneLatch.await(15, TimeUnit.MINUTES);
                wifiLatch.await(15, TimeUnit.MINUTES);
            } catch (InterruptedException ignored) { }
            Log.i(TAG, "Critical threads done.");

            // 部署流程收尾：以太网断开自动开 WiFi 由 NetMon 常驻监测，
            // 因此不再由 coordinator 停止 NetMon（保留其进程常驻以便持续监听
            // 有线网络的插拔，拔线时自动切回 WiFi）。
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

        // 若以太网/非 WiFi 互联网源已接入，直接跳过 WiFi 连接检测。
        // 以太网优先级高于 WiFi；此处同步主动检测一次（不等 NetMon 异步更新），
        // 覆盖「开机即插入以太网」的场景。
        if (sExternalNetDetected || isNonWifiInternetLinkedUp(ctx)) {
            Log.i(TAG, "[WiFi] Ethernet/other net already up, skipping WiFi detection.");
            notifyWifi(ctx, "已检测到 Ethernet/有线网络，优先使用", 1, 1, false, true);
            return;
        }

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
        Log.i(TAG, "[WiFi] Config loaded, " + networks.size() + " expected SSID(s), timeout=" + timeoutS + "s, rounds=" + maxRounds);
        for (String[] net : networks) {
            Log.i(TAG, "[WiFi]   - " + net[0] + (net[1].isEmpty() ? " (manual, no psk)" : " (psk)"));
        }

        WifiManager wm = ctx.getSystemService(WifiManager.class);
        if (wm == null) {
            Log.e(TAG, "[WiFi] WifiManager null!");
            return;
        }

        // 已连接目标网络则跳过（含手动固化 SSID）。
        // 注意：NetMon 已由 WiFi 线程启动并独立运行，不会因 WiFi 终态而停止，
        // 以太网插入时仍会被监测到（以太网优先级高于 WiFi）。
        for (String[] net : networks) {
            if (isConnectedTo(ctx, wm, net[0])) {
                Log.i(TAG, "[WiFi] Already connected: " + net[0]);
                notifyWifi(ctx, "已连接: " + net[0], 1, 1, false, true);
                return;
            }
        }

        runWifiAttemptLoop(ctx, wm, networks, timeoutS, maxRounds);
    }

    private void runWifiAttemptLoop(Context ctx, WifiManager wm, List<String[]> networks,
                                    int timeoutS, int maxRounds) {
        // 确保 WiFi 开启
        if (!wm.isWifiEnabled()) {
            Log.i(TAG, "[WiFi] Enabling WiFi...");
            boolean en = wm.setWifiEnabled(true);
            Log.i(TAG, "[WiFi] setWifiEnabled result=" + en);
            sleep(3000);
        }
        Log.i(TAG, "[WiFi] WiFi enabled=" + wm.isWifiEnabled());

        // WiFi 开启后可能已由系统自动重连到某个 config/手动 SSID（suggestion 驻留或已保存网络）。
        // 重新检查一次，命中即直接退出，避免从列表第一个开始空跑一整轮。
        for (String[] net : networks) {
            if (isConnectedTo(ctx, wm, net[0])) {
                Log.i(TAG, "[WiFi] Already connected after wifi on: " + net[0]);
                notifyWifi(ctx, "已连接: " + net[0], 1, 1, false, true);
                return;
            }
        }

        // 尝试列表 = 仅带 psk 的 config SSID；manual SSID 不做主动连接（依赖系统记忆）
        List<String[]> attemptList = new ArrayList<>();
        for (String[] net : networks) {
            if (net[1] != null && !net[1].isEmpty()) {
                attemptList.add(net);
            }
        }
        if (attemptList.isEmpty()) {
            Log.w(TAG, "[WiFi] No psk-configured SSID to attempt.");
        }

        int total = networks.size();
        int totalAttempts = maxRounds * Math.max(attemptList.size(), 1);
        int attempt = 0;
        boolean firstAttempt = true;

        // 逐个 SSID 尝试，全部试完算一轮
        for (int round = 1; round <= maxRounds; round++) {
            for (int i = 0; i < attemptList.size(); i++) {
                attempt++;
                String ssid = attemptList.get(i)[0];
                String psk  = attemptList.get(i)[1];
                Log.i(TAG, "[WiFi] Trying " + ssid
                        + " (" + attempt + "/" + totalAttempts + "), round=" + round + "/" + maxRounds);
                // 第一个 SSID 弹出 head-up，后续静默更新
                notifyWifi(ctx, "正在尝试连接" + ssid
                        + "(" + round + "/" + maxRounds + ")",
                        i + 1, attemptList.size(), true, firstAttempt);
                firstAttempt = false;

                // 添加当前 SSID 的 suggestion（仅 psk 非空时）
                WifiNetworkSuggestion suggestion = null;
                if (psk != null && !psk.isEmpty()) {
                    suggestion = new WifiNetworkSuggestion.Builder()
                            .setSsid(ssid)
                            .setWpa2Passphrase(psk)
                            .setIsAppInteractionRequired(false)
                            .build();
                    int addRes = wm.addNetworkSuggestions(Arrays.asList(suggestion));
                    Log.i(TAG, "[WiFi] addNetworkSuggestions(" + ssid + ")=" + addRes);
                }

                // 主动触发扫描，唤醒 RF 硬件
                boolean scanStarted = wm.startScan();
                Log.i(TAG, "[WiFi] Forced active scan: " + scanStarted);

                // 轮询等待连接（第一阶段：等待关联/获取 IP）
                for (int t = 0; t < timeoutS; t++) {
                    if (sExternalNetDetected) {
                        Log.i(TAG, "[WiFi] External net detected, exiting.");
                        notifyWifi(ctx, "已检测到 Ethernet/有线网络，WiFi 处理已自动退出", total, total, false, true);
                        if (suggestion != null) {
                            wm.removeNetworkSuggestions(Arrays.asList(suggestion));
                        }
                        return;
                    }

                    if (isConnectedTo(ctx, wm, ssid)) {
                        Log.i(TAG, "[WiFi] Connected: " + ssid
                                + " (suggestion kept to hold connection)");
                        notifyWifi(ctx, "已连接: " + ssid,
                                i + 1, attemptList.size(), false, true);
                        // 注意：不调用 removeNetworkSuggestions。
                        // suggestion 建立的网络，一旦移除 suggestion，框架会主动断开该 WiFi。
                        // 工厂流程不涉及手动切网，保留 suggestion 以维持连接。
                        return;
                    }

                    // 当前已连到列表内其他 expected 网络（含动态记录的 manual SSID），
                    // 无需继续为当前目标空跑，直接按已连接处理退出。
                    // 用 isExpectedSsid 动态判断：STATE_CHANGE receiver 刚记住的手动 SSID
                    // 也能立即命中，避免线程空跑到整轮结束。
                    String connectedNow = getConnectedSsid(ctx, wm);
                    if (connectedNow != null && !connectedNow.equals(ssid)
                            && isExpectedSsid(ctx, connectedNow)) {
                        Log.i(TAG, "[WiFi] Already connected to expected: " + connectedNow
                                + " while trying " + ssid + ", exiting.");
                        notifyWifi(ctx, "已连接: " + connectedNow,
                                i + 1, attemptList.size(), false, true);
                        return;
                    }

                    WifiInfo pollInfo = wm.getConnectionInfo();
                    if (pollInfo != null) {
                        Log.d(TAG, "[WiFi] poll ssid=" + ssid
                                + " cur=" + pollInfo.getSSID()
                                + " nid=" + pollInfo.getNetworkId()
                                + " state=" + pollInfo.getSupplicantState()
                                + " wifiUp=" + isActiveTransportWifi(ctx)
                                + " t=" + t);
                    }

                    sleep(1000);
                }

                // 第二阶段：主超时已到，但 supplicant 已关联目标 SSID、仅 DHCP 未完成。
                // 若此时直接 removeNetworkSuggestions 切换下一个，会把正在走 DHCP 的连接掐断。
                // 给一个收尾窗口等 IP，期间不撤 suggestion。
                if (isAssociatedTo(wm, ssid)) {
                    Log.i(TAG, "[WiFi] " + ssid + " associated, DHCP in progress, grace "
                            + WIFI_DHCP_GRACE_S + "s");
                    boolean graceDone = false;
                    for (int g = 0; g < WIFI_DHCP_GRACE_S; g++) {
                        if (sExternalNetDetected) {
                            Log.i(TAG, "[WiFi] External net detected during DHCP grace, exiting.");
                            notifyWifi(ctx, "已检测到 Ethernet/有线网络，WiFi 处理已自动退出", total, total, false, true);
                            if (suggestion != null) {
                                wm.removeNetworkSuggestions(Arrays.asList(suggestion));
                            }
                            return;
                        }
                        if (isConnectedTo(ctx, wm, ssid)) {
                            Log.i(TAG, "[WiFi] Connected: " + ssid + " (after DHCP grace)");
                            notifyWifi(ctx, "已连接: " + ssid,
                                    i + 1, attemptList.size(), false, true);
                            graceDone = true;
                            break;
                        }
                        WifiInfo gi = wm.getConnectionInfo();
                        Log.d(TAG, "[WiFi] DHCP grace ssid=" + ssid + " cur="
                                + (gi != null ? gi.getSSID() : "null")
                                + " nid=" + (gi != null ? gi.getNetworkId() : -1)
                                + " ip=" + (gi != null ? gi.getIpAddress() : 0)
                                + " g=" + g);
                        sleep(1000);
                    }
                    if (graceDone) {
                        return;
                    }
                }

                // 未连上（或关联都没建立/收尾窗口耗尽），移除 suggestion 后试下一个
                if (suggestion != null) {
                    wm.removeNetworkSuggestions(Arrays.asList(suggestion));
                }
                Log.w(TAG, "[WiFi] Failed: " + ssid + " (not connected within "
                        + timeoutS + "s + DHCP grace)");
            }
            Log.w(TAG, "[WiFi] Round " + round + "/" + maxRounds + " done.");
        }

        // 全轮失败后：若此刻已【真实】连上非预期网络（如用户在尝试期间手动连接），记住并退出
        String curSsid = getConnectedSsid(ctx, wm);
        if (curSsid != null && !isExpectedSsid(ctx, curSsid)) {
            Log.i(TAG, "[WiFi] All attempts failed but connected to external: " + curSsid);
            rememberManualWifi(ctx, curSsid);
            notifyWifi(ctx, "已连接: " + curSsid, total, total, false, true);
            return;
        }

        notifyWifi(ctx, "WiFi 连接失败",
                total, total, false, true);
        Log.e(TAG, "[WiFi] All " + totalAttempts + " attempts failed.");
    }

    private String getCurrentSsid(WifiManager wm) {
        WifiInfo info = wm.getConnectionInfo();
        if (info == null || info.getNetworkId() == -1) return null;
        String cur = info.getSSID();
        if (cur == null) return null;
        cur = cur.replace("\"", "");
        if ("<unknown ssid>".equals(cur)) return null;
        return cur;
    }

    /**
     * 返回当前【真实】已连接的 SSID（supplicant COMPLETED + 已分配 IP + 活动网络为 WiFi），否则 null。
     */
    private String getConnectedSsid(Context ctx, WifiManager wm) {
        if (!isActiveTransportWifi(ctx)) return null;
        String cur = getCurrentSsid(wm);
        if (cur == null) return null;
        WifiInfo info = wm.getConnectionInfo();
        if (info != null && info.getSupplicantState() == SupplicantState.COMPLETED
                && info.getIpAddress() != 0) {
            return cur;
        }
        return null;
    }

    /**
     * 是否已【关联】到指定 SSID（supplicant COMPLETED 但可能 DHCP 尚未完成）。
     * 用于判断是否应进入 DHCP 收尾窗口而非直接换下一个 SSID。
     */
    private boolean isAssociatedTo(WifiManager wm, String ssid) {
        if (ssid == null) return false;
        WifiInfo info = wm.getConnectionInfo();
        if (info == null || info.getNetworkId() == -1) return false;
        if (info.getSupplicantState() != SupplicantState.COMPLETED) return false;
        String cur = info.getSSID();
        if (cur == null) return false;
        cur = cur.replace("\"", "");
        return cur.equals(ssid);
    }

    /**
     * 判断是否【真实】连接到指定 SSID：
     * 1) supplicant 状态必须是 COMPLETED（排除关联/获取IP中间态）；
     * 2) 已分配 IP（DHCP 完成，排除无地址的假连接）；
     * 3) ConnectivityManager 活动网络必须是 WiFi 传输（排除残留缓存误判）。
     */
    private boolean isConnectedTo(Context ctx, WifiManager wm, String ssid) {
        if (ssid == null) return false;
        WifiInfo info = wm.getConnectionInfo();
        if (info == null || info.getNetworkId() == -1) {
            return false;
        }
        SupplicantState st = info.getSupplicantState();
        if (st != SupplicantState.COMPLETED) {
            Log.d(TAG, "[WiFi] not COMPLETED for " + ssid + ", state=" + st);
            return false;
        }
        if (info.getIpAddress() == 0) {
            Log.d(TAG, "[WiFi] " + ssid + " COMPLETED but no IP yet (DHCP pending)");
            return false;
        }
        String cur = info.getSSID();
        if (cur == null) return false;
        cur = cur.replace("\"", "");
        if (!cur.equals(ssid)) return false;
        if (!isActiveTransportWifi(ctx)) {
            Log.d(TAG, "[WiFi] " + ssid + " matches but active network not WiFi");
            return false;
        }
        return true;
    }

    private boolean isActiveTransportWifi(Context ctx) {
        try {
            ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            if (active == null) return false;
            NetworkCapabilities nc = cm.getNetworkCapabilities(active);
            if (nc == null) return false;
            return nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        } catch (Exception e) {
            Log.e(TAG, "[WiFi] isActiveTransportWifi error", e);
            return false;
        }
    }

    private boolean isExpectedSsid(Context ctx, String ssid) {
        if (ssid == null || ssid.isEmpty()) return false;
        int[] t = new int[]{WIFI_CONNECT_TIMEOUT_DEFAULT_S};
        int[] r = new int[]{WIFI_MAX_ROUNDS_DEFAULT};
        List<String[]> networks = readWifiConfig(ctx, t, r);
        if (networks != null) {
            for (String[] net : networks) {
                if (net[0].equals(ssid)) return true;
            }
        }
        return false;
    }

    /**
     * 读取 WiFi 配置（config + 手动固化 SSID），带解析缓存。
     * 返回列表元素为 {ssid, psk}；manual SSID 的 psk 为空串。
     */
    private List<String[]> readWifiConfig(Context ctx, int[] timeoutHolder, int[] roundsHolder) {
        List<String[]> list = new ArrayList<>();
        long now = System.currentTimeMillis();
        if (now - sConfigParsedAt > CONFIG_CACHE_TTL_MS) {
            synchronized (CONFIG_LOCK) {
                if (now - sConfigParsedAt > CONFIG_CACHE_TTL_MS) {
                    int[] t = new int[]{WIFI_CONNECT_TIMEOUT_DEFAULT_S};
                    int[] r = new int[]{WIFI_MAX_ROUNDS_DEFAULT};
                    List<String[]> parsed = parseWifiConfigFile(t, r);
                    if (parsed != null) {
                        sCachedConfig = parsed;
                        sCachedTimeout = t[0];
                        sCachedRounds = r[0];
                        sConfigParsedAt = System.currentTimeMillis();
                        Log.i(TAG, "[WiFi] Config file parsed: " + parsed.size() + " network(s), timeout=" + t[0] + "s, rounds=" + r[0]);
                    }
                }
            }
        }
        timeoutHolder[0] = sCachedTimeout;
        roundsHolder[0] = sCachedRounds;
        if (!sCachedConfig.isEmpty()) {
            for (String[] net : sCachedConfig) {
                list.add(new String[]{net[0], net[1]});
            }
        } else {
            Log.w(TAG, "[WiFi] No config networks (file missing/empty)");
        }

        SharedPreferences prefs = ctx.createDeviceProtectedStorageContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        Set<String> manualWifis = prefs.getStringSet("manual_wifis", null);
        if (manualWifis != null) {
            for (String ssid : manualWifis) {
                list.add(new String[]{ssid, ""});
            }
            Log.i(TAG, "[WiFi] Merged " + manualWifis.size() + " manual SSID(s)");
        }
        return list;
    }

    private List<String[]> parseWifiConfigFile(int[] timeoutHolder, int[] roundsHolder) {
        List<String[]> list = new ArrayList<>();
        File f = new File(WIFI_CONFIG_PATH);
        if (!f.exists()) {
            Log.w(TAG, "[WiFi] Config not found: " + WIFI_CONFIG_PATH);
            return list;
        }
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
                            try {
                                timeoutHolder[0] = Integer.parseInt(text);
                            } catch (NumberFormatException e) {
                                Log.e(TAG, "[WiFi] Bad timeout value: " + text, e);
                            }
                        } else if ("rounds".equals(currentTag)) {
                            try {
                                roundsHolder[0] = Integer.parseInt(text);
                            } catch (NumberFormatException e) {
                                Log.e(TAG, "[WiFi] Bad rounds value: " + text, e);
                            }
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
        return list;
    }

    // ==================== 网络源持续监测 ====================

    private void startNetworkSourceMonitor(Context ctx) {
        ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);

        // 通过 NetworkCallback 实时监听以太网传输（USB 以太网/RJ45）。
        // 真实以太网插入后系统建立 network agent（配好 IP）即触发 onAvailable，
        // 比轮询 getAllNetworks 更及时。
        ConnectivityManager.NetworkCallback ethernetCb = null;
        if (cm != null) {
            try {
                NetworkRequest req = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                        .build();
                ethernetCb = new ConnectivityManager.NetworkCallback() {
                    @Override
                    public void onAvailable(Network network) {
                        Log.i(TAG, "[NetMon] Ethernet network available.");
                        sExternalNetDetected = true;
                        notifyWifi(ctx, "已检测到 Ethernet/有线网络，优先使用", 1, 1, false, true);
                    }

                    @Override
                    public void onLost(Network network) {
                        Log.i(TAG, "[NetMon] Ethernet network lost.");
                        sExternalNetDetected = false;
                        // 以太网断开：自动打开 WiFi 并尝试重连
                        requestWifiReconnect(ctx);
                    }
                };
                cm.registerNetworkCallback(req, ethernetCb);
                Log.i(TAG, "[NetMon] Ethernet NetworkCallback registered.");
            } catch (Exception e) {
                Log.e(TAG, "[NetMon] registerNetworkCallback error", e);
                ethernetCb = null;
            }
        }

        final ConnectivityManager.NetworkCallback cb = ethernetCb;
        new Thread(() -> {
            PowerManager.WakeLock wl = acquireWakeLock(ctx, "PI:netmon");
            try {
                Log.i(TAG, "[NetMon] Monitor started.");
                while (!sNetMonStopRequested) {
                    boolean up = isNonWifiInternetLinkedUp(ctx);
                    if (up && !sExternalNetDetected) {
                        Log.i(TAG, "[NetMon] Non-WiFi/cellular internet source detected (carrier up).");
                        // 以太网优先于 WiFi：即使 WiFi 已连，也提示以太网可用，
                        // 让系统有机会将以太网作为默认网络。
                        notifyWifi(ctx, "已检测到 Ethernet/有线网络，优先使用", 1, 1, false, true);
                    } else if (!up && sExternalNetDetected) {
                        Log.i(TAG, "[NetMon] External source gone.");
                        // 以太网断开：自动打开 WiFi 并尝试重连
                        requestWifiReconnect(ctx);
                    }
                    sExternalNetDetected = up;
                    sleep(NETMON_POLL_INTERVAL_MS);
                }
                Log.i(TAG, "[NetMon] Monitor stopped.");
            } catch (Exception e) {
                Log.e(TAG, "[NetMon] crash", e);
            } finally {
                if (cb != null) {
                    try { cm.unregisterNetworkCallback(cb); } catch (Exception ignored) { }
                }
                releaseWakeLock(wl);
            }
        }, "PI-NetMon").start();
    }

    /**
     * 检测是否存在非 WiFi、非蜂窝的互联网源已接入且可用。
     * 两层判断：
     * 1) ConnectivityManager：当前已有非 WiFi/蜂窝传输（ETHERNET/USB/BLUETOOTH/VPN）的可用网络；
     * 2) sysfs 兜底：存在未在 WiFi/蜂窝/虚拟名单内的接口且链路 up（覆盖 tether 尚未注册网络时）。
     */
    private boolean isNonWifiInternetLinkedUp(Context ctx) {
        if (hasNonWifiNetworkCapabilities(ctx)) {
            return true;
        }
        return isExternalInterfaceCarrierUp();
    }

    /**
     * 以太网断开后自动打开 WiFi 并尝试连接。
     * 通过 sWifiReconnectPending 去重，避免 NetMon 轮询/回调多次触发；
     * 开新线程执行，不阻塞 NetMon 轮询循环。
     */
    private void requestWifiReconnect(Context ctx) {
        if (sWifiReconnectPending) {
            Log.d(TAG, "[NetMon] WiFi reconnect already pending, skip.");
            return;
        }
        sWifiReconnectPending = true;
        Log.i(TAG, "[NetMon] Ethernet lost, requesting WiFi reconnect.");
        new Thread(() -> {
            PowerManager.WakeLock wl = acquireWakeLock(ctx, "PI:wifi-reconnect");
            try {
                WifiManager wm = ctx.getSystemService(WifiManager.class);
                if (wm != null && !wm.isWifiEnabled()) {
                    Log.i(TAG, "[NetMon] Enabling WiFi after ethernet loss...");
                    boolean en = wm.setWifiEnabled(true);
                    Log.i(TAG, "[NetMon] setWifiEnabled(true)=" + en);
                    sleep(3000);
                }
                // 复用 WiFi 状态机连接配置的 SSID（以太网刚消失时 sExternalNetDetected=false，
                // 不会命中跳过分支）。
                runWifiStateMachine(ctx);
            } catch (Exception e) {
                Log.e(TAG, "[NetMon] WiFi reconnect crash", e);
            } finally {
                releaseWakeLock(wl);
                sWifiReconnectPending = false;
            }
        }, "PI-WifiReconnect").start();
    }

    private boolean hasNonWifiNetworkCapabilities(Context ctx) {
        try {
            ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
            if (cm == null) return false;
            Network[] networks = cm.getAllNetworks();
            if (networks == null) return false;
            for (Network n : networks) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc == null) continue;
                boolean isWifi = nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                boolean isCellular = nc.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR);
                boolean isVpn = nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN);
                // VPN 不算外部网络源：VPN(tun0) 依赖底层真实链路，纯 VPN 不表示已联网。
                // 只有不含 WiFi/蜂窝/VPN 的真实物理链路（以太网/USB/蓝牙）且有 INTERNET 才算。
                if (!isWifi && !isCellular && !isVpn
                        && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    Log.i(TAG, "[NetMon] Non-WiFi/cellular network available: "
                            + nc.toString());
                    return true;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "[NetMon] hasNonWifiNetworkCapabilities error", e);
        }
        return false;
    }

    private boolean isExternalInterfaceCarrierUp() {
        try {
            File netDir = new File("/sys/class/net");
            File[] interfaces = netDir.listFiles();
            if (interfaces == null) {
                // system_app 读 /sys/class/net 被 SELinux 拒绝（listFiles 返回 null），
                // 属预期：ConnectivityManager/NetworkCallback 是主检测路径。
                // 仅首次记录一次，避免每 1s 刷屏。
                if (!sSysfsNotReadableLogged) {
                    sSysfsNotReadableLogged = true;
                    Log.w(TAG, "[NetMon] /sys/class/net not readable (SELinux), "
                            + "ethernet detection via ConnectivityManager/NetworkCallback.");
                }
                return false;
            }
            for (File iface : interfaces) {
                String name = iface.getName();
                if (name == null || name.equals("lo")) continue;
                // 排除 WiFi（wlan/p2p）与蜂窝（rmnet/r_rmnet/wwan/ccmni）
                if (name.startsWith("wlan") || name.startsWith("p2p")
                        || name.startsWith("rmnet") || name.startsWith("r_rmnet")
                        || name.startsWith("wwan") || name.startsWith("ccmni")) continue;
                // 排除虚拟/隧道接口，避免 carrier 误判
                if (name.startsWith("dummy") || name.startsWith("sit")
                        || name.startsWith("ip_vti") || name.startsWith("ip6")
                        || name.startsWith("bond") || name.startsWith("tun")
                        || name.startsWith("tap") || name.startsWith("gretap")
                        || name.startsWith("veth") || name.startsWith("erspan")
                        || name.startsWith("ifb")) continue;
                File carrier = new File(iface, "carrier");
                if (carrier.exists()) {
                    try (BufferedReader cbr = new BufferedReader(new FileReader(carrier))) {
                        String c = cbr.readLine();
                        if ("1".equals(c)) {
                            Log.i(TAG, "[NetMon] Interface " + name + " carrier up.");
                            return true;
                        }
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "[NetMon] Error checking interfaces via sysfs", e);
        }
        return false;
    }

    // ==================== 动态 WiFi 状态 receiver ====================

    /**
     * 开机初期接管 WiFi 控制权：立即关闭 WiFi，阻止系统自动重连已保存网络。
     * 等待关闭完成后由 runWifiStateMachine 统一开启并按 config 顺序连接。
     */
    private void takeOverWifiControl(Context ctx) {
        WifiManager wm = ctx.getSystemService(WifiManager.class);
        if (wm == null) return;
        if (!wm.isWifiEnabled()) {
            Log.i(TAG, "[WiFi] Takeover: WiFi already off.");
            return;
        }
        Log.i(TAG, "[WiFi] Takeover: disabling WiFi to prevent auto-reconnect.");
        boolean ok = wm.setWifiEnabled(false);
        Log.i(TAG, "[WiFi] Takeover: setWifiEnabled(false)=" + ok);
        for (int i = 0; i < 10; i++) {
            if (!wm.isWifiEnabled()) break;
            sleep(1000);
        }
        Log.i(TAG, "[WiFi] Takeover: WiFi off=" + !wm.isWifiEnabled());
    }

    /**
     * 动态注册 NETWORK_STATE_CHANGED_ACTION receiver。
     * Android 8+ 对 manifest 静态注册的隐式广播施加后台限制，
     * 而动态注册只要 app 进程存活即可持续收到，能及时捕获手动连接的非预期 SSID。
     */
    private void registerWifiStateReceiver(Context ctx) {
        if (sWifiStateReceiver != null) return;
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                if (!WifiManager.NETWORK_STATE_CHANGED_ACTION.equals(intent.getAction())) return;
                android.net.NetworkInfo ni = intent.getParcelableExtra(WifiManager.EXTRA_NETWORK_INFO);
                if (ni == null || !ni.isConnected()) return;
                Context app = c.getApplicationContext();
                WifiManager wm = app.getSystemService(WifiManager.class);
                if (wm == null) return;
                WifiInfo info = wm.getConnectionInfo();
                if (info == null || info.getNetworkId() == -1
                        || info.getSupplicantState() != SupplicantState.COMPLETED) {
                    return;
                }
                String ssid = info.getSSID();
                if (ssid == null) return;
                ssid = ssid.replace("\"", "");
                if (isExpectedSsid(app, ssid)) {
                    Log.i(TAG, "[WiFi] Dynamic STATE_CHANGE connected expected: " + ssid);
                } else {
                    Log.i(TAG, "[WiFi] Dynamic STATE_CHANGE caught manual Wi-Fi: " + ssid);
                    rememberManualWifi(app, ssid);
                }
            }
        };
        try {
            IntentFilter filter = new IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION);
            ctx.registerReceiver(receiver, filter);
            sWifiStateReceiver = receiver;
            Log.i(TAG, "[WiFi] Dynamic STATE_CHANGE receiver registered.");
        } catch (Exception e) {
            Log.e(TAG, "[WiFi] registerWifiStateReceiver error", e);
        }
    }

    // ==================== 手动 SSID 固化 ====================

    private synchronized void rememberManualWifi(Context ctx, String ssid) {
        if (ssid == null || ssid.isEmpty() || "<unknown ssid>".equals(ssid)) {
            Log.w(TAG, "[WiFi] rememberManualWifi: skip invalid ssid=" + ssid);
            return;
        }
        SharedPreferences prefs = ctx.createDeviceProtectedStorageContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        Set<String> manualWifis = prefs.getStringSet("manual_wifis", new HashSet<>());
        Set<String> newSet = new HashSet<>(manualWifis);
        if (newSet.add(ssid)) {
            boolean ok = prefs.edit().putStringSet("manual_wifis", newSet).commit();
            Log.i(TAG, "[WiFi] Remembered manual Wi-Fi: " + ssid + " (commit=" + ok + ")");
        } else {
            Log.i(TAG, "[WiFi] Manual Wi-Fi already known: " + ssid);
        }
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
     * 自启用 GMS/GSF 签入通知监听。
     * 调用 NotificationManager.setNotificationListenerAccessGranted() 注册
     * CheckinNotificationListener，system_server 随即绑定并开始拦截
     * GMS/GSF 签入完成通知（system_app UID=system，checkNotificationListenerAccess 放行）。
     */
    private void enableCheckinListener(Context ctx) {
        try {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            ComponentName cn = new ComponentName(ctx, CheckinNotificationListener.class);
            nm.setNotificationListenerAccessGranted(cn, true, true);
            Log.i(TAG, "[Checkin] enabled listener=" + cn.flattenToShortString());
        } catch (Exception e) {
            Log.e(TAG, "[Checkin] enableCheckinListener error", e);
        }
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
