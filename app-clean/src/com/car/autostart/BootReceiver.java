package com.car.autostart;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** 开机广播 → 只排闹钟，不启动任何常驻组件。 */
public class BootReceiver extends BroadcastReceiver {

    private static final String TAG = "CarAutoStart";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        Log.i(TAG, "boot broadcast: " + action);
        if (action == null) {
            return;
        }
        // 调试/手动触发：adb shell am broadcast -a com.car.autostart.START
        if ("com.car.autostart.START".equals(action)) {
            LogFile.append(ctx, "START 广播：拉起桥接");
            KeepAliveService.startBridge(ctx, "broadcast");
            return;
        }
        boolean boot = Intent.ACTION_BOOT_COMPLETED.equals(action)
                || "android.intent.action.QUICKBOOT_POWERON".equals(action)
                || "com.htc.intent.action.QUICKBOOT_POWERON".equals(action)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(action);
        if (!boot) {
            return;
        }

        Prefs p = new Prefs(ctx);
        LogFile.append(ctx, "BOOT_COMPLETED received");

        // 开机第一件事：把音乐桥接拉起来（和下面"启动哪些 App"是两码事）。
        // 早于闹钟排程，这样即使自启列表为空、或目标 App 启动被拦，
        // 桌面音乐条照样能显示网易云。
        //
        // 用 RECONNECT 而不是普通启动：车机"假关机/休眠唤醒"会重发 BOOT_COMPLETED，
        // 此时系统没重启、但桌面 App 可能已重启，旧绑定失效（表现为桌面音乐条消失）。
        // 服务在跑 → 重建绑定；服务没跑 → 这就是一次正常启动。
        if (p.bridgeEnabled()) {
            try {
                Intent bi = new Intent(ctx, BridgeService.class);
                bi.setAction("com.car.bridge.RECONNECT");
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    ctx.startForegroundService(bi);
                } else {
                    ctx.startService(bi);
                }
                LogFile.append(ctx, "[bridge] 请求启动/重连(boot)");
            } catch (Throwable t) {
                LogFile.append(ctx, "[bridge] boot 启动失败: " + t);
                KeepAliveService.startBridge(ctx, "boot");
            }
        } else {
            LogFile.append(ctx, "[bridge] 开关已关闭，跳过(boot)");
        }
        // 同步一次现场状态，避免刚开机就被"亮屏"判据误判成重新上车
        p.setLastScreenOn(true);
        p.setScreenOffSince(0L);
        // 开机 = 新的一次乘车，清掉 session 标记（否则上次的"已启动"会挡住这次）
        p.setSessionActive(false);
        p.setSleepMark(android.os.SystemClock.elapsedRealtime()
                - android.os.SystemClock.uptimeMillis());
        // 开机先把休眠检测循环启动起来，之后熄火再上车才认得出来
        Scheduler.armWakeCheck(ctx, WakeCheckReceiver.CHECK_INTERVAL);

        if (!p.enabled()) {
            Log.i(TAG, "disabled, skip");
            return;
        }
        if (p.enabledEntries().isEmpty()) {
            Log.i(TAG, "no app enabled, skip");
            return;
        }
        Scheduler.schedule(ctx, 0);
    }
}
