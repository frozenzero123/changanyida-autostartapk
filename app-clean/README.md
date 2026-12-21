# 开机自启（com.car.autostart）

给长安逸达（C589 车机 / Android 9 / 竖屏 1440×1920）写的开机自动启动器。
77 KB，无第三方依赖。

---

## 1. 它解决什么

车机原厂不允许第三方音乐 App 自启动，每次上车都要手动点一遍。
这个 App 在开机 / 上车时自动把你选的应用拉起来。

- **每个应用独立配置**：`启用`（参与自启）、`回桌面`（起来后自动退回桌面留在后台）
- 可多选，勾选先后 = 启动顺序
- 若前一个勾了「回桌面」，下一个会等它退回桌面后再启动（不会互相顶掉）
- 两个时间都能调：`开机后等待`、`应用起来后多久回桌面`，各带预设 + 自定义（1~300 秒）
- 「测试」按钮，不用重启车机就能验证

---

## 2. 三条触发路径（都已实测）

| 场景 | 触发方式 | 状态 |
|---|---|---|
| 熄火 10 分钟 → 断电关机 → 再上车 | `BOOT_COMPLETED` 开机广播 | ✅ 已验证 |
| 熄火 3 分钟 → 关屏待机 → 再上车 | 熄屏持续 >3 分钟后亮屏 | ✅ 已验证 |
| 真 suspend 深睡 | 深睡增量 >90 秒 | 用不上（本机熄火只关屏不 suspend），代码保留兜底 |

实测数据（2026-11-28）：

```
关机重启：开机 16.9s App 进程起 → 29.6s 网易云起
关屏待机：uptime 145→306 未重启 → 259s 网易云起（开门+8s）
两次 stopped 都是 false（无障碍保活生效）
```

---

## 3. 架构

### 启动：AlarmManager 闹钟，不是 Service

```
BOOT_COMPLETED / 亮屏检测
      ↓
排 N 个定时闹钟（每个应用一个，按配置错开）→ 进程退出
      ↓ 到点
系统唤醒 StartReceiver → startActivity → 退出
```

不用 Service 的原因：Android 8+ 从开机广播起 Service 必须走前台服务，
而前台服务强制显示通知栏；且开机时内存清理激进，Service 容易被杀。
闹钟由系统托管，零驻留、零通知。

### 保活：无障碍服务

车机熄火后会把第三方应用 `force-stop`（`stopped=true`），一旦被停，
它排的所有闹钟会被清空、开机广播也收不到。

实测对比（同一次熄火）：

```
com.changan.nativehook   stopped=false   ← 跑着 KeepAliveAccessibilityService
mark.via                 stopped=true    ← 没有常驻组件
cn.toside.music.mobile   stopped=true
com.tencent.freemusic    stopped=true
```

所以本应用也声明了一个**空的** `AccessibilityService`（不读屏、不操作界面），
只为了让进程常驻、不被清理。这是 nativehook 同款做法。

---

## 4. 数据结构

`SharedPreferences` 的 `entries`，格式：

```
pkg|enabled|backHome;pkg|enabled|backHome;...
```

- 顺序即启动顺序
- `enabled` 1/0 参与自启
- `backHome` 1/0 该应用起来后是否退回桌面

其它键：`enabled`（总开关）、`delay`（开机等待秒）、`homeDelay`（回桌面延迟秒）、
`showSystem`、`retry`、`wakeStart`、`sleepMark`、`lastScreenOn`、`screenOffSince`、`lastDiag`。

---

## 5. 界面

竖屏单列，每行两个独立开关：

```
┌──────────────────────────────────┐
│ 开机自启                          │
│ 启用开机自启                  ●  │
│ □含系统   □重试   ☑熄火也启动     │
├──────────────────────────────────┤
│ 开机后等待              8 秒  ›  │
│ 应用起来后        8 秒 回桌面 ›  │
├──────────────────────────────────┤
│ 已启用 1 个 / 共 6 个      [测试] │
│ ① 网易云音乐      启用☑ 回桌面☑ │
│   LX Music        启用□ 回桌面□ │
├──────────────────────────────────┤
│ 说明文字（四段，逐项解释）        │
│ [        重启车机        ]        │
│ [回主界面] [安卓设置]             │
│ [无障碍设置] [忽略电池优化]       │
│ 诊断：屏亮 深睡0秒 熄屏0秒 …      │
└──────────────────────────────────┘
```

