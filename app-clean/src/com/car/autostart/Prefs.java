package com.car.autostart;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/**
 * 配置存储。
 *
 * v10 关键变化：从「全局一份配置」改成「每个应用一条记录」。
 * 因为需要「音乐启动后回桌面、互联应用启动后不回桌面」这种差别对待，
 * 全局开关表达不了。
 *
 * 存储格式：pkg|enabled|backHome;pkg|enabled|backHome;...
 *   - 顺序即启动顺序
 *   - enabled  1/0 参与开机启动
 *   - backHome 1/0 该应用起来后是否退回桌面
 */
public class Prefs {

    public static class Entry {
        public String pkg;
        public boolean enabled;
        public boolean backHome;

        public Entry(String pkg, boolean enabled, boolean backHome) {
            this.pkg = pkg;
            this.enabled = enabled;
            this.backHome = backHome;
        }
    }

    private static final String NAME = "autostart";
    private static final String K_ENTRIES = "entries";

    private final SharedPreferences sp;

    public Prefs(Context c) {
        sp = c.getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public boolean enabled() {
        return sp.getBoolean("enabled", false);
    }

    public void setEnabled(boolean v) {
        sp.edit().putBoolean("enabled", v).apply();
    }

    public int delay() {
        return sp.getInt("delay", 8);
    }

    public void setDelay(int v) {
        sp.edit().putInt("delay", v).apply();
    }

    /** 应用启动后多久退回桌面（秒）。 */
    public int homeDelay() {
        return sp.getInt("homeDelay", 8);
    }

    public void setHomeDelay(int v) {
        sp.edit().putInt("homeDelay", v).apply();
    }

    public boolean showSystem() {
        return sp.getBoolean("showSystem", false);
    }

    public void setShowSystem(boolean v) {
        sp.edit().putBoolean("showSystem", v).apply();
    }

    /**
     * 音乐桥接总开关（默认开启）。
     * 关掉后桌面音乐条不再同步网易云，但「开机自启 / 保活」照常工作。
     */
    public boolean bridgeEnabled() {
        return sp.getBoolean("bridgeEnabled", true);
    }

    public void setBridgeEnabled(boolean v) {
        sp.edit().putBoolean("bridgeEnabled", v).apply();
    }

    /**
     * 桥接数据源：
     *   "netease" = 网易云音乐（com.netease.cloudmusic.iot）
     *   "kugou"   = 酷狗概念版（com.kugou.android.lite）
     * 两者都对外暴露了 android.media.browse.MediaBrowserService，用同一套协议读。
     */
    public String bridgeSource() {
        return sp.getString("bridgeSource", "netease");
    }

    public void setBridgeSource(String v) {
        sp.edit().putString("bridgeSource", v).apply();
    }

    /**
     * 上一次真正注册过的 mediaType。
     * 用途：桥接进程重启后仍知道"我之前占的是哪个槽"，
     * 让位时才能把那个槽清干净（否则会残留一张旧卡片）。
     */
    public int lastMediaType() {
        return sp.getInt("lastMt", -1);
    }

    public void setLastMediaType(int v) {
        sp.edit().putInt("lastMt", v).apply();
    }

    /**
     * 我们曾经写入过的所有 mediaType（逗号分隔）。
     *
     * 为什么需要：早期版本会跟随 LAUNCHER_MEDIA_TYPE 注册到不同槽（比如蓝牙=3），
     * 数据推进去之后改回固定 0 位，旧槽里的数据就没人清了，桌面会挂着旧歌。
     * 记下写过的所有槽，让位/停止时逐个清干净。
     */
    public String writtenMts() {
        return sp.getString("writtenMts", "");
    }

    public void addWrittenMt(int mt) {
        if (mt < 0) {
            return;
        }
        try {
            java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<String>();
            String cur = writtenMts();
            if (cur != null && cur.length() > 0) {
                String[] parts = cur.split(",");
                for (int i = 0; i < parts.length; i++) {
                    if (parts[i] != null && parts[i].trim().length() > 0) {
                        set.add(parts[i].trim());
                    }
                }
            }
            set.add(String.valueOf(mt));
            StringBuilder sb = new StringBuilder();
            for (String s : set) {
                if (sb.length() > 0) {
                    sb.append(',');
                }
                sb.append(s);
            }
            sp.edit().putString("writtenMts", sb.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    public void clearWrittenMts() {
        sp.edit().putString("writtenMts", "").apply();
    }

    public boolean retry() {
        return sp.getBoolean("retry", true);
    }

    public void setRetry(boolean v) {
        sp.edit().putBoolean("retry", v).apply();
    }

    public boolean wakeStart() {
        return sp.getBoolean("wakeStart", true);
    }

    public void setWakeStart(boolean v) {
        sp.edit().putBoolean("wakeStart", v).apply();
    }

    public long sleepMark() {
        return sp.getLong("sleepMark", 0L);
    }

    public void setSleepMark(long v) {
        sp.edit().putLong("sleepMark", v).apply();
    }

    public boolean lastScreenOn() {
        return sp.getBoolean("lastScreenOn", true);
    }

    public void setLastScreenOn(boolean v) {
        sp.edit().putBoolean("lastScreenOn", v).apply();
    }

    public long screenOffSince() {
        return sp.getLong("screenOffSince", 0L);
    }

    public void setScreenOffSince(long v) {
        sp.edit().putLong("screenOffSince", v).apply();
    }

    public String lastDiag() {
        return sp.getString("lastDiag", "（还没检测过）");
    }

    public void setLastDiag(String v) {
        sp.edit().putString("lastDiag", v).apply();
    }

    /** 第一个闹钟「应该响」的时刻（elapsedRealtime，0=当前没有待触发任务）。 */
    public long expectFireAt() {
        return sp.getLong("expectFireAt", 0L);
    }

    public void setExpectFireAt(long v) {
        sp.edit().putLong("expectFireAt", v).apply();
    }

    /** 最近一次成功启动应用的时刻（elapsedRealtime），仅作日志参考。 */
    public long lastLaunchAt() {
        return sp.getLong("lastLaunchAt", 0L);
    }

    public void setLastLaunchAt(long v) {
        sp.edit().putLong("lastLaunchAt", v).apply();
    }

    /**
     * 本次「乘车」是否已经启动过。
     *
     * 用来防止用户手动退出应用后又把它拉起来。
     * 什么时候重置为 false（= 算新的一次乘车）：
     *   - 开机（BOOT_COMPLETED）
     *   - 检测到「熄屏超过 3 分钟再亮屏」
     *   - 检测到深睡增量超过阈值
     * 这三件事都代表「用户下车又上车了」，而不是同一次操作里的退出。
     */
    public boolean sessionActive() {
        return sp.getBoolean("sessionActive", false);
    }

    public void setSessionActive(boolean v) {
        sp.edit().putBoolean("sessionActive", v).apply();
    }

    /** 最近几次「判据成立」的记录（每行一条，最多保留 6 条），用于排查重复拉起。 */
    public String triggerHistory() {
        return sp.getString("triggerHistory", "");
    }

    /** 最近一次出现在前台的包名（由无障碍的窗口切换事件记录，只记包名、不读内容）。 */
    public String lastSeenPkg() {
        return sp.getString("lastSeenPkg", "");
    }

    public long lastSeenAt() {
        return sp.getLong("lastSeenAt", 0L);
    }

    public void setLastSeen(String pkg, long at) {
        sp.edit().putString("lastSeenPkg", pkg).putLong("lastSeenAt", at).apply();
    }

    public void addTrigger(String line) {
        String h = triggerHistory();
        StringBuilder sb = new StringBuilder();
        int n = 0;
        if (h != null && h.length() > 0) {
            String[] arr = h.split("\n");
            int start = Math.max(0, arr.length - 5);
            for (int i = start; i < arr.length; i++) {
                String s = arr[i] == null ? "" : arr[i].trim();
                if (s.length() > 0) {
                    sb.append(s).append('\n');
                    n++;
                }
            }
        }
        if (n >= 6) {
            // 理论上不会到，保险
            sb = new StringBuilder();
        }
        sb.append(line);
        sp.edit().putString("triggerHistory", sb.toString()).apply();
    }

    // ---------------- 每个应用的记录 ----------------

    public List<Entry> entries() {
        List<Entry> out = new ArrayList<Entry>();
        String s = sp.getString(K_ENTRIES, "");
        if (s == null || s.length() == 0) {
            return out;
        }
        String[] parts = s.split(";");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].trim();
            if (p.length() == 0) {
                continue;
            }
            String[] f = p.split("\\|");
            if (f.length < 3) {
                continue;
            }
            out.add(new Entry(f[0], "1".equals(f[1]), "1".equals(f[2])));
        }
        return out;
    }

    public void saveEntries(List<Entry> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            Entry e = list.get(i);
            if (sb.length() > 0) {
                sb.append(';');
            }
            sb.append(e.pkg).append('|')
              .append(e.enabled ? '1' : '0').append('|')
              .append(e.backHome ? '1' : '0');
        }
        sp.edit().putString(K_ENTRIES, sb.toString()).apply();
    }

    public Entry find(String pkg) {
        List<Entry> all = entries();
        for (int i = 0; i < all.size(); i++) {
            if (pkg.equals(all.get(i).pkg)) {
                return all.get(i);
            }
        }
        return null;
    }

    /** 写入某应用配置；记录不存在则追加到末尾（排到最后启动）。 */
    public void put(String pkg, boolean enabled, boolean backHome) {
        List<Entry> all = entries();
        boolean found = false;
        for (int i = 0; i < all.size(); i++) {
            Entry e = all.get(i);
            if (pkg.equals(e.pkg)) {
                e.enabled = enabled;
                e.backHome = backHome;
                found = true;
                break;
            }
        }
        if (!found) {
            all.add(new Entry(pkg, enabled, backHome));
        }
        // 两个都关掉就不留记录，避免无限增长
        if (!enabled && !backHome) {
            for (int i = all.size() - 1; i >= 0; i--) {
                if (pkg.equals(all.get(i).pkg)) {
                    all.remove(i);
                }
            }
        }
        saveEntries(all);
    }

    /** 只有 enabled 的，按存储顺序（= 启动顺序）。 */
    public List<Entry> enabledEntries() {
        List<Entry> out = new ArrayList<Entry>();
        List<Entry> all = entries();
        for (int i = 0; i < all.size(); i++) {
            if (all.get(i).enabled) {
                out.add(all.get(i));
            }
        }
        return out;
    }

    /** 第几个被启动（1 基），未启用返回 0。 */
    public int orderOf(String pkg) {
        List<Entry> on = enabledEntries();
        for (int i = 0; i < on.size(); i++) {
            if (pkg.equals(on.get(i).pkg)) {
                return i + 1;
            }
        }
        return 0;
    }

    /* ---- 兜底重试：按包完成标记（不用时间窗口判断）---- */

    /** 本次已成功走完（启动+回桌面）的包，逗号分隔。 */
    public String donePkgs() {
        return sp.getString("donePkgs", "");
    }

    public void setDonePkgs(String v) {
        sp.edit().putString("donePkgs", v == null ? "" : v).apply();
    }

    public boolean isDone(String pkg) {
        if (pkg == null || pkg.length() == 0) {
            return false;
        }
        String cur = donePkgs();
        if (cur == null || cur.length() == 0) {
            return false;
        }
        String[] parts = cur.split(",");
        for (int i = 0; i < parts.length; i++) {
            if (pkg.equals(parts[i])) {
                return true;
            }
        }
        return false;
    }

    public void addDonePkg(String pkg) {
        if (pkg == null || pkg.length() == 0 || isDone(pkg)) {
            return;
        }
        String cur = donePkgs();
        String next = (cur == null || cur.length() == 0) ? pkg : cur + "," + pkg;
        sp.edit().putString("donePkgs", next).apply();
    }

    public void clearDonePkgs() {
        sp.edit().putString("donePkgs", "").apply();
    }

    /** 最近一次 launch 校验成功看到的前台包（回桌面时据此标记对应应用）。 */
    public String verifiedPkg() {
        return sp.getString("verifiedPkg", "");
    }

    public void setVerifiedPkg(String v) {
        sp.edit().putString("verifiedPkg", v == null ? "" : v).apply();
    }
}
