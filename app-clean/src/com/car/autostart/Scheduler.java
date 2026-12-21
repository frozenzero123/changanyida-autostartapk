package com.car.autostart;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * 用 AlarmManager 排定时任务，到点由系统广播唤醒 StartReceiver。
 *
 * 为什么不用 Service：
 *   Android 8+ 从 BOOT_COMPLETED 起 Service 必须走 startForegroundService，
 *   前台服务强制显示通知栏；且开机时内存清理激进，Service 容易被杀。
 *   ELAPSED_REALTIME 闹钟由系统托管，深睡期间不唤醒 CPU，醒来补发。
 *
 * v10 的时间线逻辑（每个应用可单独设置是否回桌面）：
 *
 *   若前一个应用设置了 backHome，必须等它回桌面之后再启动下一个，
 *   否则下一个刚起来就被前一个的「回桌面」一起顶掉。
 *
 *   例子：音乐(回桌面) + 互联(不回桌面)
 *     T+0     启动音乐
 *     T+8     回桌面
 *     T+9.5   启动互联          ← 排在回桌面之后
 *   最终：互联在前台，音乐在后台继续播。
 *
 *   若都设了回桌面，最终就是桌面。
 */
public class Scheduler {

    private static final String TAG = "CarAutoStart";
    private static final long GAP_MS = 2500L;          // 普通应用之间的间隔
    private static final long HOME_DELAY_MS = 8000L;   // 应用起来后多久回桌面
    private static final long AFTER_HOME_GAP = 1500L;  // 回桌面到下一个的缓冲
    /** 兜底重试：相对"回桌面之后"再等这么久，避免和回桌面闹钟撞车。 */
    private static final long RETRY_MS = 15000L;       // 兜底重试

    private static final int RETRY_OFFSET = 50000;
    private static final int HOME_CODE_BASE = 80000000;

    /** 伪包名：表示「回桌面」这个动作。 */
    public static final String PKG_HOME = "__home__";

    private static int codeOf(String pkg) {
        return (pkg.hashCode() & 0x7FFFFFFF) % 100000;
    }

