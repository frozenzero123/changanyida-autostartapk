package com.car.autostart;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import android.os.SystemClock;

/**
 * 休眠唤醒 / 亮屏检测。
 *
 * 背景（车主实测）：这台车机熄火后不一定关机，而是待机；再上车时
 * 「解锁 → 开主驾车门 → 车机亮屏」。如果 10 分钟不启动车辆则自动息屏休眠。
 * 这种情况不会发 BOOT_COMPLETED，所以只靠开机广播在"日常用车"里根本不触发。
 *
 * 两条判据，任一成立即视为「重新上车」：
 *   A. 屏幕从「熄」变「亮」，且熄屏已持续 OFF_MIN 以上
 *      （滤掉行驶中仪表自动熄屏又亮这种抖动）
 *   B. 累计深睡时长比上次涨了 SLEEP_THRESHOLD 以上
 *      （elapsedRealtime 含深睡，uptimeMillis 不含，差值就是深睡累计；
 *        如果车机真休眠，唤醒后这个值会跳）
 *
 * 为什么用 AlarmManager 定时轮询而不是监听 SCREEN_ON 广播：
 *   Android 8+ 禁止静态注册 SCREEN_ON 这类隐式广播，收不到。
 *   ELAPSED_REALTIME 闹钟在深睡期间不唤醒 CPU（零耗电），
 *   设备一醒来系统立刻补发，所以轮询周期不影响"醒来后的反应速度"。
 */
public class WakeCheckReceiver extends BroadcastReceiver {

    public static final String ACTION = "com.car.autostart.WAKE_CHECK";

    /**
     * 熄屏持续超过这个时长才算"停过车"。
     *
     * 3 分钟：短时间下车（超个车、取个东西）回来也能自动启动，反应快。
     * 代价是无法区分「下车走了」和「在车里熄屏歇一会儿」——
     *   车机的车门/ACC 状态在 Android 层查不到（无广播、无属性），
     *   只能靠时间猜。所以熄屏 3 分钟以上再点屏幕也会被拉起。
     * 真正长时间停车时车机会断电关机，走开机广播那条路，不受此影响。
     */
    private static final long OFF_MIN = 180000L;      // 3 分钟
    /** 深睡累计增加超过这个值，认为真的休眠过。 */
    private static final long SLEEP_THRESHOLD = 90000L; // 90 秒
    /** 下一次检查间隔。 */
    public static final long CHECK_INTERVAL = 30000L;   // 30 秒

    @Override
    public void onReceive(Context ctx, Intent intent) {
        long now = SystemClock.elapsedRealtime();
        long uptime = SystemClock.uptimeMillis();
        long sleep = Math.max(0L, now - uptime);

        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        boolean screenOn = pm != null && pm.isInteractive();

        Prefs p = new Prefs(ctx);
        boolean lastOn = p.lastScreenOn();
        long sleepLast = p.sleepMark();
        long sleepDelta = sleepLast > 0 ? sleep - sleepLast : 0L;

        // 亮屏兜底：每次「熄屏→亮屏」都让桥接重推一次。
        // 典型场景是远程启动：车机在你上车前就跑完了整个开机流程，
        // 桌面 launcher 可能错过首次推送；你上车亮屏时补一发，卡片立刻就有。
        // 不看熄屏时长（哪怕只灭了几秒），因为这里只做"重推"不做"拉起 App"。
        if (screenOn && !lastOn && p.bridgeEnabled()) {
            try {
                Intent r = new Intent(ctx, BridgeService.class);
                r.setAction("com.car.bridge.REFRESH");
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    ctx.startForegroundService(r);
                } else {
                    ctx.startService(r);
                }
                LogFile.append(ctx, "[bridge] 亮屏刷新");
            } catch (Throwable t) {
                LogFile.append(ctx, "[bridge] 亮屏刷新失败: " + t);
            }
        }

        // 熄屏计时
        long offSince = p.screenOffSince();
        if (!screenOn) {
            if (lastOn || offSince == 0L) {
                offSince = now;          // 刚熄屏，开始计时
            }
            p.setScreenOffSince(offSince);
        } else {
            p.setScreenOffSince(0L);
        }
        p.setLastScreenOn(screenOn);
        p.setSleepMark(sleep);

        boolean ready = p.enabled() && p.wakeStart() && !p.enabledEntries().isEmpty();

        // 本次乘车是否已经启动过。
        // 用户手动退出应用后，不应在同一次乘车里被反复拉起；
        // 只有「下车再上车」的信号（熄屏够久 / 深睡跳变 / 开机）才重置它。
        boolean sessionActive = p.sessionActive();

        // 闹钟丢失检测：排了闹钟但过了 60 秒宽限还没响，说明被系统清掉了，补排一次。
        // 注意：App 若被 force-stop，本检测也跑不起来（进程已死），
        // 所以它只覆盖「进程还活着但闹钟丢了」这种情况。
        long expect = p.expectFireAt();
        if (ready && expect > 0L && now > expect + 60000L) {
            LogFile.append(ctx, "MISSED alarm (expected at " + (expect / 1000)
                    + "s), rescheduling");
            p.setLastDiag("闹钟丢失（预期 " + (expect / 1000) + " 秒时未触发），已重新排程");
            p.setExpectFireAt(0L);
            Scheduler.schedule(ctx, 0);
        }

        // 判据 A：熄屏很久后重新亮屏
        boolean byScreen = screenOn && !lastOn && offSince > 0
                && (now - offSince) >= OFF_MIN;

        // 判据 B：深睡累计跳变
        boolean bySleep = sleepLast > 0 && sleepDelta >= SLEEP_THRESHOLD;

        // 判据成立 = 用户「下车又上车」了，算新的一次乘车，允许再启动
        if (byScreen || bySleep) {
            // 无论最终是否真正触发，都留一条记录，方便排查"重复拉起"到底是谁干的
            String why = byScreen
                    ? ("亮屏(熄屏" + (now - offSince) / 1000 + "s)")
                    : ("深睡Δ" + sleepDelta / 1000 + "s");
            String when = new java.text.SimpleDateFormat("HH:mm:ss",
                    java.util.Locale.US).format(new java.util.Date());
            p.addTrigger(when + " " + why + " session=" + (sessionActive ? 1 : 0));
            sessionActive = false;
            p.setSessionActive(false);
        }

        String diag = String.format(java.util.Locale.US,
                "屏%s 深睡%d秒(Δ%d) 熄屏%d秒 ready=%s",
                screenOn ? "亮" : "灭", sleep / 1000, sleepDelta / 1000,
                screenOn ? 0 : (now - offSince) / 1000, ready);
        if (sessionActive) {
            diag += " 本次已启动";
        }
        p.setLastDiag(diag);

        if (ready && !sessionActive && (byScreen || bySleep)) {
            p.setLastDiag(diag + " → 触发(" + (byScreen ? "亮屏" : "深睡") + ")");
            Scheduler.schedule(ctx, 0);
        } else if (ready && sessionActive && (byScreen || bySleep)) {
            p.setLastDiag(diag + " → 判据成立但本次已启动过，跳过");
        }

        // 音乐桥接自愈：30 秒一次的巡检里发现服务没了就补拉。
        // 覆盖「进程还活着、但前台服务被系统回收」这种情况。
        // 用户关掉桥接开关时不补拉，避免"关了又自己起来"。
        if (!BridgeService.running && p.bridgeEnabled()) {
            KeepAliveService.startBridge(ctx, "wakecheck");
        }

        Scheduler.armWakeCheck(ctx, CHECK_INTERVAL);
    }
}
