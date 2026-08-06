# PreloadInstaller

`PreloadInstaller` 是一个运行在 `system_app` 域的特权系统应用，主要负责设备双清后的首次开机自动化部署、静默安装预装软件、自动连接 Wi-Fi，以及为命令行提供特权接口。

## 核心功能

### 1. 静默预装应用 (首次开机)
应用会在设备首次开机（双清后）时自动扫描 `/product/etc/preloads/` 目录下的 `.dat` 文件（重命名后的 APK 文件），并利用 `PackageInstaller` 发起静默安装。安装完成后会写入 SharedPreferences，后续开机将跳过此步骤。

### 2. 环境自动化部署 (首次开机)
检测 `/product/etc/preloads/env_mask_full_snapshot.tar.gz` 环境包。如果存在，会通过设置系统属性 `sys.env.deploy=1` 触发底层的 `init.rc` 部署脚本，并轮询等待 `sys.env.deploy.done=1` 完成标志。环境部署完毕后，**将自动重启设备**。

### 3. 自动连接 Wi-Fi (每次开机)
每次设备启动且硬件初始化完成后，应用会读取 `/product/etc/preloads/wifi_config.xml` 配置文件，并通过 `WifiNetworkSuggestion` API 静默配置并轮询连接到指定的 SSID。一旦连接成功即自动停止轮询。

### 4. 特权 Shell 命令接口 (CLI Provider)
应用提供了一个 `ContentProvider`，URI 为 `content://com.android.preloadinstaller.shell`。
它允许 `adb shell` (uid=2000) 或 `root` (uid=0) 通过 `content call` 发起特权调用，从而跨越 SELinux 限制执行敏感操作：
- **`seek` 方法**：调用底层的 `/system/bin/seek 0 id` 并自动注入 `SU_AUTH_TOKEN`。由于 App 在 `system_app` 域，可以完成到 `seek` 的安全域转换。
- **`read-packages` 方法**：通过 Unix Domain Socket (`/dev/socket/securityprop_monitor`) 与后端的 C++ 守护进程通信，获取目前被 LSPosed Hook 的应用包名列表。

## 配置文件模板 (Wi-Fi 自动连接)

请将以下模板保存为 `wifi_config.xml` 并使用COPY_FILES宏函数推送到 `/product/etc/preloads/wifi_config.xml` 路径：

```xml
<?xml version="1.0" encoding="utf-8"?>
<config>
    <!-- 单个 SSID 连接超时时间 (秒) -->
    <timeout>7</timeout>
    <!-- 所有 SSID 列表的轮询重试总圈数 -->
    <rounds>3</rounds>

    <!-- 配置需要自动连接的 WiFi 网络，可配置多个，将按顺序尝试 -->
    <network ssid="YOUR_WIFI_NAME_1" psk="YOUR_WIFI_PASSWORD_1" />
    <network ssid="YOUR_WIFI_NAME_2" psk="YOUR_WIFI_PASSWORD_2" />
</config>
```

## 使用 CLI 接口的示例

获取 LSPosed 被 Hook 列表：
```bash
adb shell content call --uri content://com.android.preloadinstaller.shell --method read-packages
```

执行 seek 提权指令：
```bash
adb shell content call --uri content://com.android.preloadinstaller.shell --method seek
```