    private static void arm(Context ctx, AlarmManager am, String pkg, long at, int code,
                            boolean isRetry) {
        Intent it = new Intent(ctx, StartReceiver.class);
        it.setAction(StartReceiver.ACTION);
        it.putExtra(StartReceiver.EXTRA_PKG, pkg);
        it.putExtra(StartReceiver.EXTRA_RETRY, isRetry);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, code, it,
                PendingIntent.FLAG_UPDATE_CURRENT);
        try {
            am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
        } catch (Throwable t) {
            try {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
                Log.w(TAG, "setExact denied, fallback: " + pkg);
            } catch (Throwable t2) {
                Log.e(TAG, "arm failed " + pkg + ": " + t2);
            }
        }
    }

    public static void schedule(Context ctx, int delaySecOverride) {
        Prefs p = new Prefs(ctx);
        List<Prefs.Entry> entries = p.enabledEntries();
        if (entries.isEmpty()) {
            Log.i(TAG, "nothing enabled");
            return;
        }
        int delay = delaySecOverride > 0 ? delaySecOverride : Math.max(1, p.delay());
        boolean retry = p.retry();
        long homeDelay = Math.max(1, p.homeDelay()) * 1000L;

        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            Log.e(TAG, "no AlarmManager");
            return;
        }

        long cursor = SystemClock.elapsedRealtime() + delay * 1000L;
        long lastStartAt = cursor;

        // 新的一次排程 = 新的一次启动流程，清掉上一轮的完成标记。
        // 兜底按包名查 donePkgs：成功拉起（+回桌面）的包才置位，置位了就不再补拉。
        p.clearDonePkgs();
        p.setVerifiedPkg("");

        // 记下「第一个闹钟应该响的时刻」，供 WakeCheckReceiver 检测闹钟是否被系统清掉
        p.setExpectFireAt(cursor);

        for (int i = 0; i < entries.size(); i++) {
            Prefs.Entry e = entries.get(i);
            lastStartAt = cursor;
            arm(ctx, am, e.pkg, cursor, codeOf(e.pkg), false);
            Log.i(TAG, "scheduled " + e.pkg + " backHome=" + e.backHome);

            if (e.backHome) {
                arm(ctx, am, PKG_HOME, cursor + homeDelay, HOME_CODE_BASE + i, false);
                cursor += homeDelay + AFTER_HOME_GAP;
            } else {
                cursor += GAP_MS;
            }
        }

        // 兜底重试：恢复对所有应用排（包括会回桌面的）。
        // 关键一：时间错开回桌面。原来 retryAt = lastStartAt + 15s，而回桌面也常在
        // homeDelay≈15s 附近，两者撞车；回桌面会把校验记录污染成桌面包名，导致误判
        // "目标没起来"→ 二次拉起。现在兜底相对"回桌面之后"再等 RETRY_MS。
        // 关键二：是否真要补拉由 StartReceiver 按包名查 donePkgs 决定，不看时间窗口。
        if (retry) {
            Prefs.Entry last = entries.get(entries.size() - 1);
            long base = lastStartAt + (last.backHome ? homeDelay + AFTER_HOME_GAP : 0L);
            long retryAt = base + RETRY_MS;
            arm(ctx, am, last.pkg, retryAt, codeOf(last.pkg) + RETRY_OFFSET, true);
            // 不在排程时排"重试后的回桌面"：兜底若被 donePkgs 跳过，这个闹钟就是多余的。
            // 改由 StartReceiver 在兜底真的补拉时动态排一次（见 armHome）。
            Log.i(TAG, "retry armed for " + last.pkg + " at +" + (retryAt - lastStartAt) / 1000 + "s");
        }
    }

    /** 兜底真的补拉时，动态排一次回桌面（避免兜底被跳过时留下多余闹钟）。 */
    public static void armHome(Context ctx, long at) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            return;
        }
        Intent it = new Intent(ctx, StartReceiver.class);
        it.setAction(StartReceiver.ACTION);
        it.putExtra(StartReceiver.EXTRA_PKG, PKG_HOME);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, HOME_CODE_BASE + 900, it,
                PendingIntent.FLAG_UPDATE_CURRENT);
        try {
            am.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
        } catch (Throwable t) {
            try {
                am.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 取消某个包已排的任务（首次 + 重试）。 */
    public static void cancel(Context ctx, String pkg) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            return;
        }
        int[] codes = {codeOf(pkg), codeOf(pkg) + RETRY_OFFSET};
        for (int i = 0; i < codes.length; i++) {
            Intent it = new Intent(ctx, StartReceiver.class);
            it.setAction(StartReceiver.ACTION);
            it.putExtra(StartReceiver.EXTRA_PKG, pkg);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, codes[i], it,
                    PendingIntent.FLAG_UPDATE_CURRENT);
            am.cancel(pi);
            pi.cancel();
        }
    }

    /** 取消所有已排任务（含各应用的「回桌面」）。 */
    public static void cancelAll(Context ctx) {
        Prefs p = new Prefs(ctx);
        List<Prefs.Entry> all = p.entries();
        for (int i = 0; i < all.size(); i++) {
            cancel(ctx, all.get(i).pkg);
        }
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            return;
        }
        // 回桌面的 code 是按序号分配的，把可能的范围都取消一遍
        for (int i = 0; i < 64; i++) {
            Intent it = new Intent(ctx, StartReceiver.class);
            it.setAction(StartReceiver.ACTION);
            it.putExtra(StartReceiver.EXTRA_PKG, PKG_HOME);
            PendingIntent pi = PendingIntent.getBroadcast(ctx, HOME_CODE_BASE + i, it,
                    PendingIntent.FLAG_UPDATE_CURRENT);
            am.cancel(pi);
            pi.cancel();
        }
        Intent it2 = new Intent(ctx, StartReceiver.class);
        it2.setAction(StartReceiver.ACTION);
        it2.putExtra(StartReceiver.EXTRA_PKG, PKG_HOME);
        PendingIntent pi2 = PendingIntent.getBroadcast(ctx,
                HOME_CODE_BASE + 900, it2, PendingIntent.FLAG_UPDATE_CURRENT);
        am.cancel(pi2);
        pi2.cancel();
    }

    /** 排下一次休眠检测（一次性，收到后由 WakeCheckReceiver 自己续）。 */
    public static void armWakeCheck(Context ctx, long delayMs) {
        AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            return;
        }
        Intent i = new Intent(ctx, WakeCheckReceiver.class);
        i.setAction(WakeCheckReceiver.ACTION);
        PendingIntent pi = PendingIntent.getBroadcast(ctx, 90001, i,
                PendingIntent.FLAG_UPDATE_CURRENT);
        try {
            am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + delayMs, pi);
        } catch (Throwable t) {
            Log.e(TAG, "armWakeCheck failed: " + t);
        }
    }
}
