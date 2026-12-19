# changanyida-autostartapk

**长安逸达车机：开机自启与音乐状态栏桥接**

> 为**长安逸达（启源 A05 燃油版）**车机写的轻量工具 App。
> 实测环境：C589 平台 / MT8666 / Android 9 / 竖屏 1440×1920 / 讯飞 Autofly Launcher。

在开机 / 休眠后自动拉起指定应用并按需退回桌面，
同时把第三方播放器的播放信息桥接到桌面音乐卡片，支持卡片上的播放控制。

**分享版（`app-clean/`）不含 DMService 等厂商提权调用代码，输出未签名 APK，接收方需自行签名。**
正式版的 root 通道只做一件事：把原本要手动 adb 敲的授权命令做成界面上一个「一键修复」按钮；
桥接和自启的运行时逻辑完全不依赖 root。

> **本项目代码与文档由 AI 辅助生成**，已在上述实机环境验证；仅供参考，使用前请自行审阅代码并承担风险。

![App 界面：自启列表、授权设置与音乐桥接开关](./app-ui.png)

> 上图为车机实机截图（原生分辨率，未打码）；如需对外分享，可自行对状态栏时间等细节做遮挡。

---

## 它解决什么问题

1. **自动拉起**：车机原厂不允许第三方音乐 App 自启动，每次上车都要手动点一遍。
   本工具在开机 / 重新上车时按配置自动打开指定应用。
2. **自动回桌面**：应用启动后自动退回桌面，让音乐在后台继续播放。
3. **音乐卡片桥接**：把播放器（本文以网易云音乐车机版为例）的歌名、歌手、封面、进度显示到桌面音乐卡片，
   并让卡片上的播放 / 暂停 / 上一首 / 下一首 / 进度 / 收藏按钮真实控制播放器。

---

## 功能特性

### 自启管理

- 每个应用独立配置：`启用`（参与自启）、`回桌面`（起来后自动退回桌面留在后台）
- 可多选，勾选顺序即启动顺序
- 前一个应用若设了「回桌面」，下一个会等它退回后再启动，不会互相顶掉
- 两个时间可调：`开机后等待`、`应用起来后多久回桌面`（1~300 秒）
- 测试按钮，不用重启车机即可验证

### 音乐桥接

- 桌面「在线音乐」卡片显示第三方播放器的实时信息
- 支持播放 / 暂停 / 切歌 / 拖动进度 / 收藏
- **实时歌词**：把播放器的逐行歌词推到桌面迷你播放器（当前行）与大播放器（三行上下文）；
  换歌自动清旧歌词。数据源是播放器自身的 `MediaSession` 事件，显示走桌面歌词 Binder 接口，均不需 root
- 播放模式按钮**未实现**：点击只记录日志，不切换循环 / 随机
- 播放器无会话时自动让位，蓝牙音乐或"暂无播放音频"正常显示
- 桌面重启、休眠唤醒、远程启动后自动补推

---

## 适用环境

**实测车型：长安逸达**（启源 A05 的燃油版），车机平台 **C589**。

| 项 | 实测环境 |
| --- | --- |
| 车型 | 长安逸达 / 启源 A05 燃油版 |
| 车机 | C589 平台，MT8666 |
| 系统 | Android 9（API 28），arm64 |
| 桌面 | 讯飞 Autofly Launcher（带 `MediaRemoteServices`） |
| 播放器 | 网易云音乐车机版（`com.netease.cloudmusic.iot`，导出标准 `MediaBrowserService`） |
| 屏幕 | 竖屏 1440×1920 |
| 权限 | 无障碍、悬浮窗、通知使用权、忽略电池优化（需用户手动授予） |

> 这是针对**上述具体车型**写的工具，不是通用 App。
> 换车型 / 固件时，桌面 AIDL 事务码、播放器包名、时间参数都需要在目标机上重新验证。

---

## 快速开始

### 1. 签名

`app-clean/` 构建产出的是**未签名 APK**（`out/autostart-unsigned.apk`）。
部分车机的安装门只校验证书序列号，请按目标车机的规则自行签名后再安装：

```bash
apksigner sign --ks your.keystore --ks-key-alias your_alias \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out autostart-signed.apk autostart-unsigned.apk
```

### 2. 安装

```bash
adb install -r autostart-signed.apk
```

> 若车机的 adb 在 shell/sync 前加了校验密码，需先按车机厂商的方式开启 ADB。

### 3. 授权

打开 App，按界面引导授予：

- **无障碍服务**：保活关键。车机熄火后会 force-stop 第三方应用，一旦被停，它排的所有闹钟会被清空、自启失效。
- **显示在其他应用上层**：允许后台 `startActivity` 拉起 App。
- **通知使用权**：媒体通知探针，仅用于观测，不授予不影响主流程。
- **忽略电池优化**：避免闹钟被系统清理。

#### 正式版的「一键修复」为什么用 root

上面四项授权，在 adb shell 里各是一条命令。车机用户大多没有电脑、也不会 adb，
所以正式版调用系统应用 `com.incall.spm` 中的 **DMService**（消息类型 `DM01`，
由系统侧 daemon 以 root 执行命令）包了一层，点一次按钮依次执行：

```
pm grant <pkg> android.permission.WRITE_EXTERNAL_STORAGE
pm grant <pkg> android.permission.READ_EXTERNAL_STORAGE
appops set <pkg> SYSTEM_ALERT_WINDOW allow
cmd notification allow_listener <pkg>/<listener 组件>
cmd deviceidle whitelist +<pkg>
```

