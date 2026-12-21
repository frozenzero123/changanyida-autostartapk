package com.car.autostart;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends Activity {

    private static final int BG = 0xFFF6F7F9;
    private static final int CARD = 0xFFFFFFFF;
    private static final int FG = 0xFF1A1A1A;
    private static final int SUB = 0xFF8A9099;
    private static final int ACCENT = 0xFF0B6BCB;
    private static final int LINE = 0xFFE9ECF0;

    private Prefs prefs;
    private TextView countText;
    private TextView delayValueView;
    private TextView homeDelayView;
    private LinearLayout listBox;
    private TextView diagView;
    private TextView accStatusView;
    private TextView ovStatusView;
    private TextView bridgeStatus;
    private Switch bridgeSwitch;
    private Button restartBtn;
    private Button stopBtn;
    private TextView sourceView;
    /** 程序同步开关状态时置 true，避免 setChecked 触发启动/停止的副作用 */
    private boolean syncingSwitch = false;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private final List<String> rowPkgs = new ArrayList<String>();
    private final List<String> rowLabels = new ArrayList<String>();
    private final List<TextView> rowNames = new ArrayList<TextView>();
    private final List<CheckBox> rowEnable = new ArrayList<CheckBox>();
    private final List<CheckBox> rowHome = new ArrayList<CheckBox>();

    /** 刷新期间屏蔽监听，避免 setChecked 反过来触发写入造成递归。 */
    private boolean refreshing = false;

    // 一键权限修复：待处理的权限项队列
    private static final int RQ_OVERLAY = 1;
    private static final int RQ_STORAGE = 2;
    private static final int RQ_BATTERY = 3;
    private static final int RQ_ACCESS = 4;
    private static final int RQ_NOTIF = 5;
    private final java.util.List<Integer> fixQueue = new java.util.ArrayList<Integer>();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = new Prefs(this);
        setContentView(buildUi());
        loadApps();
        Scheduler.armWakeCheck(this, WakeCheckReceiver.CHECK_INTERVAL);
        askStoragePermission();
        // 打开 App 时确保桥接在跑（幂等）
        KeepAliveService.startBridge(this, "activity");
    }

    /** 申请外部存储写权限，让日志落到 /sdcard/carautostart.log（不需要 root 就能看） */
    private void askStoragePermission() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 23
                    && checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                        new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 101);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (diagView != null) {
            long sleep = Math.max(0L, android.os.SystemClock.elapsedRealtime()
                    - android.os.SystemClock.uptimeMillis());
            String hist = prefs.triggerHistory();
            String txt = "诊断：" + prefs.lastDiag()
                    + "　当前深睡 " + (sleep / 1000) + " 秒";
            if (hist != null && hist.trim().length() > 0) {
                txt += "\n最近触发记录：\n" + hist.trim();
            }
            diagView.setText(txt);
        }
        refreshAccStatus();
        refreshBridgeStatus();
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    private int statusBarHeight() {
        int id = getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (id > 0) {
            return getResources().getDimensionPixelSize(id);
        }
        return dp(24);
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) {
            t.setTypeface(null, android.graphics.Typeface.BOLD);
        }
        return t;
    }

    // ---------- 权限卡辅助 ----------
    private LinearLayout permRow() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setPadding(0, dp(4), 0, 0);
        return r;
    }

    private View permGap() {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(8), 1));
        return v;
    }

    private Button permBtn(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(11);
        b.setLayoutParams(new LinearLayout.LayoutParams(0, dp(34), 1f));
        b.setOnClickListener(l);
        return b;
    }

    // ---------- 一键权限修复 ----------

    /**
    /**
     * 一键权限修复（通用版）：只检测缺哪几项，然后逐项跳到对应设置页。
     * 不做任何需要系统/root 的自动授予 —— 本版本是给通用设备用的，不依赖厂商后门。
     */
    private void startFixAll() {
        buildGuideQueue();
        if (fixQueue.isEmpty()) {
            Toast.makeText(this, "所有权限都已就绪 ✓", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, "共 " + fixQueue.size() + " 项待开启，按提示逐项允许即可",
                Toast.LENGTH_LONG).show();
        nextFix();
    }

    private boolean allReady() {
        return canOverlay() && hasStoragePerm() && hasNotifAccess()
                && isAccessibilityOn() && ignoringBattery();
    }

    private void buildGuideQueue() {
        fixQueue.clear();
        if (!canOverlay()) {
            fixQueue.add(RQ_OVERLAY);
        }
        if (!hasStoragePerm()) {
            fixQueue.add(RQ_STORAGE);
        }
        if (!ignoringBattery()) {
            fixQueue.add(RQ_BATTERY);
        }
        if (!isAccessibilityOn()) {
            fixQueue.add(RQ_ACCESS);
        }
        if (!hasNotifAccess()) {
            fixQueue.add(RQ_NOTIF);
        }
    }

    private void nextFix() {
        if (fixQueue.isEmpty()) {
            Toast.makeText(this, "权限修复流程结束", Toast.LENGTH_SHORT).show();
            refreshAccStatus();
            refreshBridgeStatus();
            return;
        }
        int req = fixQueue.remove(0);
        try {
            switch (req) {
                case RQ_OVERLAY:
                    startActivityForResult(new Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:" + getPackageName())), req);
                    break;
                case RQ_STORAGE:
                    requestPermissions(new String[]{
                            android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                            android.Manifest.permission.READ_EXTERNAL_STORAGE}, req);
                    break;
                case RQ_BATTERY:
                    startActivityForResult(new Intent(
                            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            android.net.Uri.parse("package:" + getPackageName())), req);
                    break;
                case RQ_ACCESS:
                    startActivityForResult(new Intent(
                            android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS), req);
                    break;
                case RQ_NOTIF:
                    startActivityForResult(new Intent(
                            "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"), req);
                    break;
                default:
                    break;
            }
        } catch (Throwable t) {
            LogFile.append(this, "fix step " + req + " 打不开，跳过: " + t);
            ui.postDelayed(new Runnable() {
                @Override public void run() { nextFix(); }
            }, 300);
        }
    }

    private boolean canOverlay() {
        try {
            return android.os.Build.VERSION.SDK_INT < 23
                    || android.provider.Settings.canDrawOverlays(this);
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean hasStoragePerm() {
        try {
            return android.os.Build.VERSION.SDK_INT < 23
                    || checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean ignoringBattery() {
        try {
            if (android.os.Build.VERSION.SDK_INT < 23) {
                return true;
            }
            android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean hasNotifAccess() {
        try {
            String s = android.provider.Settings.Secure.getString(
                    getContentResolver(), "enabled_notification_listeners");
            return s != null && s.contains(getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        // 从设置页回来 → 接着处理下一项
        ui.postDelayed(new Runnable() {
            @Override public void run() { nextFix(); }
        }, 600);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        ui.postDelayed(new Runnable() {
            @Override public void run() { nextFix(); }
        }, 400);
    }

    /** 悬浮窗 = Android 9 后台启动 Activity 的通行证，也是自启能不能拉起 App 的关键 */
    private void openOverlaySettings() {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            try {
                startActivity(new Intent(
                        android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
            } catch (Throwable t2) {
                Toast.makeText(this, "打不开悬浮窗设置", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void openBatterySettings() {
        try {
            Intent i = new Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Throwable t) {
            try {
                startActivity(new Intent(android.provider.Settings
                        .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Throwable t2) {
                Toast.makeText(this, "打不开电池优化设置", Toast.LENGTH_SHORT).show();
            }
        }
    }

    /** 通知设置：桥接的前台服务会常驻一条通知，可以在这里静音/关掉 */
    private void openNotificationSettings() {
        try {
            Intent i = new Intent("android.settings.APP_NOTIFICATION_SETTINGS");
            i.putExtra("android.provider.extra.APP_PACKAGE", getPackageName());
            i.putExtra("app_package", getPackageName());
            i.putExtra("app_uid", getApplicationInfo().uid);
            startActivity(i);
        } catch (Throwable t) {
            try {
                Intent i = new Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                i.setData(android.net.Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Throwable t2) {
                Toast.makeText(this, "打不开通知设置", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private View divider() {
        View v = new View(this);
        v.setBackgroundColor(LINE);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(0.7f))));
        return v;
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), statusBarHeight() + dp(6), dp(14), dp(90));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        root.addView(text("开机自启", 20, FG, true));
        TextView subText = text("每个应用两个开关：启用（开机打开它）、回桌面（它起来后退回桌面留在后台）",
                11, SUB, false);
        subText.setPadding(0, dp(2), 0, dp(8));
        root.addView(subText);

        // ---------- 设置卡 ----------
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(CARD);
        card.setPadding(dp(12), dp(2), dp(12), dp(2));
        root.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout r1 = new LinearLayout(this);
        r1.setOrientation(LinearLayout.HORIZONTAL);
        r1.setGravity(Gravity.CENTER_VERTICAL);
        r1.setPadding(0, dp(10), 0, dp(10));
        card.addView(r1);

        TextView tv1 = text("启用开机自启", 14, FG, false);
        tv1.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        r1.addView(tv1);

        Switch sw = new Switch(this);
        sw.setChecked(prefs.enabled());
        sw.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean v) {
                prefs.setEnabled(v);
                if (!v) {
                    Scheduler.cancelAll(MainActivity.this);
                }
            }
        });
        r1.addView(sw);

        card.addView(divider());

        LinearLayout r2 = new LinearLayout(this);
        r2.setOrientation(LinearLayout.HORIZONTAL);
        r2.setGravity(Gravity.CENTER_VERTICAL);
        r2.setPadding(0, dp(1), 0, dp(1));
        card.addView(r2);

        CheckBox showSys = new CheckBox(this);
        showSys.setText("含系统");
        showSys.setTextSize(11);
        showSys.setTextColor(SUB);
        showSys.setChecked(prefs.showSystem());
        showSys.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        showSys.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean v) {
                prefs.setShowSystem(v);
                loadApps();
            }
        });
        r2.addView(showSys);

        CheckBox retryCb = new CheckBox(this);
        retryCb.setText("重试");
        retryCb.setTextSize(11);
        retryCb.setTextColor(SUB);
        retryCb.setChecked(prefs.retry());
        retryCb.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        retryCb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean v) {
                prefs.setRetry(v);
            }
        });
        r2.addView(retryCb);

        CheckBox wakeCb = new CheckBox(this);
        wakeCb.setText("熄火也启动");
        wakeCb.setTextSize(11);
        wakeCb.setTextColor(SUB);
        wakeCb.setChecked(prefs.wakeStart());
        wakeCb.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f));
        wakeCb.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean v) {
                prefs.setWakeStart(v);
            }
        });
        r2.addView(wakeCb);

        // ---------- 时间设置（单独一张卡）----------
        LinearLayout timeCard = new LinearLayout(this);
        timeCard.setOrientation(LinearLayout.VERTICAL);
        timeCard.setBackgroundColor(CARD);
        timeCard.setPadding(dp(12), dp(2), dp(12), dp(2));
        LinearLayout.LayoutParams tclp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tclp.topMargin = dp(10);
        root.addView(timeCard, tclp);

        // 时间1：开机后等待多久再启动
        LinearLayout t1 = new LinearLayout(this);
        t1.setOrientation(LinearLayout.HORIZONTAL);
        t1.setGravity(Gravity.CENTER_VERTICAL);
        t1.setPadding(0, dp(12), 0, dp(12));
        t1.setClickable(true);
        t1.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showDelayPicker();
            }
        });
        timeCard.addView(t1);

        TextView t1Label = text("开机后等待", 14, FG, false);
        t1Label.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        t1.addView(t1Label);
        delayValueView = text(prefs.delay() + " 秒", 14, ACCENT, false);
        t1.addView(delayValueView);
        t1.addView(text(" ›", 16, SUB, false));

        timeCard.addView(divider());

        // 时间2：应用起来后多久退回桌面
        LinearLayout t2 = new LinearLayout(this);
        t2.setOrientation(LinearLayout.HORIZONTAL);
        t2.setGravity(Gravity.CENTER_VERTICAL);
        t2.setPadding(0, dp(12), 0, dp(12));
        t2.setClickable(true);
        t2.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showHomeDelayPicker();
            }
        });
        timeCard.addView(t2);

        TextView t2Label = text("应用起来后", 14, FG, false);
        t2Label.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        t2.addView(t2Label);
        homeDelayView = text(prefs.homeDelay() + " 秒", 14, ACCENT, false);
        t2.addView(homeDelayView);
        t2.addView(text(" 回桌面 ›", 14, SUB, false));

        // ---------- 操作行 ----------
        LinearLayout action = new LinearLayout(this);
        action.setOrientation(LinearLayout.HORIZONTAL);
        action.setGravity(Gravity.CENTER_VERTICAL);
        action.setPadding(dp(2), dp(8), 0, dp(4));
        root.addView(action);

        countText = text("", 11.5f, SUB, false);
        countText.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        action.addView(countText);

        Button test = new Button(this);
        test.setText("测试");
        test.setAllCaps(false);
        test.setTextSize(11);
        test.setPadding(dp(10), 0, dp(10), 0);
        test.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)));
        test.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (prefs.enabledEntries().isEmpty()) {
                    Toast.makeText(MainActivity.this, "先勾选至少一个应用", Toast.LENGTH_SHORT).show();
                    return;
                }
                Scheduler.cancelAll(MainActivity.this);
                Scheduler.schedule(MainActivity.this, 3);
                Toast.makeText(MainActivity.this, "3 秒后开始", Toast.LENGTH_SHORT).show();
            }
        });
        action.addView(test);

        // ---------- 列表 ----------
        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listBox.setBackgroundColor(CARD);
        root.addView(listBox, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView tip = text(
                "【怎么用】\n"
                + "① 勾「启用」→ 开机后自动打开它\n"
                + "② 想让它别挡屏幕就再勾「回桌面」→ 起来后按上面设定的秒数退回桌面，App 留在后台（音乐不断）\n"
                + "③ 启动顺序 = 勾选先后。前一个勾了回桌面，下一个会等它退回桌面后再起\n"
                + "④ 只勾「回桌面」会自动勾上「启用」，因为单独回桌面没有意义\n"
                + "\n【上面的开关】\n"
                + "· 启用开机自启 = 总开关，关掉就什么都不做\n"
                + "· 等待 N 秒 = 开机后等多久再启动（车机开机慢就调大，预设里选或自定义）\n"
                + "· 应用起来后 N 秒 = 该应用启动后过多久自动退回桌面（音乐加载慢就调大）\n"
                + "· 含系统 = 列表里显示车机自带应用，一般不用开\n"
                + "· 重试 = 开机 15 秒后再补启动一次，防止第一次被系统丢掉\n"
                + "· 熄火也启动 = 车机熄火是休眠不是关机，必须开着，否则只有重启才生效\n"
                + "\n【保活】\n"
                + "· 无障碍设置 = 打开系统无障碍页面，本应用需要开着「开机自启保活」才不会被车机清理掉\n"
                + "· 忽略电池优化 = 建议打开，车机熄火清理时更倾向保留本应用\n"
                + "\n【底部按钮】\n"
                + "· 重启车机 = 弹出系统电源菜单（普通应用没有直接重启权限）\n"
                + "· 回主界面 / 安卓设置 = 快速跳转",
                9.5f, SUB, false);
        tip.setPadding(dp(2), dp(10), dp(2), 0);
        root.addView(tip);

        // ---------- 快捷操作按钮 ----------
        Button rebootBtn = new Button(this);
        rebootBtn.setText("重启车机");
        rebootBtn.setAllCaps(false);
        rebootBtn.setTextSize(15);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        rlp.topMargin = dp(14);
        rebootBtn.setLayoutParams(rlp);
        rebootBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                // 普通应用没有 REBOOT 权限，走无障碍弹系统电源菜单（里面有重启/关机）
                if (KeepAliveService.showPowerDialog()) {
                    Toast.makeText(MainActivity.this, "已弹出电源菜单，选重启即可",
                            Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(MainActivity.this,
                            "需要先在无障碍里开启「开机自启保活」", Toast.LENGTH_LONG).show();
                    try {
                        startActivity(new Intent(
                                android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    } catch (Throwable t) {
                    }
                }
            }
        });
        root.addView(rebootBtn);

        LinearLayout navRow = new LinearLayout(this);
        navRow.setOrientation(LinearLayout.HORIZONTAL);
        navRow.setPadding(0, dp(8), 0, 0);
        root.addView(navRow);

        Button homeBtn = new Button(this);
        homeBtn.setText("回主界面");
        homeBtn.setAllCaps(false);
        homeBtn.setTextSize(12);
        homeBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(38), 1f));
        homeBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Intent i = new Intent(Intent.ACTION_MAIN);
                    i.addCategory(Intent.CATEGORY_HOME);
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    startActivity(i);
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "回不到主界面", Toast.LENGTH_SHORT).show();
                }
            }
        });
        navRow.addView(homeBtn);

        View g3 = new View(this);
        g3.setLayoutParams(new LinearLayout.LayoutParams(dp(8), 1));
        navRow.addView(g3);

        Button sysBtn = new Button(this);
        sysBtn.setText("安卓设置");
        sysBtn.setAllCaps(false);
        sysBtn.setTextSize(12);
        sysBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(38), 1f));
        sysBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(android.provider.Settings.ACTION_SETTINGS));
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "打不开系统设置", Toast.LENGTH_SHORT).show();
                }
            }
        });
        navRow.addView(sysBtn);

        // ---------- 权限与设置卡 ----------
        LinearLayout pcard = new LinearLayout(this);
        pcard.setOrientation(LinearLayout.VERTICAL);
        pcard.setBackgroundColor(CARD);
        pcard.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(10);
        root.addView(pcard, plp);

        pcard.addView(text("权限与设置", 13, FG, true));
        TextView psub = text("「悬浮窗」是开机拉起 App 的通行证，重装后会被重置；"
                + "「无障碍」是保活，熄火不被清理", 10, SUB, false);
        psub.setPadding(0, dp(2), 0, dp(6));
        pcard.addView(psub);

        // 一键修复：自动检测缺哪项，然后按顺序把你带到对应设置页
        LinearLayout pr0 = permRow();
        pr0.addView(permBtn("一键权限修复（缺什么补什么）", new View.OnClickListener() {
            @Override public void onClick(View v) { startFixAll(); }
        }));
        pcard.addView(pr0);

        LinearLayout pr1 = permRow();
        pr1.addView(permBtn("悬浮窗权限", new View.OnClickListener() {
            @Override public void onClick(View v) { openOverlaySettings(); }
        }));
        pr1.addView(permGap());
        pr1.addView(permBtn("忽略电池优化", new View.OnClickListener() {
            @Override public void onClick(View v) { openBatterySettings(); }
        }));
        pcard.addView(pr1);

        LinearLayout pr2 = permRow();
        pr2.addView(permBtn("无障碍服务", new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent(
                            android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "打不开无障碍设置", Toast.LENGTH_SHORT).show();
                }
            }
        }));
        pr2.addView(permGap());
        pr2.addView(permBtn("通知设置", new View.OnClickListener() {
            @Override public void onClick(View v) { openNotificationSettings(); }
        }));
        pcard.addView(pr2);

        LinearLayout pr3 = permRow();
        pr3.addView(permBtn("通知使用权", new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    startActivity(new Intent(
                            "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"));
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "打不开通知使用权设置",
                            Toast.LENGTH_SHORT).show();
                }
            }
        }));
        pr3.addView(permGap());
        pr3.addView(permBtn("应用详情", new View.OnClickListener() {
            @Override public void onClick(View v) {
                try {
                    Intent i = new Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                    i.setData(android.net.Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "打不开应用详情", Toast.LENGTH_SHORT).show();
                }
            }
        }));
        pcard.addView(pr3);

        diagView = text("诊断：—", 10, 0xFFB0B6BD, false);
        diagView.setPadding(dp(2), dp(8), dp(2), 0);
        root.addView(diagView);

        // 保活状态自检：无障碍被关掉时这里会变红并可直接点开设置
        accStatusView = text("保活服务：检查中…", 11, SUB, false);
        accStatusView.setPadding(dp(2), dp(6), dp(2), 0);
        accStatusView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    startActivity(new Intent(
                            android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (Throwable t) {
                }
            }
        });
        root.addView(accStatusView);

        // 后台启动权限自检：Android 9 上没这个权限，开机时 startActivity 会被系统拦，
        // 表现为"自启没反应"。重装 App 会把该权限重置，所以必须在这里可见。
        ovStatusView = text("后台启动权限：检查中…", 11, SUB, false);
        ovStatusView.setPadding(dp(2), dp(4), dp(2), 0);
        ovStatusView.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                try {
                    Intent i = new Intent(
                            android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                } catch (Throwable t) {
                    try {
                        startActivity(new Intent(
                                android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION));
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
        root.addView(ovStatusView);

        // ---------- 音乐桥接卡（原 com.car.bridge 已合并进来）----------
        LinearLayout bcard = new LinearLayout(this);
        bcard.setOrientation(LinearLayout.VERTICAL);
        bcard.setBackgroundColor(CARD);
        bcard.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(10);
        root.addView(bcard, blp);

        LinearLayout bhead = new LinearLayout(this);
        bhead.setOrientation(LinearLayout.HORIZONTAL);
        bhead.setGravity(Gravity.CENTER_VERTICAL);
        bcard.addView(bhead);

        TextView btitle = text("音乐桥接 · 网易云 → 桌面音乐条", 13, FG, true);
        btitle.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bhead.addView(btitle);

        bridgeSwitch = new Switch(this);
        bridgeSwitch.setChecked(prefs.bridgeEnabled());
        bridgeSwitch.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton bv, boolean checked) {
                if (syncingSwitch) {
                    updateBridgeButtons();
                    return;
                }
                prefs.setBridgeEnabled(checked);
                updateBridgeButtons();
                if (checked) {
                    KeepAliveService.startBridge(MainActivity.this, "switch-on");
                } else {
                    // 关闭：通知服务先把桌面清回"暂无播放音频"再退出，
                    // 这样关掉之后桌面不会一直挂着最后一条歌。
                    try {
                        if (BridgeService.running) {
                            Intent i = new Intent(MainActivity.this, BridgeService.class);
                            i.setAction("com.car.bridge.STOP");
                            startService(i);
                        } else {
                            stopService(new Intent(MainActivity.this, BridgeService.class));
                        }
                    } catch (Throwable t) {
                        try {
                            stopService(new Intent(MainActivity.this, BridgeService.class));
                        } catch (Throwable ignored) {
                        }
                    }
                }
                ui.postDelayed(new Runnable() {
                    @Override public void run() { refreshBridgeStatus(); }
                }, 800);
            }
        });
        bhead.addView(bridgeSwitch);

        bridgeStatus = text("桥接：检查中…", 10, SUB, false);
        bridgeStatus.setPadding(0, dp(4), 0, 0);
        bcard.addView(bridgeStatus);

        // 音源：当前固定网易云（其他 App 待「通知使用权」通用方案）
        sourceView = text("音源：网易云音乐", 10, SUB, false);
        sourceView.setPadding(0, dp(6), 0, 0);
        bcard.addView(sourceView);

        // 子操作：开关打开时可用，关掉时置灰
        LinearLayout brow2 = permRow();
        restartBtn = permBtn("重启桥接", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (bridgeSwitch == null || !bridgeSwitch.isChecked()) {
                    return;
                }
                try {
                    // 发 FORCE 让服务强制重新接管，不走 stopService 重建（会把注册状态清掉）
                    Intent fi = new Intent(MainActivity.this, BridgeService.class);
                    fi.setAction("com.car.bridge.FORCE");
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        startForegroundService(fi);
                    } else {
                        startService(fi);
                    }
                    ui.postDelayed(new Runnable() {
                        @Override public void run() { refreshBridgeStatus(); }
                    }, 2500L);
                    Toast.makeText(MainActivity.this, "正在重新接管", Toast.LENGTH_SHORT).show();
                } catch (Throwable t) {
                    Toast.makeText(MainActivity.this, "重启失败: " + t, Toast.LENGTH_SHORT).show();
                }
            }
        });
        brow2.addView(restartBtn);

        brow2.addView(permGap());

        stopBtn = permBtn("停止桥接", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (bridgeSwitch == null || !bridgeSwitch.isChecked()) {
                    return;
                }
                // 走开关的关闭流程：清空桌面 + 停服务 + 记忆为"关"
                bridgeSwitch.setChecked(false);
            }
        });
        brow2.addView(stopBtn);

        bcard.addView(brow2);
        updateBridgeButtons();

        // 版本号放界面最底部，直接读 APK 的 versionName，
        // 以后改 AndroidManifest.xml 的 versionName 这里会自动跟着变。
        TextView versionView = text("版本 " + appVersion(), 10, SUB, false);
        versionView.setGravity(Gravity.CENTER);
        versionView.setPadding(0, dp(18), 0, dp(10));
        root.addView(versionView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return scroll;
    }

    /** 读 APK 的 versionName；读不到给个兜底，不让界面崩。 */
    private String appVersion() {
        try {
            return getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 本应用的无障碍服务当前是否处于启用状态。 */
    private boolean isAccessibilityOn() {
        try {
            android.view.accessibility.AccessibilityManager am =
                    (android.view.accessibility.AccessibilityManager)
                            getSystemService(ACCESSIBILITY_SERVICE);
            if (am == null || !am.isEnabled()) {
                return false;
            }
            java.util.List<android.accessibilityservice.AccessibilityServiceInfo> list =
                    am.getEnabledAccessibilityServiceList(
                            android.accessibilityservice.AccessibilityServiceInfo
                                    .FEEDBACK_ALL_MASK);
            String mine = getPackageName() + "/";
            for (int i = 0; i < list.size(); i++) {
                String id = list.get(i).getId();
                if (id != null && id.startsWith(mine)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private void refreshAccStatus() {
        if (accStatusView == null) {
            return;
        }
        if (isAccessibilityOn()) {
            accStatusView.setText("保活服务：已开启 ✓（车机不会在熄火后清掉本应用）");
            accStatusView.setTextColor(0xFF2E7D32);
        } else {
            accStatusView.setText("保活服务：未开启 ✗ 点这里去开启，否则熄火后会被车机清掉");
            accStatusView.setTextColor(0xFFC62828);
        }
        if (ovStatusView != null) {
            boolean ok;
            try {
                ok = android.os.Build.VERSION.SDK_INT < 23
                        || android.provider.Settings.canDrawOverlays(this);
            } catch (Throwable t) {
                ok = false;
            }
            if (ok) {
                ovStatusView.setText("后台启动权限：已授予 ✓（开机能可靠拉起应用）");
                ovStatusView.setTextColor(0xFF2E7D32);
            } else {
                ovStatusView.setText("后台启动权限：未授予 ✗ 点这里授予，否则开机可能拉不起应用");
                ovStatusView.setTextColor(0xFFC62828);
            }
        }
    }

    private String sourceLabel() {
        return "luna".equals(prefs.bridgeSource()) ? "汽水音乐" : "网易云音乐";
    }

    /** 选音源：只列能真正 bind 到 MediaBrowserService 的 App */
    private void showSourcePicker() {
        final String[] keys = {"netease", "luna"};
        String[] labels = {
                "网易云音乐（com.netease.cloudmusic.iot）",
                "汽水音乐（com.arcvideo.car.luna.music）"
        };
        int cur = "luna".equals(prefs.bridgeSource()) ? 1 : 0;
        new android.app.AlertDialog.Builder(this)
                .setTitle("选择音乐来源")
                .setSingleChoiceItems(labels, cur,
                        new android.content.DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(android.content.DialogInterface d, int which) {
                                d.dismiss();
                                String key = keys[which];
                                if (key.equals(prefs.bridgeSource())) {
                                    return;
                                }
                                prefs.setBridgeSource(key);
                                restartBridgeForSource();
                                refreshBridgeStatus();
                            }
                        })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 换音源后重连：停掉旧服务，600ms 后按新音源拉起（不推空，桌面不闪） */
    private void restartBridgeForSource() {
        try {
            stopService(new Intent(this, BridgeService.class));
        } catch (Throwable ignored) {
        }
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                KeepAliveService.startBridge(MainActivity.this, "source-switch");
            }
        }, 600);
        Toast.makeText(this, "已切换到 " + sourceLabel(), Toast.LENGTH_SHORT).show();
    }

    /** 子操作跟随总开关：关掉时置灰（点了也没用） */
    private void updateBridgeButtons() {        if (restartBtn == null || stopBtn == null || bridgeSwitch == null) {
            return;
        }
        boolean on = bridgeSwitch.isChecked();
        restartBtn.setEnabled(on);
        stopBtn.setEnabled(on);
        restartBtn.setAlpha(on ? 1f : 0.35f);
        stopBtn.setAlpha(on ? 1f : 0.35f);
    }

    /** 自启列表里是否勾了投屏类 App（ICCOA / HiCar / CarPlay 等）。 */
    private boolean autoStartHasCast() {
        try {
            java.util.List<Prefs.Entry> list = prefs.entries();
            if (list == null) {
                return false;
            }
            for (int i = 0; i < list.size(); i++) {
                Prefs.Entry e = list.get(i);
                if (e == null || !e.enabled || e.pkg == null) {
                    continue;
                }
                String p = e.pkg.toLowerCase();
                if (p.contains("phonelink") || p.contains("hicar") || p.contains("iccoa")
                        || p.contains("carplay") || p.contains("carlink")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 桥接服务状态 + 最近一次推送结果（不需要 root 就能自查）。 */
    private void refreshBridgeStatus() {
        if (bridgeStatus == null) {
            return;
        }
        boolean enabled = prefs.bridgeEnabled();
        if (bridgeSwitch != null && bridgeSwitch.isChecked() != enabled) {
            syncingSwitch = true;
            bridgeSwitch.setChecked(enabled);
            syncingSwitch = false;
        }
        updateBridgeButtons();
        if (sourceView != null) {
            sourceView.setText("音源：网易云音乐");
        }
        boolean running = BridgeService.running;
        StringBuilder sb = new StringBuilder();
        if (!enabled) {
            sb.append("已关闭（桌面音乐条不会同步网易云）");
        } else {
            sb.append("桥接：").append(running ? "运行中 ✓" : "启动中…");
            if (running && BridgeService.lastPushInfo != null
                    && BridgeService.lastPushInfo.length() > 0) {
                sb.append("\n").append(BridgeService.lastPushInfo);
            }
        }
        bridgeStatus.setText(sb.toString());
    }

    /** 预设等待秒数。车机开机越慢，这个数越要往大调。 */
    private void showDelayPicker() {
        final int[] presets = {5, 8, 12, 15, 20, 25, 30, 40};
        final String[] labels = new String[presets.length + 1];
        for (int i = 0; i < presets.length; i++) {
            labels[i] = presets[i] + " 秒" + (presets[i] == prefs.delay() ? "（当前）" : "");
        }
        labels[presets.length] = "自定义…";

        new android.app.AlertDialog.Builder(this)
                .setTitle("开机后等待多久再启动")
                .setItems(labels, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        if (which < presets.length) {
                            prefs.setDelay(presets[which]);
                            delayValueView.setText(presets[which] + " 秒");
                        } else {
                            showCustomDelay();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showCustomDelay() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setText(String.valueOf(prefs.delay()));
        input.setSelectAllOnFocus(true);
        new android.app.AlertDialog.Builder(this)
                .setTitle("输入秒数（1 ~ 300）")
                .setView(input)
                .setPositiveButton("确定", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        try {
                            int v = Integer.parseInt(input.getText().toString().trim());
                            if (v >= 1 && v <= 300) {
                                prefs.setDelay(v);
                                delayValueView.setText(v + " 秒");
                            } else {
                                Toast.makeText(MainActivity.this, "范围 1~300",
                                        Toast.LENGTH_SHORT).show();
                            }
                        } catch (Throwable t) {
                            Toast.makeText(MainActivity.this, "请输入数字",
                                    Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 回桌面延迟预设。音乐加载慢就调大。 */
    private void showHomeDelayPicker() {
        final int[] presets = {3, 5, 8, 10, 15, 20, 30};
        final String[] labels = new String[presets.length + 1];
        for (int i = 0; i < presets.length; i++) {
            labels[i] = presets[i] + " 秒" + (presets[i] == prefs.homeDelay() ? "（当前）" : "");
        }
        labels[presets.length] = "自定义…";

        new android.app.AlertDialog.Builder(this)
                .setTitle("应用启动后多久退回桌面")
                .setItems(labels, new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        if (which < presets.length) {
                            prefs.setHomeDelay(presets[which]);
                            homeDelayView.setText(presets[which] + " 秒");
                        } else {
                            showCustomHomeDelay();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showCustomHomeDelay() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setText(String.valueOf(prefs.homeDelay()));
        input.setSelectAllOnFocus(true);
        new android.app.AlertDialog.Builder(this)
                .setTitle("输入秒数（1 ~ 300）")
                .setView(input)
                .setPositiveButton("确定", new android.content.DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(android.content.DialogInterface d, int which) {
                        try {
                            int v = Integer.parseInt(input.getText().toString().trim());
                            if (v >= 1 && v <= 300) {
                                prefs.setHomeDelay(v);
                                homeDelayView.setText(v + " 秒");
                            } else {
                                Toast.makeText(MainActivity.this, "范围 1~300",
                                        Toast.LENGTH_SHORT).show();
                            }
                        } catch (Throwable t) {
                            Toast.makeText(MainActivity.this, "请输入数字",
                                    Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void loadApps() {
        final boolean withSystem = prefs.showSystem();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<String[]> items = new ArrayList<String[]>();
                try {
                    PackageManager pm = getPackageManager();
                    Intent main = new Intent(Intent.ACTION_MAIN);
                    main.addCategory(Intent.CATEGORY_LAUNCHER);
                    List<ResolveInfo> ris = pm.queryIntentActivities(main, 0);
                    Set<String> seen = new HashSet<String>();
                    for (int i = 0; i < ris.size(); i++) {
                        ResolveInfo ri = ris.get(i);
                        if (ri.activityInfo == null) {
                            continue;
                        }
                        String pkg = ri.activityInfo.packageName;
                        if (pkg == null || pkg.equals(getPackageName()) || !seen.add(pkg)) {
                            continue;
                        }
                        if (!withSystem && isSystemApp(pm, pkg)) {
                            continue;
                        }
                        CharSequence label = ri.loadLabel(pm);
                        items.add(new String[]{label == null ? pkg : label.toString(), pkg});
                    }
                    final Collator col = Collator.getInstance(Locale.CHINA);
                    Collections.sort(items, new Comparator<String[]>() {
                        @Override
                        public int compare(String[] a, String[] b) {
                            return col.compare(a[0], b[0]);
                        }
                    });
                } catch (Throwable ignored) {
                }
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        render(items);
                    }
                });
            }
        }, "load-apps").start();
    }

    private static boolean isSystemApp(PackageManager pm, String pkg) {
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                    && (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private void render(List<String[]> items) {
        listBox.removeAllViews();
        rowPkgs.clear();
        rowLabels.clear();
        rowNames.clear();
        rowEnable.clear();
        rowHome.clear();

        if (items.isEmpty()) {
            TextView empty = text("没有可显示的应用", 13, SUB, false);
            empty.setPadding(dp(14), dp(24), dp(14), dp(24));
            empty.setGravity(Gravity.CENTER);
            listBox.addView(empty);
            refreshOrder();
            return;
        }

        for (int i = 0; i < items.size(); i++) {
            listBox.addView(buildRow(items.get(i)[0], items.get(i)[1]));
        }
        refreshOrder();
    }

    private View buildRow(String label, final String pkg) {
        Prefs.Entry ent = prefs.find(pkg);
        boolean en = ent != null && ent.enabled;
        boolean hm = ent != null && ent.backHome;

        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(5), dp(6), dp(5));
        row.setBackgroundColor(CARD);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView name = text(label, 13.5f, FG, false);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(name);
        TextView sub = text(pkg, 9.5f, SUB, false);
        sub.setSingleLine(true);
        sub.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        col.addView(sub);
        row.addView(col);

        final CheckBox cbEnable = new CheckBox(this);
        cbEnable.setText("启用");
        cbEnable.setTextSize(10.5f);
        cbEnable.setTextColor(SUB);
        cbEnable.setChecked(en);
        cbEnable.setPadding(0, 0, 0, 0);
        row.addView(cbEnable);

        final CheckBox cbHome = new CheckBox(this);
        cbHome.setText("回桌面");
        cbHome.setTextSize(10.5f);
        cbHome.setTextColor(SUB);
        cbHome.setChecked(hm);
        cbHome.setPadding(0, 0, 0, 0);
        row.addView(cbHome);

        cbEnable.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean v) {
                if (refreshing) {
                    return;
                }
                prefs.put(pkg, v, v && cbHome.isChecked());
                if (!v) {
                    Scheduler.cancel(MainActivity.this, pkg);
                }
                refreshOrder();
            }
        });

        cbHome.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton b, boolean v) {
                if (refreshing) {
                    return;
                }
                // 勾「桌面」时自动把「启用」也勾上，否则这条配置没有意义
                prefs.put(pkg, v || cbEnable.isChecked(), v);
                refreshOrder();
            }
        });

        wrap.addView(row);
        wrap.addView(divider());

        rowPkgs.add(pkg);
        rowLabels.add(label);
        rowNames.add(name);
        rowEnable.add(cbEnable);
        rowHome.add(cbHome);
        return wrap;
    }

    private void refreshOrder() {
        refreshing = true;
        try {
            List<Prefs.Entry> all = prefs.entries();
            // 序号必须来自「实际的启用顺序」（entries 顺序 = 勾选先后），
            // 不能按界面行顺序累加，否则界面按字母排、调度按勾选排，两者对不上。
            List<Prefs.Entry> on = prefs.enabledEntries();

            for (int i = 0; i < rowPkgs.size(); i++) {
                String pkg = rowPkgs.get(i);
                Prefs.Entry e = null;
                for (int k = 0; k < all.size(); k++) {
                    if (pkg.equals(all.get(k).pkg)) {
                        e = all.get(k);
                        break;
                    }
                }
                boolean en = e != null && e.enabled;
                boolean hm = e != null && e.backHome;

                int ord = 0;
                if (en) {
                    for (int k = 0; k < on.size(); k++) {
                        if (pkg.equals(on.get(k).pkg)) {
                            ord = k + 1;
                            break;
                        }
                    }
                }

                TextView name = rowNames.get(i);
                CheckBox ce = rowEnable.get(i);
                CheckBox ch = rowHome.get(i);

                if (ce.isChecked() != en) {
                    ce.setChecked(en);
                }
                if (ch.isChecked() != hm) {
                    ch.setChecked(hm);
                }

                if (ord > 0) {
                    name.setText(circle(ord) + "  " + rowLabels.get(i));
                    name.setTextColor(ACCENT);
                    ce.setTextColor(ACCENT);
                } else {
                    name.setText(rowLabels.get(i));
                    name.setTextColor(FG);
                    ce.setTextColor(SUB);
                }
                ch.setTextColor(hm ? ACCENT : SUB);
            }
            countText.setText("已启用 " + on.size() + " 个 / 共 " + rowPkgs.size() + " 个");
        } finally {
            refreshing = false;
        }
    }

    private static String circle(int n) {
        if (n >= 1 && n <= 20) {
            return String.valueOf((char) ('\u2460' + n - 1));
        }
        return n + ".";
    }
}