设计细节：
- 车机 density 与常规设备不同，序号不用固定尺寸徽标，改用 `① ② ③` 前缀
- 必须给 root 加 `statusBarHeight()` 的 paddingTop，否则标题被状态栏压住
- 底部留 90dp，避开车机空调控制栏
- 配色写死不用主题，避免深色主题下白字白底

---

## 6. 代码结构

```
app/
├── AndroidManifest.xml
├── res/xml/accessibility_service_config.xml
├── res/mipmap-*/ic_launcher.png        (make_icon.py 生成)
├── src/com/car/autostart/
│   ├── MainActivity.java      界面：两开关列表、时间设置、快捷按钮、诊断
│   ├── Prefs.java             配置存储（每个应用一条 Entry）
│   ├── Scheduler.java         排闹钟：每个应用独立、回桌面落点、重试
│   ├── BootReceiver.java      开机广播 → 排闹钟 + 启动休眠检测
│   ├── WakeCheckReceiver.java 30 秒轮询：亮屏判据 + 深睡判据
│   ├── StartReceiver.java     闹钟到点 → startActivity / 回桌面
│   └── KeepAliveService.java  空的无障碍服务，纯保活 + 电源菜单
├── make_icon.py
└── build.sh
```

权限：`RECEIVE_BOOT_COMPLETED`、`FOREGROUND_SERVICE`、`WAKE_LOCK`、
`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`、`SYSTEM_ALERT_WINDOW`。

---

## 7. 构建

本机没有 Android Studio / JDK，链路是凑出来的：

| 环节 | 工具 | 位置 |
|---|---|---|
| 资源 + manifest | aapt2 2.19 | `buildtools/bt/android-14/aapt2.exe`（腾讯云镜像 build-tools r34） |
| Java 编译 | ecj 3.33 | `buildtools/ecj.jar`（纯 Java，能跑在 JRE 上） |
| class→dex | d8 | `buildtools/bt/android-14/lib/d8.jar` |
| 对齐/签名 | zipalign / apksigner | build-tools（分享版输出未签名 APK，接收方自行签名） |
| JRE | 任意 JDK / JRE | 按本机环境设置 `JAVA` 变量 |

```bash
python app/make_icon.py    # 只在改图标时
bash app/build.sh          # 产出 app/out/autostart-signed.apk
```

---

## 8. 安装

部分定制车机的 adbd 在 shell/sync 前加了一层校验口令，
这种情况下 `adb push` 会假报成功但文件不存在、`adb install` 也喂不进口令。
若目标设备有此限制，可用 base64 分块经 adb shell 传输后再本地解码安装：

```bash
# 需按目标设备的口令机制自行适配传输脚本
# 通用设备直接用 adb install -r 即可
adb install -r autostart-signed.apk
```

无障碍授权（写一次即可，之后可在界面按钮里自己开）：

```bash
# 注意：这个值被车机重复追加过 233 条，必须先按 : 去重再追加
settings put secure enabled_accessibility_services "<去重后的列表>:com.car.autostart/com.car.autostart.KeepAliveService"
settings put secure accessibility_enabled 0
settings put secure accessibility_enabled 1   # 置 0 再置 1 触发重新加载
```

---

## 9. 已知限制

1. 普通应用没有 `REBOOT` 权限，「重启车机」按钮走无障碍 `GLOBAL_ACTION_POWER_DIALOG` 弹电源菜单，由用户点重启。
2. App 被 `force-stop` 后无法自救（无障碍也绑不上），只能等下次开机。
3. 诊断行显示的是最后一次检测结果，历史触发记录会被覆盖。
4. 车机 OTA 换固件后签名校验规则可能变化，需按目标设备的规则重新签名。
5. 部分车机对特定签名的应用有防卸载保护，可用 `pm disable-user --user 0 <包名>` 冻结。
