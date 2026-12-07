package com.car.autostart;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

/**
 * 闹钟到点 → 直接拉起目标 App。不驻留、不弹界面。
 *
 * v11 增加「启动校验」：
 *   开机时后台 startActivity 有可能被系统拦（Android 9 的后台启动限制），
 *   以前是"发出去就算完成"，失败了没人知道。现在启动后 4 秒查一次无障碍记录的
 *   前台包名，没看到就再拉一次（最多 2 次），并且整个过程都在"回桌面"闹钟之前结束，
 *   不会把刚退回桌面的 App 又顶上来。
 *
 *   注：能否后台启动 Activity 取决于「显示在其他应用上层」权限，重装 App 会重置该权限。
 */
public class StartReceiver extends BroadcastReceiver {

    public static final String ACTION = "com.car.autostart.LAUNCH";
    public static final String EXTRA_PKG = "pkg";
    /** 标记这次是不是「兜底重试」触发。 */
    public static final String EXTRA_RETRY = "retry";
    private static final String TAG = "CarAutoStart";

    /** 启动后多久回来校验（毫秒）。 */
    private static final long VERIFY_DELAY = 4000L;
    /** 最多尝试几次（含第一次）。必须保证全部发生在「回桌面」之前。 */
    private static final int MAX_ATTEMPTS = 2;

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (intent == null || !ACTION.equals(intent.getAction())) {
            return;
        }
        String pkg = intent.getStringExtra(EXTRA_PKG);
        boolean isRetry = intent.getBooleanExtra(EXTRA_RETRY, false);
        if (pkg == null || pkg.length() == 0) {
            return;
        }

        // 兜底重试：先确认目标是不是真的没起来过。
        if (isRetry && !Scheduler.PKG_HOME.equals(pkg)) {
            try {
                Prefs p = new Prefs(ctx);
                long now = android.os.SystemClock.elapsedRealtime();
                long seenAt = p.lastSeenAt();
                if (pkg.equals(p.lastSeenPkg()) && seenAt > 0L
                        && now > seenAt && (now - seenAt) < 120000L) {
                    LogFile.append(ctx, "retry skipped, already launched: " + pkg);
                    return;
                }
            } catch (Throwable ignored) {
            }
        }

        // 「回桌面」动作
        if (Scheduler.PKG_HOME.equals(pkg)) {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                ctx.startActivity(home);
                LogFile.append(ctx, "back to home");
            } catch (Throwable t) {
                LogFile.append(ctx, "home failed: " + t);
            }
            return;
        }

        // 闹钟真的响了：清掉「预期触发时刻」，并标记"本次乘车已启动过"
        try {
            Prefs p = new Prefs(ctx);
            p.setExpectFireAt(0L);
            p.setLastLaunchAt(android.os.SystemClock.elapsedRealtime());
            p.setSessionActive(true);
        } catch (Throwable ignored) {
        }

        launchAndVerify(ctx, pkg, 1);
    }

    /**
     * 启动 + 校验。attempt 从 1 开始。
     * 校验依赖无障碍服务记录的 lastSeenPkg；无障碍没开就不做重试（避免盲目拉起）。
     */
    private void launchAndVerify(final Context ctx, final String pkg, final int attempt) {
        PackageManager pm = ctx.getPackageManager();
        Intent launch = pm.getLaunchIntentForPackage(pkg);
        if (launch == null) {
            LogFile.append(ctx, "no launcher: " + pkg);
            Log.w(TAG, "no launcher: " + pkg);
            return;
        }
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        try {
            ctx.startActivity(launch);
            LogFile.append(ctx, "launch#" + attempt + " " + pkg);
            Log.i(TAG, "started " + pkg + " attempt " + attempt);
        } catch (Throwable t) {
            LogFile.append(ctx, "launch#" + attempt + " FAILED: " + t);
            Log.e(TAG, "start failed " + pkg + ": " + t);
        }

        if (attempt >= MAX_ATTEMPTS) {
            return;
        }
        final Context app = ctx.getApplicationContext();
        new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    Prefs p = new Prefs(app);
                    if (pkg.equals(p.lastSeenPkg())) {
                        LogFile.append(app, "verify ok: " + pkg);
                        return;
                    }
                    if (!accessibilityOn(app)) {
                        LogFile.append(app,
                                "verify: " + pkg + " not seen, accessibility off, skip retry");
                        return;
                    }
                    LogFile.append(app, "verify: " + pkg + " not seen, retry#" + (attempt + 1));
                    launchAndVerify(app, pkg, attempt + 1);
                } catch (Throwable t) {
                    LogFile.append(app, "verify err: " + t);
                }
            }
        }, VERIFY_DELAY);
    }

    private static boolean accessibilityOn(Context ctx) {
        try {
            String s = Settings.Secure.getString(ctx.getContentResolver(),
                    "enabled_accessibility_services");
            return s != null && s.contains("com.car.autostart");
        } catch (Throwable t) {
            return false;
        }
    }
}
