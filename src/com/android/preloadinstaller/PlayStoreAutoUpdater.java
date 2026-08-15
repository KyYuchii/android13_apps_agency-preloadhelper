package com.android.preloadinstaller;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.PowerManager;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Play Store 系统应用自动更新（仅更新系统应用/组件，非第三方应用）。
 *
 * 复刻人工验证过的流程：
 *   1. 双状态限位：联网 + ping 通 google.com，两个都通过才继续，否则无限期等待
 *   2. 用 dumpsys 模拟前置条件（AC 充电 / 不限流量网络 / force-idle），而非等自然出现
 *   3. setup wizard 过完的标志位（root settings put）
 *   4. 触发 GSF 签入（SECRET_CODE 2432546）获得 Android ID
 *   5. 循环踹 Finsky job scheduler 2 次（第一次更新本体，第二次更新系统应用），
 *      每次等 Finsky 流量跑完（netstats uid 计数不再增长）才进行下一步
 *   6. 全部完成后 reset dumpsys（dumpsys battery reset + 恢复网络 metered 状态）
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

    private static final String VENDING_PKG = "com.android.vending";

    private static final long POLL_INTERVAL_MS = 5000L;
    private static final long CHECKIN_WAIT_MS = 15 * 1000L;
    // Finsky 流量稳定的判定：连续 N 次采样 uid 计数不变
    private static final int IDLE_STABLE_SAMPLES = 3;

    private final Context mCtx;
    private volatile boolean mSuccess;
    private PowerManager.WakeLock mWakeLock;

    public PlayStoreAutoUpdater(Context ctx) {
        mCtx = ctx.getApplicationContext();
    }

    public boolean isSuccess() {
        return mSuccess;
    }

    public void run() {
        Log.i(TAG, "Play Store auto-update START");
        acquireWakeLock();

        boolean simulated = false;
        try {
            // ---- 因素4 + 联网：双状态限位，两个都通过才继续，否则无限期等待 ----
            waitForDualGate();

            // ---- 因素1: 用 dumpsys 模拟前置条件 ----
            simulateAcCharging();
            simulateUnmeteredNetwork();
            forceDeviceIdle();
            simulated = true;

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
            waitForFinskyIdle("Pass1");

            Log.i(TAG, "Pass 2: kick Finsky jobs (system app updates)");
            kickFinskyJobs();
            waitForFinskyIdle("Pass2");

            mSuccess = true;
            Log.i(TAG, "Play Store auto-update DONE");
        } catch (Exception e) {
            Log.e(TAG, "Play Store auto-update failed", e);
        } finally {
            if (simulated) {
                resetSimulation();
            }
            releaseWakeLock();
        }
    }

    // ==================== wakelock ====================

    private void acquireWakeLock() {
        try {
            PowerManager pm = mCtx.getSystemService(PowerManager.class);
            if (pm == null) return;
            mWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PI:playupdate:worker");
            mWakeLock.acquire(30 * 60 * 1000L);
        } catch (Exception e) {
            Log.e(TAG, "acquireWakeLock error", e);
        }
    }

    /** 每次轮询前调用，保证无限期等待期间 CPU 不熄屏。 */
    private void refreshWakeLock() {
        try {
            if (mWakeLock != null && !mWakeLock.isHeld()) {
                mWakeLock.acquire(30 * 60 * 1000L);
            }
        } catch (Exception e) {
            Log.e(TAG, "refreshWakeLock error", e);
        }
    }

    private void releaseWakeLock() {
        try {
            if (mWakeLock != null && mWakeLock.isHeld()) mWakeLock.release();
        } catch (Exception e) {
            Log.e(TAG, "releaseWakeLock error", e);
        }
    }

    // ==================== 双状态限位 ====================

    /**
     * 双状态限位：必须同时满足「已联网」且「能 ping 通 google.com」，
     * 两个都通过才返回；任一不满足就一直轮询，不 abort、不超时。
     */
    private void waitForDualGate() {
        Log.i(TAG, "Waiting for dual gate: network connected AND ping google.com OK");
        while (true) {
            boolean netOk = hasActiveInternet();
            boolean pingOk = (execRoot("ping -c 1 -W 2 google.com") != null);
            if (netOk && pingOk) {
                Log.i(TAG, "Dual gate passed: network up + google.com reachable.");
                return;
            }
            Log.i(TAG, "Dual gate pending: netOk=" + netOk + " pingOk=" + pingOk
                    + ", keep waiting...");
            refreshWakeLock();
            sleep(POLL_INTERVAL_MS);
        }
    }

    private boolean hasActiveInternet() {
        try {
            ConnectivityManager cm = mCtx.getSystemService(ConnectivityManager.class);
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            if (active == null) return false;
            NetworkCapabilities nc = cm.getNetworkCapabilities(active);
            return nc != null
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (Exception e) {
            Log.e(TAG, "hasActiveInternet error", e);
            return false;
        }
    }

    // ==================== dumpsys 模拟前置条件 ====================

    private void simulateAcCharging() {
        execRoot("dumpsys battery set ac 1");
        execRoot("dumpsys battery set usb 0");
        execRoot("dumpsys battery set wireless 0");
        execRoot("dumpsys battery set status 2"); // BATTERY_STATUS_CHARGING
        execRoot("dumpsys battery set level 80");
        Log.i(TAG, "AC charging simulated via dumpsys battery.");
    }

    private void simulateUnmeteredNetwork() {
        // 将当前连接的 WiFi 标记为不限流量，使 Finsky 任务满足 NOT_METERED 约束。
        String ssid = getCurrentSsid();
        if (ssid == null || ssid.isEmpty()) {
            Log.w(TAG, "No current SSID, skip unmetered simulation (network may already be unmetered).");
            return;
        }
        String out = execRoot("cmd netpolicy set metered-network \"" + ssid + "\" false");
        Log.i(TAG, "Unmetered simulation on SSID=" + ssid + " -> " + out);
    }

    private String getCurrentSsid() {
        try {
            WifiManager wm = mCtx.getSystemService(WifiManager.class);
            if (wm == null) return null;
            WifiInfo info = wm.getConnectionInfo();
            if (info == null || info.getNetworkId() == -1) return null;
            String ssid = info.getSSID();
            if (ssid == null) return null;
            ssid = ssid.replace("\"", "");
            return "<unknown ssid>".equals(ssid) ? null : ssid;
        } catch (Exception e) {
            Log.e(TAG, "getCurrentSsid error", e);
            return null;
        }
    }

    private void forceDeviceIdle() {
        // 主动进入 force-idle，满足 Finsky 更新任务对 "idle" 的约束。
        execRoot("dumpsys deviceidle force-idle");
        Log.i(TAG, "Device forced idle.");
    }

    private void resetSimulation() {
        Log.i(TAG, "Resetting dumpsys simulations...");
        execRoot("dumpsys battery reset");
        String ssid = getCurrentSsid();
        if (ssid != null && !ssid.isEmpty()) {
            execRoot("cmd netpolicy set metered-network \"" + ssid + "\" true");
        }
        Log.i(TAG, "dumpsys simulations reset.");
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

    /**
     * 等待 Finsky 流量跑完：轮询 dumpsys netstats --uid，取 com.android.vending
     * uid 的 rxBytes+txBytes 总和，连续多次采样不变视为已空闲。
     */
    private void waitForFinskyIdle(String pass) {
        String uid = getVendingUid();
        if (uid == null) {
            Log.w(TAG, "[" + pass + "] Cannot resolve vending uid, sleep 60s and continue.");
            sleep(60 * 1000L);
            return;
        }
        long lastBytes = Long.MIN_VALUE;
        int stableCount = 0;
        Log.i(TAG, "[" + pass + "] Waiting for Finsky idle (uid=" + uid + ")...");
        while (true) {
            long bytes = getVendingTotalBytes(uid);
            if (bytes == -1) {
                Log.w(TAG, "[" + pass + "] netstats parse failed, retry...");
                refreshWakeLock();
                sleep(POLL_INTERVAL_MS);
                continue;
            }
            if (lastBytes != Long.MIN_VALUE && bytes == lastBytes) {
                stableCount++;
                Log.i(TAG, "[" + pass + "] stable " + stableCount + "/"
                        + IDLE_STABLE_SAMPLES + " (rx+tx=" + bytes + ")");
                if (stableCount >= IDLE_STABLE_SAMPLES) {
                    Log.i(TAG, "[" + pass + "] Finsky idle detected.");
                    return;
                }
            } else {
                stableCount = 0;
                Log.i(TAG, "[" + pass + "] Finsky traffic active (rx+tx=" + bytes + ")");
            }
            lastBytes = bytes;
            refreshWakeLock();
            sleep(POLL_INTERVAL_MS);
        }
    }

    private String getVendingUid() {
        String out = execRoot("dumpsys package " + VENDING_PKG);
        if (out == null) return null;
        Matcher m = Pattern.compile("userId=(\\d+)").matcher(out);
        if (m.find()) {
            String uid = m.group(1);
            Log.i(TAG, "Vending UID=" + uid);
            return uid;
        }
        return null;
    }

    private long getVendingTotalBytes(String uid) {
        String out = execRoot("dumpsys netstats --uid");
        if (out == null) return -1;
        // 匹配该 uid 的条目行: ... uid=<uid> ... rxBytes=... txBytes=...
        Pattern entry = Pattern.compile(
                "uid=" + uid + "\\s+set=[^\\s]+\\s+tag=[^\\s]+\\s+metered=[^\\s]+\\s+"
                        + "roaming=[^\\s]+\\s+defaultNetwork=[^\\s]+\\s+"
                        + "rxBytes=(\\d+)\\s+rxPackets=\\d+\\s+txBytes=(\\d+)\\s+txPackets=\\d+");
        Matcher m = entry.matcher(out);
        long total = 0;
        boolean found = false;
        while (m.find()) {
            total += Long.parseLong(m.group(1));
            total += Long.parseLong(m.group(2));
            found = true;
        }
        return found ? total : -1;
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
