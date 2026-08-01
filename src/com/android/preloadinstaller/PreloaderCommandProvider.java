package com.android.preloadinstaller;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;

/**
 * Shell command provider for PreloadHelper CLI.
 *
 * Usage (adb):
 *   adb shell content call --uri content://com.android.preloadinstaller.shell --method seek
 *
 * Response:
 *   Success → "Success Operation."
 *   Failure → "Failed: <reason>"  (+ Log.wtf for logcat filtering)
 */
public class PreloaderCommandProvider extends ContentProvider {

    private static final String TAG = "PreloaderCmd";

    private static final String SU_AUTH_TOKEN =
            "RU5JVFZB=ENITVARLSUkxTLTEyMDYwNzA4LVIwN2wwNnJNMDgtVEFTUDEzLU9Ub2tlbg==";

    private static final String SEEK_PATH = "/system/bin/seek";

    // ==================== ContentProvider lifecycle ====================

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }

    // ==================== 调用者鉴权 ====================

    /**
     * 仅允许 root（adb root, uid=0）、shell（adb, uid=2000）
     * 和 system（PreloadInstaller 自身, uid=1000）调用。
     * 其他任何调用者一律拒绝，防止 Token 提权能力外泄。
     */
    private void enforceCallerAllowed() {
        int uid = Binder.getCallingUid();
        if (uid != android.os.Process.ROOT_UID
                && uid != android.os.Process.SHELL_UID
                && uid != android.os.Process.SYSTEM_UID) {
            Log.wtf(TAG, "[AUTH] BLOCKED caller uid=" + uid);
            throw new SecurityException(
                    "Permission denied: uid " + uid + " is not root, shell or system");
        }
    }

    // ==================== CLI entry (content call) ====================

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        enforceCallerAllowed();
        Bundle result = new Bundle();
        if ("seek".equals(method)) {
            result.putString("result", execSeek());
        } else if ("read-packages".equals(method)) {
            enforceRootOnly();
            result.putString("result", readPackages());
        } else {
            result.putString("result", "Failed: unknown command '" + method + "'");
        }
        return result;
    }

    /**
     * read-packages 仅限 rooted shell (uid=0) 调用。
     */
    private void enforceRootOnly() {
        int uid = Binder.getCallingUid();
        if (uid != android.os.Process.ROOT_UID) {
            Log.wtf(TAG, "[AUTH] read-packages BLOCKED uid=" + uid);
            throw new SecurityException(
                    "read-packages requires root (uid=0), got uid=" + uid);
        }
    }

    // ==================== read-packages command ====================

    /**
     * 连接 securityprop_monitor daemon 的 unix socket，读取当前已监控的包名列表。
     * Socket 由 init 创建，位于 /dev/socket/securityprop_monitor（RESERVED namespace）。
     *
     * 协议："SCOPE <count>\n<pkg>\n<pkg>\n..."
     *
     * @return 包名列表（每行一个），或 "Failed: <reason>"
     */
    private String readPackages() {
        // Retry up to 3 times to handle transient EAGAIN from daemon
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                return readPackagesOnce();
            } catch (java.io.IOException e) {
                if (attempt < 2 && e.getMessage() != null
                        && e.getMessage().contains("Try again")) {
                    Log.w(TAG, "[read-packages] EAGAIN, retry " + (attempt + 1));
                    try { Thread.sleep(200); } catch (InterruptedException ignored) { }
                    continue;
                }
                String reason = e.getClass().getSimpleName() + ": " + e.getMessage();
                Log.wtf(TAG, "[read-packages] Failed to connect daemon", e);
                return "Failed: " + reason;
            } catch (Exception e) {
                String reason = e.getClass().getSimpleName() + ": " + e.getMessage();
                Log.wtf(TAG, "[read-packages] Failed to connect daemon", e);
                return "Failed: " + reason;
            }
        }
        return "Failed: max retries exceeded";
    }

    private String readPackagesOnce() throws Exception {
        LocalSocket socket = null;
        try {
            socket = new LocalSocket();
            socket.connect(new LocalSocketAddress(
                    "securityprop_monitor", LocalSocketAddress.Namespace.RESERVED));
            socket.setSoTimeout(3000);

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream()));

            // First line: "SCOPE <count>"
            String header = reader.readLine();
            if (header == null || !header.startsWith("SCOPE ")) {
                Log.wtf(TAG, "[read-packages] Bad header: " + header);
                return "Failed: invalid daemon response";
            }

            int count = Integer.parseInt(header.substring(6).trim());
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < count; i++) {
                String pkg = reader.readLine();
                if (pkg == null) break;
                if (sb.length() > 0) sb.append('\n');
                sb.append(pkg);
            }

            Log.i(TAG, "[read-packages] Got " + count + " packages");
            return sb.length() > 0 ? sb.toString() : "(empty)";
        } finally {
            if (socket != null) {
                try { socket.close(); } catch (Exception ignored) { }
            }
        }
    }

    // ==================== seek command ====================

    /**
     * 直接调用 seek 二进制（setuid root + Token 鉴权）。
     * SELinux: domain_auto_trans(system_app, seek_exec, seek) 已完成域转换。
     * 注意：不可通过 su 包装调用，system_app 域被 neverallow 禁止执行 su_exec。
     *
     * @return "Success Operation." 或 "Failed: <reason>"
     */
    private String execSeek() {
        Process process = null;
        try {
            // seek [WHO [COMMAND]] — 以 root 身份执行 id 验证提权链路
            ProcessBuilder pb = new ProcessBuilder(SEEK_PATH, "0", "id");
            pb.environment().put("SU_AUTH_TOKEN", SU_AUTH_TOKEN);
            pb.redirectErrorStream(true);
            process = pb.start();

            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(line);
                }
            }

            int exitCode = process.waitFor();
            String output = sb.toString().trim();

            if (exitCode == 0) {
                Log.i(TAG, "[seek] Success. output=" + output);
                return "Success Operation.";
            } else {
                String reason = output.isEmpty()
                        ? "exit code " + exitCode
                        : output;
                // Fatal 断点：方便 adb logcat -s PreloaderCmd:* 过滤
                Log.wtf(TAG, "[seek] REJECTED. exit=" + exitCode
                        + " reason=" + reason);
                return "Failed: " + reason;
            }
        } catch (Exception e) {
            String reason = e.getClass().getSimpleName() + ": " + e.getMessage();
            Log.wtf(TAG, "[seek] Fatal exception", e);
            return "Failed: " + reason;
        } finally {
            if (process != null) process.destroy();
        }
    }
}
