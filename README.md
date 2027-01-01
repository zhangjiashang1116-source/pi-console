# Pi 控制台 Android App

树莓派远程控制 App（原生 Android + Kotlin），核心解决**户外无网时如何连上树莓派**的问题。

## 核心思路（重要）

户外无网时，手机和树莓派都不在任何网络里，无法通过 WiFi/网页访问。所以：

1. **第一步（无网）**：手机 App 通过**蓝牙 SPP** 直连树莓派（设备名 `PI-7B4A`），下发配网指令。
2. **第二步（配网后）**：树莓派连上 WiFi，手机走 HTTP 获取状态、上传文件。

蓝牙协议与树莓派 `bt_control.py` 完全一致（每行 JSON，以 `\n` 结尾）：

```
{"cmd":"hello"}                          → 返回设备信息 + 唯一 ID
{"cmd":"status"}                         → CPU/内存/磁盘/温度
{"cmd":"wifi-list"}                      → 扫描 WiFi
{"cmd":"wifi-connect","ssid":"..","psk":".."}  → 连接 WiFi
{"cmd":"reboot"} / {"cmd":"shutdown"}    → 重启/关机
{"cmd":"cancel-power"}                   → 取消
{"cmd":"screen","mode":"mirror|extend"}  → 屏幕复制/扩展
```

## 功能清单

- 搜索并连接树莓派（过滤 `PI-` 前缀设备名）
- 主页显示 CPU / 内存 / 磁盘占用 + 温度
- WiFi 配网（蓝牙下发）
- 上传文件（图片/视频/其他，配网后走 WiFi HTTP）
- 电源控制（重启/关机/取消）
- 屏幕控制（复制/扩展切换）

## 工程结构

```
android-app/
├── build.gradle              # 顶层构建配置
├── settings.gradle
├── gradle.properties
├── .github/workflows/build.yml  # 云端打包工作流
└── app/
    ├── build.gradle          # App 模块配置
    ├── proguard-rules.pro
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/pi/console/
        │   ├── MainActivity.kt      # 主界面
        │   ├── BluetoothManager.kt  # 蓝牙 SPP 连接
        │   └── ApiClient.kt         # HTTP API（配网后）
        └── res/
            ├── layout/activity_main.xml
            ├── values/ (colors, strings, themes)
            ├── drawable/ (bg_card, 图标)
            └── mipmap-anydpi-v26/ (自适应图标)
```

## 打包 APK（两种方式）

### 方式一：云端打包（推荐，无需本机环境）

1. 把 `android-app/` 整个目录推到一个 GitHub 仓库。
2. 在仓库的 **Actions** 页面，手动运行 **Build APK** 工作流。
3. 等几分钟，从 Artifacts 下载 `PiConsole-APK`。

### 方式二：本地打包（需装 Android Studio）

1. 用 Android Studio 打开 `android-app/` 目录。
2. 等 Gradle 同步完成，点 **Build → Build APK(s)**。

## 蓝牙权限说明

- Android 12+ 需要 `BLUETOOTH_CONNECT` + `BLUETOOTH_SCAN` 权限，App 启动时会自动请求。
- Android 11 及以下需要定位权限（系统要求蓝牙扫描必须开定位）。

## 与树莓派端配合

树莓派端需已运行：
- `bt-control` 服务（经典蓝牙 SPP，设备名 `PI-7B4A`）—— 已部署
- `pi-dashboard` 服务（HTTP API，80/5000 端口）—— 已部署

首次连接后，App 会通过 `hello` 指令拿到设备唯一 ID 并显示。