**root 的用途仅限于此**（外加把桌面 `LAUNCHER_MEDIA_TYPE` 拨回 0）：
省去用户手动敲命令，不是用来读屏、注入进程或常驻提权。
媒体数据读取走公开 `MediaBrowserService`，写桌面走 `bindService` + `Binder.transact()`，
没有一条运行时路径需要 root。

**分享版**把这段调用整个删掉了：按钮改为跳转到系统设置页，用户手动打开，
APK 里搜不到任何厂商服务名或提权代码。协议细节见下方技术文档。

### 4. 配置

在「自启应用」里勾选要拉起的应用、设置是否回桌面，打开音乐桥接开关，
点「测试」验证，不用重启车机。

---

## 技术原理

| 主题 | 文档 |
| --- | --- |
| 音乐状态栏接入：MediaBrowser 读数据 + Binder 事务写桌面 + callback 拉取 + Parcelable 对齐 + 实时歌词通道 | [网易云接入车机音乐状态栏-接口说明](./网易云接入车机音乐状态栏-接口说明-可分享版.md) |
| 自动拉起与回桌面：AlarmManager 闹钟 + 唤醒检测 + 空无障碍保活 + 启动校验 | [车机自动拉起应用并返回桌面-实现说明](./车机自动拉起应用并返回桌面-实现说明-可分享版.md) |

### 架构速览

```
开机广播 / 重新上车检测
        ↓
  AlarmManager 闹钟队列 ──► StartReceiver ──► 拉起 App / 回桌面

播放器 ──MediaBrowser──► BridgeService ──Binder 事务/callback──► 桌面音乐卡片
         └─MediaSession 歌词事件─► BridgeService ──歌词 Binder──► 桌面歌词 LiveData
```

**运行时不依赖 root**：读播放器走标准 `MediaBrowserService` / `MediaController`，
写桌面走公开的 `bindService` + `Binder.transact()`；DMService 只用于「一键授权」
和个别情况下同步 `Settings.Global.LAUNCHER_MEDIA_TYPE`，不参与任何数据链路。

---

## 目录结构

```
.
├── autostart-unsigned.apk                        # 分享版成品，未签名
├── app-ui.png                                    # 车机实机界面截图
├── README.md
├── 网易云接入车机音乐状态栏-接口说明-可分享版.md
├── 车机自动拉起应用并返回桌面-实现说明-可分享版.md
└── app-clean/                                    # 分享版源码（无 DMService 调用）
    ├── AndroidManifest.xml
    ├── build.sh                                  # 手工构建：aapt2 + ecj + d8 + zipalign
    ├── src/com/car/autostart/                    # 13 个 Java 类，无第三方依赖
    └── res/                                      # 启动图标 + 无障碍配置
```

---

## 从源码构建

`build.sh` 是本机无 Android Studio 环境下的手工构建脚本（Eclipse `ecj` 编译器 + `aapt2` + `d8` + `zipalign`）。
在具备标准 Android SDK / Gradle 的环境里，也可以把 `src/` 直接迁到 Android Studio 工程。

```bash
cd app-clean
# 按本机情况设置 W / BT / AJAR / JAVA（脚本头部注释有说明），然后执行
bash build.sh
# 产物：out/autostart-unsigned.apk（发布包里已复制到压缩包根目录）
```

源码只有一个包 `com.car.autostart`，13 个类，无第三方库，便于在标准工程里复用。

---

## 已知限制

- 桌面 AIDL 属于厂商私有接口，固件 OTA 后事务码可能变化。
- 抢占 callback 会顶掉原厂音乐源（如酷我），让位时必须 `sendNoSong` + 注销干净。
- 部分播放器未实现 `onSetRating`，收藏按钮点击后图标可能不更新（不崩溃）。
- 后台 `startActivity` 在 Android 9+ 有限制，悬浮窗权限 + 无障碍能提高成功率，但不是 100%。
- 桌面「播放模式」按钮只记录点击日志，不会真的切换循环 / 随机：客户端 API 没有 `setRepeatMode` / `setShuffleMode`，网易云车机版也未暴露对应接口。
- 实时歌词依赖播放器发出 `get_lyric_action` 这类私有事件、且桌面歌词 AIDL 接口一致；换播放器 / 固件需重新适配。歌词失效不影响自启与卡片基础功能。
- 分享版不含一键 root 授权，所有权限需手动授予或自行接入厂商通道。

---

## 免责声明与使用边界

**适用范围**
本项目仅用于**自己拥有、或已获得明确授权的设备**上的技术研究与学习。
不得用于他人车辆、租赁车辆、公司车辆，或任何你无权处置的设备。

**关于 DMService（厂商私有通道）**
本项目描述的 `com.incall.spm/.DMService`（消息类型 DM01）是车机厂商自身实现的调试 / 服务通道，
其"不校验调用方"属于厂商的实现缺陷，并非本项目发明或提供。
项目仅记录该机制用于**安全研究披露**，不提供、也不鼓励任何形式的规模化绕过工具。
正式版中它只承担「一键开启权限」这一项便利功能；分享版源码不含任何提权代码，
如需自动授权，请自行评估并在自有设备上实现。

**明确禁止的用途**

- 注入或干预底盘、动力、制动、转向等车辆控制相关进程；
- 在未经授权的车辆上使用本工具或相关技术；
- 将其包装成面向公众的"一键 root / 破解"产品进行分发或牟利。

**风险自负**
修改车机系统可能导致质保失效、系统不稳定甚至设备故障。
使用者应自行评估风险并承担全部后果，作者不对任何损失负责。

**隐私**
本项目不含任何设备识别信息、账号、签名私钥或厂商证书。

## 许可

自有代码 MIT；第三方组件（若有）按各自许可证执行。
