package com.car.autostart;

import android.accessibilityservice.AccessibilityService;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

/**
 * 纯保活用无障碍服务。
 *
 * 为什么需要它：
 *   车机熄火后会把第三方应用 force-stop（stopped=true）。一旦被停，
 *   该应用排的所有 AlarmManager 闹钟会被清空、开机广播也收不到，
 *   自启就彻底失效了。
 *
 * 实测对比（同一台车，同一次熄火）：
 *     com.changan.nativehook  stopped=false   ← 跑着无障碍服务
 *     mark.via                stopped=true    ← 没有常驻组件
 *     cn.toside.music.mobile  stopped=true
 *     com.tencent.freemusic   stopped=true
 *
 * 本服务**不读取屏幕内容**（config 里 canRetrieveWindowContent=false），
 * onAccessibilityEvent 是空的，只为了让进程常驻、不被系统清理。
 *
 * 另外提供一个「弹系统电源菜单」的入口，给界面上的「重启车机」按钮用
 * （普通应用没有 REBOOT 权限）。
 */
public class KeepAliveService extends AccessibilityService {

    private static final String TAG = "CarAutoStart";

    /** 供界面按钮调用，未连接时为 null。 */
    public static volatile KeepAliveService instance;

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 不读屏、不读任何界面内容，只记录"哪个包名切到了前台"。
        // 用途：重试闹钟到点时，先判断目标应用是不是已经起来过，
        //       起来过就不再重复启动（避免"成功也重试"造成反复拉起）。
        if (event == null) {
            return;
        }
        CharSequence pkg = null;
        try {
            pkg = event.getPackageName();
        } catch (Throwable ignored) {
        }
        if (pkg == null || pkg.length() == 0) {
            return;
        }
        try {
            new Prefs(this).setLastSeen(pkg.toString(),
                    android.os.SystemClock.elapsedRealtime());
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "keep-alive accessibility service connected");
        try {
            Scheduler.armWakeCheck(this, WakeCheckReceiver.CHECK_INTERVAL);
        } catch (Throwable t) {
            Log.e(TAG, "armWakeCheck failed: " + t);
        }
        // 无障碍连上 = 本进程已经常驻，顺手把音乐桥接也拉起来。
        // 这是桥接的第三条启动路径（前两条：BOOT_COMPLETED、用户打开 App）。
        startBridge("accessibility");
    }

    /**
     * 启动音乐桥接服务。
     *
     * 注意：**不要**用 `BridgeService.running` 做提前返回。
     * 开关「关→立刻开」时 stopService 是异步销毁，running 还是 true，
     * 提前返回会导致"开关是开的、服务却没了"。这里直接发一次启动请求，
     * 服务已在跑时只是多一次 onStartCommand，不会重建，安全。
     */
    public static void startBridge(android.content.Context ctx, String why) {
        try {
            if (!new Prefs(ctx).bridgeEnabled()) {
                LogFile.append(ctx, "[bridge] 开关已关闭，跳过(" + why + ")");
                return;
            }
            android.content.Intent i = new android.content.Intent(ctx, BridgeService.class);
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
            LogFile.append(ctx, "[bridge] 请求启动(" + why + ")");
        } catch (Throwable t) {
            LogFile.append(ctx, "[bridge] 拉起失败(" + why + "): " + t);
        }
    }

    private void startBridge(String why) {
        startBridge(this, why);
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override
    public boolean onUnbind(android.content.Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    /** 弹出系统电源菜单（重启 / 关机都在里面）。 */
    public static boolean showPowerDialog() {
        KeepAliveService s = instance;
        if (s == null) {
            return false;
        }
        try {
            return s.performGlobalAction(GLOBAL_ACTION_POWER_DIALOG);
        } catch (Throwable t) {
            Log.e(TAG, "power dialog failed: " + t);
            return false;
        }
    }
}
