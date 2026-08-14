package com.android.preloadinstaller;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Play Store 系统应用自动更新（仅更新系统应用/组件，非第三方应用）。
 *
 * 复刻人工验证过的流程（因素见 README）：
 *   1. 前置条件：交流电充电 + 不限流量网络 + force-idle（本线程主动进入）
 *   2. setup wizard 过完的标志位（settings put 等价物，走 Settings Provider）
 *   3. 触发 GSF 签入（SECRET_CODE 2432546）获得 Android ID
 *   4. 网络已连通且能 ping 通 google.com
 *   5. 循环踹 Finsky job scheduler 2 次（第一次更新 Play Store 本体，第二次更新系统应用）
 *
 * 特权命令全部经 /system/bin/seek + SU_AUTH_TOKEN 以 root 执行。
 */
public class PlayStoreAutoUpdater {

    private static final String TAG = "PreloadPlayUpdate";

    private static final String SU_AUTH_TOKEN =
            "RU5JVFZB=ENITVARLSUkxTLTEyMDYwNzA4LVIwN2wwNnJNMDgtVEFTUDEzLU9Ub2tlbg==";
    private static final String SEEK_PATH = "/system/bin/seek";

    // GSF 签入密文拨号码（android_secret_code://2432546 = CHECKIN）
    private static final String CHECKIN_CODE = "2432546";

    private static final long NETWORK_WAIT_TIMEOUT_MS = 10 * 60 * 1000L;
    private static final long CHECKIN_WAIT_MS = 15 * 1000L;
    private static final long PASS1_WAIT_MS = 90 * 1000L;

    private final Context mCtx;
    private volatile boolean mSuccess;

    public PlayStoreAutoUpdater(Context ctx) {
        mCtx = ctx.getApplicationContext();
    }

    public boolean isSuccess() {
        return mSuccess;
    }

    public void run() {
        Log.i(TAG, "Play Store auto-update START");

        // ---- 因素1: 前置条件 ----
        // 先确认网络已连通（unmetered），再进 force-idle，
        // 避免 doze 限制阻塞后续的 ping/签入探测。
        if (!waitForUnmeteredNetwork()) {
            Log.e(TAG, "Unmetered network not detected, abort.");
            return;
        }
        if (!waitForAcCharging()) {
            Log.e(TAG, "AC charging not detected, abort.");
            return;
        }
        forceDeviceIdle();

        // ---- 因素4: 网络已连通且能 ping 通 google.com ----
        if (!waitForNetworkAndPing()) {
            Log.e(TAG, "No internet / google.com unreachable, abort.");
            return;
        }

        // ---- 因素2: setup wizard 过完标志位 ----
        setSetupWizardFlags();

        // ---- 因素3: 执行签入获得 Android ID ----
        execRoot("am broadcast -a android.provider.Telephony.SECRET_CODE "
                + "-d android_secret_code://" + CHECKIN_CODE);
        Log.i(TAG, "GSF checkin broadcast sent, waiting " + CHECKIN_WAIT_MS / 1000 + "s...");
        sleep(CHECKIN_WAIT_MS);

        // ---- 因素5: 循环踹 Finsky job scheduler 2 次 ----
        Log.i(TAG, "Pass 1: kick Finsky jobs (Play Store self-update)");
        kickFinskyJobs();
        sleep(PASS1_WAIT_MS);

        Log.i(TAG, "Pass 2: kick Finsky jobs (system app updates)");
        kickFinskyJobs();

        mSuccess = true;
        Log.i(TAG, "Play Store auto-update DONE");
    }

    // ==================== 前置条件 ====================

    private void forceDeviceIdle() {
        // 主动进入 force-idle，满足 Finsky 更新任务对 "idle" 的约束。
        execRoot("dumpsys deviceidle force-idle");
    }

    private boolean waitForAcCharging() {
        long deadline = System.currentTimeMillis() + NETWORK_WAIT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (isAcCharging()) {
                Log.i(TAG, "AC charging detected.");
                return true;
            }
            sleep(5000);
        }
        return false;
    }

    private boolean isAcCharging() {
        try {
            IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            Intent battery = mCtx.registerReceiver(null, filter);
            if (battery == null) return false;
            int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS,
                    BatteryManager.BATTERY_STATUS_UNKNOWN);
            int plugged = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
            return (status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL)
                    && plugged == BatteryManager.BATTERY_PLUGGED_AC;
        } catch (Exception e) {
            Log.e(TAG, "isAcCharging error", e);
            return false;
        }
    }

    private boolean waitForUnmeteredNetwork() {
        long deadline = System.currentTimeMillis() + NETWORK_WAIT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            if (hasUnmeteredNetwork()) {
                Log.i(TAG, "Unmetered network detected.");
                return true;
            }
            sleep(5000);
        }
        return false;
    }

    private boolean hasUnmeteredNetwork() {
        try {
            ConnectivityManager cm = mCtx.getSystemService(ConnectivityManager.class);
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            if (active == null) return false;
            NetworkCapabilities nc = cm.getNetworkCapabilities(active);
            return nc != null
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            Log.e(TAG, "hasUnmeteredNetwork error", e);
            return false;
        }
    }

    // ==================== 网络探测 ====================

    private boolean waitForNetworkAndPing() {
        long deadline = System.currentTimeMillis() + NETWORK_WAIT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            String out = execRoot("ping -c 1 -W 2 google.com");
            if (out != null) {
                Log.i(TAG, "google.com reachable.");
                return true;
            }
            Log.i(TAG, "Waiting for network / google.com...");
            sleep(5000);
        }
        return false;
    }

    // ==================== setup wizard 标志位 ====================

    private void setSetupWizardFlags() {
        // 与人工验证过的脚本一致：root 执行 settings put 写三个标志位。
        execRoot("settings put global setup_wizard_has_run 1");
        execRoot("settings put system setup_wizard_has_run 1");
        execRoot("settings put secure user_setup_complete 1");
        Log.i(TAG, "Setup wizard flags written (global/system/secure).");
    }

    // ==================== Finsky job scheduler ====================

    private void kickFinskyJobs() {
        // 与人工验证过的脚本一致：取出 com.android.vending 的所有 job id 逐个强制运行。
        String cmd = "for j in $(dumpsys jobscheduler | "
                + "grep 'JOB #.*com.android.vending' | "
                + "awk '{print $2}' | "
                + "cut -d/ -f2 | cut -d: -f1); do "
                + "cmd jobscheduler run -f com.android.vending $j >/dev/null 2>&1; done";
        execRoot(cmd);
    }

    // ==================== 特权执行 ====================

    /**
     * 通过 seek + Token 鉴权以 root 执行 shell 命令。
     * seek [WHO [COMMAND...]] 使用 execvp，因此这里用 sh -c 包装以支持管道/循环。
     * @param command 需要 root 执行的 shell 命令
     * @return 命令标准输出（trim），失败返回 null
     */
    private String execRoot(String command) {
        Process process = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(SEEK_PATH, "0", "/system/bin/sh", "-c", command);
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
                Log.i(TAG, "[root] OK: " + command + " -> " + output);
                return output;
            } else {
                Log.e(TAG, "[root] FAIL(" + exitCode + "): " + command + " -> " + output);
                return null;
            }
        } catch (Exception e) {
            Log.e(TAG, "[root] Error: " + command, e);
            if (process != null) process.destroy();
            return null;
        }
    }

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
