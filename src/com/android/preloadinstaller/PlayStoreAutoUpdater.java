package com.android.preloadinstaller;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.PowerManager;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * Play Store 系统应用自动更新（仅更新系统应用/组件，非第三方应用）。
 *
 * 架构：Java 闸门 + C++ 执行。
 *   - 本类（system_app）只负责双状态限位等待 + 触发：
 *       1. 双状态限位：联网 + ping 通 google.com，两个都通过才继续，否则无限期等待
 *       2. 通过 setprop sys.playstore.update_request=1 触发 init .rc 的
 *          `exec u:r:su:s0 root root -- securityprop_monitor --force-update`
 *   - securityprop_monitor（root daemon）的 C++ forceUpdateNow() 以 root 执行：
 *       模拟 AC/不限流量/force-idle → setup 标志位 → GSF 签入 →
 *       踹 Finsky job scheduler 2 次（每次等流量空闲）→ reset dumpsys。
 *
 * App 进程（system_app）bounding set 为空，无法 exec 带文件 capability 的 seek，
 * 因此特权命令一律走 securityprop_monitor 的 root 通道，而非本地 exec。
 */
public class PlayStoreAutoUpdater {

    private static final String TAG = "PreloadPlayUpdate";

    private static final String PROP_TRIGGER = "sys.playstore.update_request";
    private static final String PROP_DONE = "sys.playstore.update_done";

    private static final long POLL_INTERVAL_MS = 5000L;
    private static final long UPDATE_TIMEOUT_MS = 10 * 60 * 1000L;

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
        try {
            // ---- 双状态限位：联网 + ping 通 google.com，两个都通过才继续 ----
            waitForDualGate();

            // ---- 触发 C++ root 通道执行完整更新流程 ----
            setProp(PROP_DONE, "0");   // 先清完成标志
            setProp(PROP_TRIGGER, "1");
            Log.i(TAG, "Triggered securityprop_monitor --force-update via " + PROP_TRIGGER);

            // C++ 完整流程（双闸门→模拟→签入→踹 Finsky→reset）完成后会置
            // sys.playstore.update_done=1。轮询确认后才认为本次更新执行成功，
            // 避免 C++ 未完成（如 Finsky 未初始化）就误标 done 导致后续开机跳过。
            long deadline = System.currentTimeMillis() + UPDATE_TIMEOUT_MS;
            while (System.currentTimeMillis() < deadline) {
                if ("1".equals(getProp(PROP_DONE))) {
                    mSuccess = true;
                    Log.i(TAG, "Play Store auto-update completed (C++ acked).");
                    return;
                }
                refreshWakeLock();
                sleep(POLL_INTERVAL_MS);
            }
            Log.w(TAG, "Play Store auto-update timeout waiting for C++ ack.");
        } catch (Exception e) {
            Log.e(TAG, "Play Store auto-update failed", e);
        } finally {
            releaseWakeLock();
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
            boolean pingOk = pingGoogle();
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
            // 优先查 active network；TUN 代理（FlClash）场景下系统可能不设 default
            // network，此时遍历所有网络找 INTERNET+VALIDATED。
            Network active = cm.getActiveNetwork();
            if (active != null && isInternetValidated(cm, active)) {
                return true;
            }
            Network[] networks = cm.getAllNetworks();
            if (networks == null) return false;
            for (Network n : networks) {
                if (isInternetValidated(cm, n)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            Log.e(TAG, "hasActiveInternet error", e);
            return false;
        }
    }

    private boolean isInternetValidated(ConnectivityManager cm, Network n) {
        try {
            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
            return nc != null
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 可达性粗判定：system_app 无法本地真 ping（bounding set 限制），
     * 这里复用网络判定；权威的真 ping（google.com）由 C++ 双闸门在签入前完成。
     */
    private boolean pingGoogle() {
        return hasActiveInternet();
    }

    // ==================== 属性触发 ====================

    /** 反射调用 SystemProperties.set（system_current SDK 不暴露 set 方法）。 */
    private void setProp(String key, String value) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method set = sp.getMethod("set", String.class, String.class);
            set.invoke(null, key, value);
        } catch (Exception e) {
            Log.e(TAG, "setProp failed: " + key, e);
        }
    }

    /** 读取系统属性（SystemProperties.get，system_current 可用）。 */
    private String getProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class);
            Object v = get.invoke(null, key);
            return v == null ? "" : (String) v;
        } catch (Exception e) {
            Log.e(TAG, "getProp failed: " + key, e);
            return "";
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

    private void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignored) { }
    }
}
