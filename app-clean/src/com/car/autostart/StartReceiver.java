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

        // 兜底重试：按包名查「本次这个包是否成功走完」，不看时间窗口。
        //   donePkgs 含这个包 → 它已经成功拉起（+回桌面），兜底跳过（"不二拉"开关）；
        //   不含          → 它可能没起来，兜底真正补拉。
        // 多应用各自独立：第一个应用完成只标记它自己，不会挡住最后一个应用的兜底。
        if (isRetry && !Scheduler.PKG_HOME.equals(pkg)) {
            try {
                Prefs p = new Prefs(ctx);
                if (p.isDone(pkg)) {
                    LogFile.append(ctx, "retry skipped(done): " + pkg);
                    return;
                }
                // 真要补拉：清掉上一轮的校验记录，让这次重新走 verify → 标记流程
                p.setVerifiedPkg("");
                Prefs.Entry entry = p.find(pkg);
                if (entry != null && entry.backHome) {
                    long homeAt = android.os.SystemClock.elapsedRealtime()
                            + Math.max(1, p.homeDelay()) * 1000L;
                    Scheduler.armHome(ctx, homeAt);
                }
                LogFile.append(ctx, "retry FIRE(not done): " + pkg);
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
            // 这次回桌面对应哪个包？看 verifiedPkg——它在每个应用 launch 前被清空，
            // 校验成功时写入自己的包名，所以这里读到的就是"刚起来这个应用"。
            // 只标记它自己，不碰其它应用的完成状态。
            try {
                Prefs p = new Prefs(ctx);
                String verified = p.verifiedPkg();
                if (verified != null && verified.length() > 0) {
                    p.addDonePkg(verified);
                    LogFile.append(ctx, "done + " + verified + " (回桌面)");
                } else {
                    LogFile.append(ctx, "回桌面：无成功校验记录，该应用兜底保留");
                }
            } catch (Throwable ignored) {
            }
            return;
        }

        // 闹钟真的响了：清掉「预期触发时刻」，并标记"本次乘车已启动过"
        try {
            Prefs p = new Prefs(ctx);
            p.setExpectFireAt(0L);
            p.setLastLaunchAt(android.os.SystemClock.elapsedRealtime());
            p.setSessionActive(true);
            // 每个应用 launch 前清掉上一个应用的校验记录，
            // 这样紧跟它的回桌面动作只会标记"刚起来这个包"。
            p.setVerifiedPkg("");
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
                        // 记录"这次真的看到目标在前台"，回桌面时据此标记这个包完成。
                        // 不能拿 lastSeenPkg 直接判断：回桌面会把它污染成桌面包名。
                        p.setVerifiedPkg(pkg);
                        // 没有回桌面动作的应用：校验成功即代表流程走完，直接标记，
                        // 否则兜底会把它当成"没起来"再拉一次。
                        Prefs.Entry entry = p.find(pkg);
                        if (entry == null || !entry.backHome) {
                            p.addDonePkg(pkg);
                            LogFile.append(app, "done + " + pkg + " (no-home verify ok)");
                        }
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
