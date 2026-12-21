package com.car.autostart;

import android.content.Context;
import android.os.Environment;

import java.io.File;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 极简日志：按天分文件，只保留最近 KEEP_DAYS 天。
 *
 * 为什么这样：
 *   - 车机存储不大，日志无限长会白占空间；
 *   - 按天分开更好定位"今天开机那次"，翻起来也快。
 *
 * 路径：/storage/emulated/0/carautostart-yyyyMMdd.log
 *       （写不进去自动退回 App 外部私有目录 / 内部目录）
 * 每天首次写日志时清理超过 KEEP_DAYS 的旧文件；单日文件超过 MAX 直接重置。
 */
public class LogFile {

    private static final String PREFIX = "carautostart-";
    private static final String LEGACY = "carautostart.log";
    private static final String LEGACY_WAKE = "wake.log";
    private static final int KEEP_DAYS = 3;
    private static final long MAX = 128 * 1024;

    private static File cachedDir = null;
    private static boolean resolved = false;
    private static String lastCleanDay = "";

    private static String day() {
        return new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
    }

    private static synchronized File dir(Context ctx) {
        if (resolved) {
            return cachedDir;
        }
        resolved = true;
        cachedDir = null;
        // 1) 优先外部存储根目录（adb shell 直接 cat，不需要 root）
        try {
            File root = Environment.getExternalStorageDirectory();
            File probe = new File(root, PREFIX + "probe.log");
            FileWriter w = new FileWriter(probe, true);
            w.write("");
            w.close();
            probe.delete();
            cachedDir = root;
            return cachedDir;
        } catch (Throwable ignored) {
        }
        // 2) 外部私有目录
        try {
            File d = ctx.getExternalFilesDir(null);
            if (d != null) {
                cachedDir = d;
                return cachedDir;
            }
        } catch (Throwable ignored) {
        }
        // 3) 内部目录
        try {
            cachedDir = ctx.getFilesDir();
        } catch (Throwable ignored) {
        }
        return cachedDir;
    }

    public static File file(Context ctx) {
        return new File(dir(ctx), PREFIX + day() + ".log");
    }

    public static synchronized void append(Context ctx, String msg) {
        try {
            File d = dir(ctx);
            if (d == null) {
                return;
            }
            String today = day();
            if (!today.equals(lastCleanDay)) {
                lastCleanDay = today;
                cleanupOld(d);
            }
            File f = new File(d, PREFIX + today + ".log");
            if (f.exists() && f.length() > MAX) {
                // 单日写爆就重置这一天，不做滚动，保持简单
                f.delete();
            }
            String ts = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date());
            FileWriter w = new FileWriter(f, true);
            try {
                w.write(ts + "  " + msg + "\n");
            } finally {
                w.close();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 删掉超过 KEEP_DAYS 的日志（含旧版单文件）。 */
    private static void cleanupOld(File dir) {
        try {
            File[] fs = dir.listFiles();
            if (fs == null) {
                return;
            }
            long cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 60L * 60L * 1000L;
            for (int i = 0; i < fs.length; i++) {
                File f = fs[i];
                if (f == null || !f.isFile()) {
                    continue;
                }
                String n = f.getName();
                boolean ours = n.startsWith(PREFIX)
                        || LEGACY.equals(n) || LEGACY_WAKE.equals(n);
                if (ours && f.lastModified() < cutoff) {
                    f.delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static String pathHint(Context ctx) {
        File f = file(ctx);
        return f == null ? "(无)" : f.getAbsolutePath();
    }
}
