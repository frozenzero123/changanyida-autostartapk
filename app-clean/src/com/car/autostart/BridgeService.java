package com.car.autostart;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.media.MediaMetadata;
import android.media.browse.MediaBrowser;
import android.media.session.MediaController;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

/**
 * 常驻桥接服务：接管桌面音乐卡片，让它显示网易云的歌。
 *
 * 数据源：MediaBrowser 连网易云 AutomotiveService（exported，已实车验证可读全部 metadata）
 * 接管方式：
 *   1) registerMediaCallBack(桌面当前 mediaType, ourStub) 抢占该位的回调注册
 *   2) 桌面卡片是拉取模式，会调 ourStub.onGetMediaData(mt, emitter)
 *   3) 我们用 emitter.sendData(mt, 网易云bean) 把歌曲回推给桌面卡片
 *   4) 同时主动 sendPlayAudioChanged(mt, bean) 触发桌面切回音乐卡片
 *
 * 与 root 的关系：本类不调用 su / DMService / 任何提权接口，
 * 全部走公开的 bindService + Binder 事务 + MediaBrowser。root 只在我远程部署时用过。
 *
 * 开机自愈（v2 新增）：
 *   开机时桌面往往比网易云 / 本服务更早完成初始化，它那一次拉取拿不到我们的数据，
 *   之后若网易云既不换歌也不改变播放状态，桌面就再没有任何事件可触发重绘，
 *   于是一直空着 —— 外观上就像"必须重启桌面（或开 root 工具）才显示"。
 *   所以启动后前 60 秒每 4 秒重推一次完整快照，此后每 60 秒心跳重推一次。
 */
public class BridgeService extends Service {
    private static final String TAG = "MusicBridge";
    public static volatile boolean running = false;

    private static final String NETEASE_PKG = "com.netease.cloudmusic.iot";
    private static final String NETEASE_SVC = "com.netease.cloudmusic.service.AutomotiveService";
    private static final int MEDIA_TYPE = 0;   // 桌面音乐槽位（酷我原来占用的位）

    /**
     * 可选音源。两个都对外暴露了 android.media.browse.MediaBrowserService，
     * 所以能走同一套 MediaBrowser 协议，不需要 MEDIA_CONTENT_CONTROL。
     *   [包名, 服务类名, 显示名, 媒体键接收器(可空)]
     */
    private static final String[][] SOURCES = {
            {"com.netease.cloudmusic.iot",
             "com.netease.cloudmusic.service.AutomotiveService",
             "网易云音乐",
             "com.netease.cloudmusic.iot.mediacenter.MediaButtonEventReceiver"},
            {"com.arcvideo.car.luna.music",
             "com.luna.player.impl.playerservice.MediaBrowserPlayerService",
             "汽水音乐",
             ""},
    };

    private String[] source() {
        // 当前版本固定网易云。
        // 实测结论（2026-12-03）：
        //   酷狗  KGMediaPlaybackService 能 startservice，但 onBind 不返回标准 binder → 连不上
        //   汽水  MediaBrowserPlayerService 可 bind（带 normal 权限），但无播放会话时
        //         connect 拿不到 sessionToken → onConnectFailed
        //   其他  QQ音乐/洛雪没有 MediaBrowserService，只能走「通知使用权 + EXTRA_MEDIA_SESSION」
        // SOURCES 保留扩展点，等做通用方案时再启用。
        return SOURCES[0];
    }

    private String sourcePkg() { return source()[0]; }

    private String sourceName() { return source()[2]; }

    private Handler mainHandler;
    private MediaBrowser mediaBrowser;
    private MediaController controller;
    private MediaBridge bridge;
    private MediaCallbackStub callbackStub;

    private String lastTitle = null;
    private String lastArtist = null;
    private boolean lastFav = false;
    /** 最近一次歌词行，去重用 */
    private String lastLyric = "";
    private int lastState = -1;
    private int registeredMediaType = -1;   // 我们已注册的 mediaType
    private Handler progressHandler;
    private Handler beatHandler;
    private int beatIndex = 0;
    private long lastLaunchTry = 0L;

    /** 对外暴露给界面看的运行状态 */
    public static volatile String lastPushInfo = "（还没推送）";

    private final Runnable progressTick = new Runnable() {
        @Override public void run() {
            pushProgress();
            progressHandler.postDelayed(this, 2000);
        }
    };

    /**
     * 心跳重推：前 60 秒每 4 秒一次，之后每 60 秒一次。
     * 目的只有一个 —— 桌面不管什么时候完成初始化，都能拿到当前歌曲。
     */
    private final Runnable beatTick = new Runnable() {
        @Override public void run() {
            // 网易云被停掉/杀掉了（会话消失）→ 立刻把桌面清干净、放出槽位
            if (registeredMediaType >= 0) {
                if (!hasAliveSession()) {
                    releaseDesktopSlot();
                } else if (!isPlayingNow() && (castInForeground() || otherMediaPlaying()
                        || (launcherIsOtherType() && bluetoothAudioOn()))) {
                    log("网易云只是暂停，蓝牙/投屏在用 → 让位");
                    releaseDesktopSlot();
                }
            }
            // 只做「标记」，不自动抢：
            // 桌面若重启过，我们既没有 emitter、它也久不来拉数据。
            // 这时把注册状态清成 -1，等你下次点播放时再接管（见 onPlaybackStateChanged）。
            // 这样投屏场景下不会主动抢位，想听歌时也不会失效。
            if (registeredMediaType >= 0 && callbackStub != null
                    && !callbackStub.hasEmitter()) {
                long pullAgo = callbackStub.getLastPullAgoMs();
                if (pullAgo < 0 || pullAgo > 180000L) {
                    if (isPlayingNow()) {
                        // 网易云还在放，说明就是这个源在用 —— 直接重新注册。
                        // 只标记不恢复的话，会一直空着直到用户切歌（状态变化才触发）。
                        log("桌面疑似重启但网易云在播，直接重新接管");
                        takeOverCallback(false);
                    } else {
                        registeredMediaType = -1;
                        log("桌面疑似重启（无 emitter 且久未拉取），已标记为待重新接管");
                    }
                }
            }
            pushSnapshot("beat#" + beatIndex);
            beatIndex++;
            long next;
            if (beatIndex <= 15) {
                next = 4000L;
            } else if (!isPlayingNow()) {
                // 暂停态下勤快一点：用户可能切到蓝牙/投屏了，要尽快让位
                next = 10000L;
            } else {
                next = 60000L;
            }
            if (beatHandler != null) {
                beatHandler.postDelayed(this, next);
            }
        }
    };

    private volatile long lastReconnectAt = 0L;

    /**
     * 重建与桌面/音源的全部连接。
     * 触发表：① 心跳发现桌面长时间不拉数据且没有 emitter；② 收到 BOOT/RECONNECT 广播
     * （车机假关机唤醒会重发 BOOT_COMPLETED，此时桌面 App 可能已重启）。
     */
    private void reconnectDesktop(String why) {
        long now = System.currentTimeMillis();
        if (now - lastReconnectAt < 30000L) {
            return;
        }
        lastReconnectAt = now;
        log("重建连接：" + why);
        try {
            if (mediaBrowser != null) {
                mediaBrowser.disconnect();
            }
        } catch (Throwable ignored) {
        }
        try {
            bridge.unbind();
        } catch (Throwable ignored) {
        }
        mediaBrowser = null;
        controller = null;
        if (mainHandler == null) {
            return;
        }
        mainHandler.post(new Runnable() {
            @Override public void run() {
                bridge.bind();
                mainHandler.postDelayed(new Runnable() {
                    @Override public void run() { takeOverCallback(); }
                }, 1200L);
                connectSource();
            }
        });
    }

    @Override
    public void onCreate() {
        super.onCreate();
        running = true;
        mainHandler = new Handler(Looper.getMainLooper());
        bridge = new MediaBridge(this, mainHandler);
        MediaCallbackStub.attach(this);
        callbackStub = new MediaCallbackStub(MEDIA_TYPE);
        callbackStub.setBeanProvider(new MediaCallbackStub.BeanProvider() {
            @Override public MediaMsgBean current() { return buildLiveBean(); }
        });
        callbackStub.setControl(new MediaCallbackStub.Control() {
            @Override public void onPlay() { transport(1); }
            @Override public void onPause() { transport(2); }
            @Override public void onNext() { transport(3); }
            @Override public void onPrev() { transport(4); }
            @Override public void onSeek(long positionMs) { transport(5, positionMs); }
            @Override public void onFavor(String songId, boolean favor) { setFavorite(favor); }
            @Override public void onPlayMode(int mode) {
                // 循环模式：Android 客户端 API 没有 setRepeatMode/setShuffleMode
                //（MediaController$TransportControls 只有 play/pause/seek/skip/setRating），
                // 网易云也没暴露接口。这里只记录，不去改图标冒充已切换。
                log("桌面点了播放模式 mode=" + mode + "（当前系统 API 不支持切换）");
            }
        });
        startForeground();
        log("service onCreate, logfile=" + LogFile.pathHint(this));
        mainHandler.post(new Runnable() {
            @Override public void run() {
                bridge.bind();
                mainHandler.postDelayed(new Runnable() {
                    @Override public void run() { takeOverCallback(); }
                }, 1200);
                connectSource();
            }
        });
        progressHandler = new Handler(Looper.getMainLooper());
        beatHandler = new Handler(Looper.getMainLooper());
        beatHandler.postDelayed(beatTick, 3000);
    }

    /**
     * 注册我们的回调到桌面使用的 mediaType，抢占桌面拉取通道。
     * 桌面初始化时读 Settings.Global.LAUNCHER_MEDIA_TYPE 决定用哪个 mediaType，
     * 我们必须注册到同一个位。服务绑定可能重试，所以做成可重复调用。
     */
    private void takeOverCallback() {
        takeOverCallback(false);
    }

    /**
     * @param byUser true = 用户明确要网易云（点了播放）；
     *               false = 开机/唤醒/重连等自动路径，此时要先看自启列表的意图。
     */
    private void takeOverCallback(final boolean byUser) {
        if (!bridge.bound) {
            log("媒体服务未绑定，2s 后重试注册");
            mainHandler.postDelayed(new Runnable() {
                @Override public void run() { takeOverCallback(byUser); }
            }, 2000);
            return;
        }
        // 唯一的判断依据：网易云自己有播放/暂停会话吗？
        //   有 → 占位显示（暂停也算，用户能接着点）
        //   没有 → 说明它没在用，不占位（投屏/蓝牙/别的播放器都能正常占这个槽）
        // 不再看自启列表、也不看谁在出声，避免各种误判。
        if (!byUser) {
            if (!hasAliveSession()) {
                log("网易云当前没有播放/暂停会话，不占桌面音乐槽");
                releaseDesktopSlot();
                return;
            }
            // 暂停 vs 别的音源：网易云只是暂停时，如果系统里还有别的音乐在放
            //（蓝牙手机、投屏、其他播放器），说明用户此刻听的不是网易云 → 让位。
            // 谁都没放时才保持显示（用户只是按了暂停，还能接着点）。
            if (!isPlayingNow() && (castInForeground() || otherMediaPlaying())) {
                log("网易云只是暂停，但投屏/蓝牙在放 → 让位（清空桌面）");
                releaseDesktopSlot();
                return;
            }
        }
        // 让位只针对「自动路径」：桌面当前在看蓝牙/投屏槽时不要凑上去。
        // 但用户主动点播放（byUser）是明确意图，必须强制接管 —— 否则会出现
        // "网易云明明在播、桌面却不显示"。
        // 让位只针对"真的没在听网易云"的情况，判据是：
        //   网易云只是暂停（没在播） + 前台是投屏 / 系统里有别的音乐在放
        // 不再看 LAUNCHER_MEDIA_TYPE：那个值会被"上次连过蓝牙"永久残留成 3，
        // 拿它做判断会导致每次桥接重启就误清一次（实测 12-04 早上就是这个）。
        if (!byUser) {
            boolean shouldYield = !isPlayingNow() && (
                    otherMediaPlaying()
                    || castInForeground()
                    // 系统把当前源指到了别的槽（蓝牙=3），且蓝牙确实连着 → 这是有效信号，不是残留
                    || (launcherIsOtherType() && bluetoothAudioOn()));
            if (shouldYield) {
                log("网易云只是暂停，且蓝牙/投屏在用 → 让位");
                releaseDesktopSlot();
                return;
            }
        } else {
            log("用户主动播放，强制接管在线音乐槽");
        }
        int mt = MEDIA_TYPE;
        if (registeredMediaType >= 0 && registeredMediaType != mt) {
            bridge.registerCallback(registeredMediaType, null);
            log("释放旧注册位 " + registeredMediaType);
        }
        registeredMediaType = mt;
        boolean ok = bridge.registerCallback(mt, callbackStub);
        log("注册回调 mt=" + mt + " result=" + ok);
        if (!ok) {
            mainHandler.postDelayed(new Runnable() {
                @Override public void run() { takeOverCallback(byUser); }
            }, 3000);
        } else {
            new Prefs(this).setLastMediaType(mt);
            new Prefs(this).addWrittenMt(mt);
            yielded = false;
            // 只在"真在播"时把桌面媒体类型拨到在线媒体(0)。
            // 暂停时别动它 —— 用户可能正在用蓝牙，拨成 0 会把蓝牙卡片顶掉。
            if (isPlayingNow()) {
                syncLauncherMediaType(mt);
            }
            // 注册成功后立刻推一次，不等元数据变化
            mainHandler.postDelayed(new Runnable() {
                @Override public void run() { pushSnapshot("registered"); }
            }, 500);
        }
    }

    /**
     * 网易云会话消失后，把桌面上的残留卡片清掉并释放槽位。
     * 不做这一步的话，桌面会一直挂着最后一首歌（看着像还在工作），
     * 而且 mediaType 被我们占着，投屏/蓝牙也拿不回去。
     */
    private void releaseDesktopSlot() {
        Prefs p = new Prefs(this);
        java.util.LinkedHashSet<Integer> targets = new java.util.LinkedHashSet<Integer>();
        if (registeredMediaType >= 0) {
            targets.add(registeredMediaType);
        }
        int last = p.lastMediaType();
        if (last >= 0) {
            targets.add(last);
        }
        // 历史上写过的所有槽（早期版本可能写进过蓝牙槽 3），一并清掉
        String w = p.writtenMts();
        if (w != null && w.length() > 0) {
            String[] parts = w.split(",");
            for (int i = 0; i < parts.length; i++) {
                try {
                    targets.add(Integer.parseInt(parts[i].trim()));
                } catch (Throwable ignored) {
                }
            }
        }
        registeredMediaType = -1;
        yielded = true;
        p.setLastMediaType(-1);
        p.clearWrittenMts();
        if (targets.isEmpty()) {
            return;
        }
        log("释放桌面音乐槽 " + targets.toString() + "（网易云已无会话/让位）");
        for (Integer mtObj : targets) {
            int mt = mtObj;
            try {
                bridge.sendNoSong(mt);
            } catch (Throwable t) {
                log("清空桌面失败 mt=" + mt + ": " + t);
            }
            try {
                bridge.registerCallback(mt, null);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 桌面当前是否在看别的媒体槽（蓝牙=3 等），即我们该让位。 */
    private boolean launcherIsOtherType() {
        try {
            int mt = readDesktopMediaType();
            return mt >= 0 && mt != MEDIA_TYPE;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 是否处于"已让位"状态（桌面该显示蓝牙/投屏，不该显示我们）。
     * 一旦让位就彻底闭嘴：不推、不注册、不同步媒体类型。
     * 只靠"清空一次"是不够的 —— 心跳还会继续推，一推就把桌面拉回来，
     * 表现为"闪一下又没了"。
     */
    private volatile boolean yielded = false;

    /**
     * 分享版不实现：写 Settings.Global.LAUNCHER_MEDIA_TYPE 需要厂商 root 通道，
     * 本版本刻意不含任何 root/DM 代码。桌面在我们推送音乐数据后会自动切到在线媒体槽，
     * 只是不会主动改写全局类型。保留空壳让"真播放接管"流程不必分支判断。
     */
    private void syncLauncherMediaType(int target) {
        // intentionally empty in share build
    }

    /**
     * 蓝牙「媒体通道」(A2DP) 是否已连接。
     *
     * 不能用 isBluetoothA2dpOn()：车机上车默认连的是通话通道(HFP)，
     * 那个方法在只有 HFP 时也可能返回 true，会误判成"正在用蓝牙听歌"。
     * 这里直接查 A2DP profile 的连接状态，只有媒体通道真连上才算。
     */
    private boolean bluetoothAudioOn() {
        try {
            android.bluetooth.BluetoothAdapter a =
                    android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            if (a == null || !a.isEnabled()) {
                return false;
            }
            return a.getProfileConnectionState(android.bluetooth.BluetoothProfile.A2DP)
                    == android.bluetooth.BluetoothProfile.STATE_CONNECTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 是否正在播放（暂停不算）。 */
    private boolean isPlayingNow() {
        try {
            if (controller == null) {
                return false;
            }
            PlaybackState st = controller.getPlaybackState();
            return st != null && st.getState() == PlaybackState.STATE_PLAYING;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 系统里是否有音乐在播放（蓝牙手机 / 投屏 / 别的播放器都算）。
     * 和"网易云是否暂停"配合使用：我们暂停、但系统还有音乐在放，
     * 说明用户此刻听的不是网易云，应当让位。
     */
    private boolean otherMediaPlaying() {
        try {
            android.media.AudioManager am =
                    (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
            return am != null && am.isMusicActive();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 前台是否是投屏类 App。
     * 数据来自无障碍服务记录的"最近切到前台的包名"（KeepAliveService），
     * 这是判断"用户此刻在干什么"最准的信号。
     */
    private boolean castInForeground() {
        try {
            String fg = new Prefs(this).lastSeenPkg();
            if (fg == null || fg.length() == 0) {
                return false;
            }
            String p = fg.toLowerCase();
            return p.contains("phonelink") || p.contains("hicar")
                    || p.contains("iccoa") || p.contains("carlink")
                    || p.contains("carplay");
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 网易云是否有"活的"播放会话。
     * 播放、暂停、缓冲都算 —— 只要有歌在等着，桌面就该显示。
     * 停止/错误/没有 controller（App 没跑）都不算。
     */
    private boolean hasAliveSession() {
        try {
            if (controller == null) {
                return false;
            }
            PlaybackState st = controller.getPlaybackState();
            if (st == null) {
                // 个别实现只给 metadata 不给 state，有歌也算活的
                return controller.getMetadata() != null;
            }
            int s = st.getState();
            return s == PlaybackState.STATE_PLAYING
                    || s == PlaybackState.STATE_PAUSED
                    || s == PlaybackState.STATE_BUFFERING;
        } catch (Throwable t) {
            return false;
        }
    }

    private int activeMediaType() {
        int dmt = callbackStub.getDesktopMediaType();
        return dmt >= 0 ? dmt : (registeredMediaType >= 0 ? registeredMediaType : MEDIA_TYPE);
    }

    private int readDesktopMediaType() {
        try {
            return android.provider.Settings.Global.getInt(
                    getContentResolver(), "LAUNCHER_MEDIA_TYPE", 0);
        } catch (Throwable t) {
            return 0;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "com.car.bridge.REFRESH".equals(intent.getAction())) {
            log("收到刷新请求");
            // 亮屏/手动刷新：如果还没占位但网易云有会话，先接管再推，
            // 否则单纯 push 是推给"没注册的槽"，桌面收不到。
            if (registeredMediaType < 0 && hasAliveSession()) {
                log("刷新时发现未占位，先接管");
                takeOverCallback(false);
            } else {
                pushSnapshot("manual");
            }
        } else if (intent != null && "com.car.bridge.RECONNECT".equals(intent.getAction())) {
            // 开机/假关机唤醒：桌面 App 可能已经重启，旧绑定失效，需要重建。
            if (mediaBrowser != null || controller != null) {
                reconnectDesktop("开机广播");
            } else {
                log("收到重连请求，但服务刚起来，走正常连接流程");
            }
        } else if (intent != null && "com.car.bridge.FORCE".equals(intent.getAction())) {
            // 用户点「重启桥接」= 明确希望它工作，按"强制接管"处理，
            // 不能走普通判断（否则网易云暂停时会被当成"该让位"而清空）。
            log("收到强制接管请求");
            lastReconnectAt = 0L;
            reconnectDesktop("用户强制接管");
            mainHandler.postDelayed(new Runnable() {
                @Override public void run() { takeOverCallback(true); }
            }, 2200L);
        } else if (intent != null && "com.car.bridge.STOP".equals(intent.getAction())) {
            // 用户关掉开关：先把桌面清回"暂无播放音频"，再退出。
            // 不这样做的话，桌面会一直挂着最后一条歌，看起来像没关。
            log("收到停止请求，先把桌面清空");
            try {
                boolean ok = bridge.sendNoSong(activeMediaType());
                log("sendNoSong=" + ok);
            } catch (Throwable t) {
                log("sendNoSong 异常: " + t);
            }
            try { stopForeground(true); } catch (Throwable ignored) {}
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private void startForeground() {
        try {
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel ch = new NotificationChannel("bridge",
                        "音乐桥接", NotificationManager.IMPORTANCE_MIN);
                ((NotificationManager) getSystemService(NOTIFICATION_SERVICE))
                        .createNotificationChannel(ch);
                b = new Notification.Builder(this, "bridge");
            } else {
                b = new Notification.Builder(this);
            }
            b.setSmallIcon(android.R.drawable.ic_media_play)
             .setContentTitle("音乐桥接")
             .setContentText("正在同步网易云到桌面")
             .setOngoing(true);
            startForeground(1001, b.build());
        } catch (Throwable t) {
            Log.e(TAG, "startForeground: " + t);
        }
    }

    /** 连接当前选中的音源（网易云 / 酷狗，都是 exported 的 MediaBrowserService） */
    private void connectSource() {
        final String[] src = source();
        try {
            ComponentName cn = new ComponentName(src[0], src[1]);
            log("连接音源: " + src[2] + " (" + src[1] + ")");
            mediaBrowser = new MediaBrowser(this, cn,
                    new MediaBrowser.ConnectionCallback() {
                        @Override public void onConnected() {
                            log("MediaBrowser connected (" + src[2] + ")");
                            android.media.session.MediaSession.Token token =
                                    mediaBrowser.getSessionToken();
                            if (token == null) {
                                log("sessionToken 为空（" + src[2] + "）");
                                retryConnect();
                                return;
                            }
                            controller = new MediaController(BridgeService.this, token);
                            controller.registerCallback(cb);
                            log("ratingType=" + controller.getRatingType()
                                    + "（0=NONE 1=HEART 2=THUMB 3=STAR 5=PERCENT）");
                            pushSnapshot("connected");
                            // controller 就绪后再判断一次：这时候才知道网易云有没有活的会话
                            mainHandler.postDelayed(new Runnable() {
                                @Override public void run() { takeOverCallback(); }
                            }, 300L);
                            progressHandler.post(progressTick);
                        }
                        @Override public void onConnectionFailed() {
                            log("连接失败：" + src[2] + " 可能没启动");
                            retryConnect();
                        }
                        @Override public void onConnectionSuspended() { retryConnect(); }
                    }, null);
            mediaBrowser.connect();
        } catch (Throwable t) {
            log("connectSource 异常: " + t);
            retryConnect();
        }
    }

    private void retryConnect() {
        mainHandler.postDelayed(new Runnable() {
            @Override public void run() { connectSource(); }
        }, 3000);
    }

    private final MediaController.Callback cb = new MediaController.Callback() {
        @Override public void onMetadataChanged(MediaMetadata metadata) { pushCurrentSong(); }

        /**
         * 网易云车机版播放时会通过 MediaSession.sendSessionEvent 广播实时歌词。
         * 实车抓到的事件：
         *   - 事件名 "get_lyric_action"，播放中每秒一次；
         *   - bundle key "lyric" 是 String[3] = [上一行, 当前行, 下一行]，
         *     例：[编曲 : 白静晨, 制作人 : 白静晨, For the sun] → 当前行取 [1]。
         * 我们连着它的 MediaSession，直接收事件即可，不需要 root、不改网易云、不依赖桌面。
         * 收到的当前行喂给 callbackStub.updateLyric()，桌面来拉 onGetLyric 时就能拿到。
         */
        @Override public void onSessionEvent(String event, android.os.Bundle extras) {
            if (!"get_lyric_action".equals(event) || extras == null) {
                return;
            }
            try {
                String[] lines = extras.getStringArray("lyric");
                // 三行窗口：网易云给的是 [上一行, 当前行, 下一行]。
                // trim 后再判断，避免出现"整行都是空格"被当成有效歌词推上去。
                String prev = lines != null && lines.length > 0 ? clean(lines[0]) : "";
                String cur = lines != null && lines.length > 1 ? clean(lines[1]) : "";
                String next = lines != null && lines.length > 2 ? clean(lines[2]) : "";
                if (lines != null && lines.length == 1) cur = prev;
                if (cur.length() == 0 && next.length() > 0) cur = next; // 首页 [1] 可能为空
                if (next.equals(cur)) next = ""; // 兜底取了 next 时别重复

                if (!cur.equals(lastLyric)) {
                    lastLyric = cur;
                    if (callbackStub != null) {
                        callbackStub.updateLyric(buildLyricWindow(prev, cur, next));
                    }
                    logLyric("歌词: " + cur);
                }
            } catch (Throwable t) {
                Log.e(TAG, "歌词事件解析失败: " + t);
            }
        }

        @Override public void onPlaybackStateChanged(PlaybackState state) {
            pushCurrentState();
            // 「用户主动点播」是明确意图：这时如果还没占桌面音乐槽，补一次。
            // 这样既不会在投屏时乱抢，也不会出现"想听网易云但桌面不显示"。
            if (state != null && state.getState() == PlaybackState.STATE_PLAYING
                    && registeredMediaType < 0) {
                log("检测到用户开始播放，接管桌面音乐槽");
                mainHandler.post(new Runnable() {
                    @Override public void run() { takeOverCallback(true); }
                });
            }
            // 暂停后恢复播放：桌面可能已把歌词 LiveData 清掉，而网易云下一行歌词
            // 万一和 lastLyric 相同就会被去重吞掉 → 清掉去重标记，强制下一事件重推。
            if (state != null && state.getState() == PlaybackState.STATE_PLAYING) {
                lastLyric = "";
            }
        }
    };

    private void pushCurrentSong() {
        if (controller == null || controller.getMetadata() == null) return;
        MediaMetadata md = controller.getMetadata();
        String title = str(md.getText(MediaMetadata.METADATA_KEY_TITLE));
        String artist = str(md.getText(MediaMetadata.METADATA_KEY_ARTIST));
        if (title == null) return;
        boolean fav = readFav(md);
        if (title.equals(lastTitle) && (artist == null || artist.equals(lastArtist))
                && fav == lastFav) {
            return;
        }
        lastTitle = title;
        lastArtist = artist;
        lastFav = fav;
        // 换歌：清掉上一首残留的歌词和去重标记，否则新歌第一行若与旧歌末行相同会被吞掉，
        // 桌面也会一直显示上一首的歌词。
        lastLyric = "";
        if (callbackStub != null) callbackStub.clearLyric();
        log("换歌: " + title + " - " + artist + " fav=" + fav);
        pushSnapshot("song");
    }

    /** 歌词行清洗：去首尾空白、把换行压成空格，避免纯空格/换行破坏 LRC 解析。 */
    private static String clean(String s) {
        if (s == null) return "";
        return s.replace('\r', ' ').replace('\n', ' ').trim();
    }

    /**
     * 把网易云给的 [上一行, 当前行, 下一行] 包成三行 LRC。
     * 桌面的 DefaultLrcParser 会按 [mm:ss.xx] 解析、getLineNum 按进度选行。
     * 大播放器能看到上下文三行；迷你条用时间戳 0 的那行（当前行）显示。
     * 用递增的秒数让"当前行"排在第 0 行被选中。
     */
    private static String buildLyricWindow(String prev, String cur, String next) {
        StringBuilder b = new StringBuilder();
        // 当前行放第 0 行，时间 0，保证 getLineNum(0, list) 取到它
        b.append("[00:00.00]").append(cur);
        // 下一行给一个很大的时间，正常播放进度到不了 → 迷你条始终取第 0 行
        if (next.length() > 0) b.append("\n[99:00.00]").append(next);
        // 上一行给 98 分钟，排在 next 之后也一样不会被选中，只在大卡片显示
        if (prev.length() > 0) b.append("\n[98:00.00]").append(prev);
        return b.toString();
    }

    /** 歌词逐行日志只进 logcat，不写文件——听歌几十分钟会把当天日志冲掉。 */
    private void logLyric(String s) {
        Log.i(TAG, "[bridge] " + s);
    }

    /**
     * 从完整 LRC 文本里取第一行有效歌词（作为 state_msg 缺失时的兜底）。
     * 跳过 [00:12.34] 这类时间标签和空行。
     */
    private static String firstLyricLine(String lrc) {
        if (lrc == null || lrc.length() == 0) {
            return null;
        }
        String[] lines = lrc.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String s = lines[i].trim();
            if (s.length() == 0) {
                continue;
            }
            // 去掉 [mm:ss.xx] 时间标签，可能一行有多个
            while (s.startsWith("[")) {
                int end = s.indexOf(']');
                if (end < 0) {
                    break;
                }
                s = s.substring(end + 1).trim();
            }
            if (s.length() > 0 && !s.startsWith("[") && !s.startsWith("id:")
                    && !s.startsWith("ar:") && !s.startsWith("ti:")
                    && !s.startsWith("al:") && !s.startsWith("by:")) {
                return s;
            }
        }
        return null;
    }

    /** 网易云把红心状态写在 metadata 的 USER_RATING 里 */
    private static boolean readFav(MediaMetadata md) {
        try {
            android.media.Rating rg = md == null ? null
                    : md.getRating(MediaMetadata.METADATA_KEY_USER_RATING);
            return rg != null && rg.isRated() && rg.hasHeart();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 把当下的完整快照推给桌面（不管歌有没有变）。
     * 用于：注册成功、心跳、状态变化、界面手动刷新。
     */
    private void pushSnapshot(String why) {
        // 已让位：完全闭嘴，不推。
        // 否则服务端 setCurrentMediaType(0) 会把桌面从蓝牙槽拉回来（闪一下又没了）。
        if (yielded) {
            return;
        }
        // 没占位、网易云也没有播放/暂停会话时，不往桌面推，
        // 否则会触发服务端 setCurrentMediaType 把别人的卡片顶掉。
        if (registeredMediaType < 0 && !hasAliveSession()) {
            return;
        }
        if (controller == null || controller.getMetadata() == null) {
            long ago = callbackStub.getLastPullAgoMs();
            // 不主动拉起网易云：拉起是"开机自启"模块的职责。
            // 桥接只负责"有会话就显示，没会话就沉默"，否则用户没打算听歌时
            // 也会被它把网易云叫醒，等于抢了桌面音乐槽。
            log("snapshot(" + why + ") 跳过：网易云没有会话（未启动/已停止），不占位"
                    + "，最近一次桌面拉取=" + (ago < 0 ? "从未" : (ago / 1000 + "s前")));
            return;
        }
        MediaMsgBean bean = buildLiveBean();
        if (bean == null) return;
        callbackStub.updateBean(bean);
        int mt = activeMediaType();
        boolean push = bridge.sendSong(mt, bean);
        boolean emit = callbackStub.pushToDesktop();
        long pullAgo = callbackStub.getLastPullAgoMs();
        String fav = bean.isFavor ? "1" : "0";
        String info = "mt=" + mt + " ps=" + bean.playStatus + " title=" + bean.title
                + " fav=" + fav
                + " push=" + push + " emit=" + emit
                + " 桌面拉取=" + (pullAgo < 0 ? "从未" : (pullAgo / 1000) + "s前");
        lastPushInfo = info;
        log("snapshot(" + why + ") " + info);
    }

    /**
     * 已删除：桥接不再主动拉起音源 App。
     * 拉起由「开机自启」模块负责（自启列表里勾了才会起），
     * 桥接只判断"有没有会话"，避免用户没打算听歌时被强行叫醒。
     */
    private void tryLaunchNetease() {
        // intentionally empty
    }

    private MediaMsgBean buildLiveBean() {
        if (controller == null || controller.getMetadata() == null) return null;
        MediaMetadata md = controller.getMetadata();
        MediaMsgBean bean = buildBean(md);
        PlaybackState st = controller.getPlaybackState();
        if (st != null) {
            bean.playStatus = mapState(st.getState());
            bean.defaultCurrentProgress = (int) st.getPosition();
        }
        return bean;
    }

    private MediaMsgBean buildBean(MediaMetadata md) {
        MediaMsgBean bean = new MediaMsgBean();
        bean.title = str(md.getText(MediaMetadata.METADATA_KEY_TITLE));
        bean.author = str(md.getText(MediaMetadata.METADATA_KEY_ARTIST));
        String album = str(md.getText(MediaMetadata.METADATA_KEY_ALBUM));
        String id = numericId(md.getString(MediaMetadata.METADATA_KEY_MEDIA_ID));
        bean.AlbumId = id;
        bean.id = id;
        long durMs = md.getLong(MediaMetadata.METADATA_KEY_DURATION);
        // 单位毫秒（桌面进度格式化按 /1000）
        bean.defaultTotalProgress = (int) durMs;
        bean.defaultCurrentProgress = 0;
        bean.playStatus = mapState(controller.getPlaybackState() == null ? -1
                : controller.getPlaybackState().getState());
        bean.PlayMode = 0;
        bean.speed = 1.0f;
        bean.customJson = album == null ? "" : album;
        String art = md.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI);
        if (art == null) art = md.getString(MediaMetadata.METADATA_KEY_ART_URI);
        bean.coverUrl = art == null ? "" : art;
        // 桌面收藏图标读的是 bean.isFavor，之前一直没赋值 → 红心歌也显示空心
        bean.isFavor = readFav(md);
        return bean;
    }

    /** 桌面按钮 → 网易云指令。action: 1=play 2=pause 3=next 4=prev 5=seek */
    private void transport(final int action, final long... args) {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                if (controller == null) return;
                try {
                    android.media.session.MediaController.TransportControls tc =
                            controller.getTransportControls();
                    switch (action) {
                        case 1: ensurePlayState(true); break;
                        case 2: ensurePlayState(false); break;
                        case 3: tc.skipToNext(); log("→ 网易云 next"); break;
                        case 4: tc.skipToPrevious(); log("→ 网易云 prev"); break;
                        case 5:
                            long ms = args.length > 0 ? args[0] : 0;
                            tc.seekTo(ms);
                            log("→ 网易云 seek " + ms + "ms");
                            break;
                    }
                } catch (Throwable t) {
                    log("transport 失败: " + t);
                }
            }
        });
    }

    /**
     * 收藏/取消收藏：走标准 MediaSession.setRating(RATING_HEART)。
     * 网易云对外的组件里没有任何收藏入口（Provider 未导出、无收藏广播），
     * 这是唯一非 root 的公开路径。网易云若未实现 onSetRating，
     * 会抛 UnsupportedOperationException，日志里能看到，界面仍可点击。
     */
    private void setFavorite(final boolean favor) {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                if (controller == null) return;
                try {
                    int type = controller.getRatingType();
                    log("setFavorite favor=" + favor + " ratingType=" + type);
                    android.media.Rating r = android.media.Rating.newHeartRating(favor);
                    controller.getTransportControls().setRating(r);
                    log("setRating 已发出");
                    // 1.5 秒后重推一次：拿到网易云更新后的 USER_RATING，桌面图标才会跟着变
                    mainHandler.postDelayed(new Runnable() {
                        @Override public void run() { pushSnapshot("after-favor"); }
                    }, 1500L);
                } catch (Throwable t) {
                    log("setRating 失败（网易云未实现）: " + t);
                }
            }
        });
    }

    /**
     * 播放/暂停：**只按目标状态执行一次**，并且分三级互斥尝试、每级都验证结果。
     *
     * 之前的写法是 dispatchMediaKeyEvent + 两次定向广播一起发，
     * 网易云收到重复的 MEDIA_PLAY 会当成"双击"→ 直接切下一首
     * （实测：点继续 → 立刻从《Some Say》跳到《春风醉》）。
     *
     * 所以顺序变成：标准 TransportControls → 系统媒体键 → 定向广播，
     * 每一步等 700ms 看网易云状态有没有真的变，变了就停，绝不叠加。
     */
    private void ensurePlayState(final boolean play) {
        if (controller == null) {
            log("ensurePlayState: controller 为空");
            return;
        }
        int st = -1;
        try {
            st = controller.getPlaybackState() == null ? -1
                    : controller.getPlaybackState().getState();
        } catch (Throwable ignored) {}
        boolean playing = (st == PlaybackState.STATE_PLAYING);
        if (play == playing) {
            log("ensurePlayState: 已经是" + (play ? "播放" : "暂停") + "，不用发");
            return;
        }
        tryControl(play, 0);
    }

    private void tryControl(final boolean play, final int stage) {
        if (controller == null) return;
        log("control play=" + play + " stage=" + stage);
        try {
            if (stage == 0) {
                if (play) controller.getTransportControls().play();
                else controller.getTransportControls().pause();
            } else if (stage == 1) {
                int key = play ? 85 : 86;
                android.media.AudioManager am =
                        (android.media.AudioManager) getSystemService(AUDIO_SERVICE);
                am.dispatchMediaKeyEvent(
                        new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, key));
                am.dispatchMediaKeyEvent(
                        new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, key));
            } else if (stage == 2) {
                // 定向广播只对已知接收器的音源有效（目前只有网易云），
                // 酷狗等没有已知接收器就到此为止，不再乱发广播。
                String receiver = source()[3];
                if (receiver == null || receiver.length() == 0) {
                    log("control: " + sourceName() + " 无已知媒体键接收器，停止兜底");
                    return;
                }
                int key = play ? 85 : 86;
                android.content.Intent i =
                        new android.content.Intent("android.intent.action.MEDIA_BUTTON");
                i.setClassName(sourcePkg(), receiver);
                i.putExtra("android.media.extra.KEY_EVENT",
                        new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, key));
                sendBroadcast(i);
                i.putExtra("android.media.extra.KEY_EVENT",
                        new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, key));
                sendBroadcast(i);
            } else {
                log("control: 三级都试完仍未生效");
                return;
            }
        } catch (Throwable t) {
            log("control stage" + stage + " 异常: " + t);
        }

        if (stage >= 2) {
            return;
        }
        mainHandler.postDelayed(new Runnable() {
            @Override public void run() {
                int st = -1;
                try {
                    st = controller == null || controller.getPlaybackState() == null ? -1
                            : controller.getPlaybackState().getState();
                } catch (Throwable ignored) {}
                boolean nowPlaying = (st == PlaybackState.STATE_PLAYING);
                if (nowPlaying == play) {
                    log("control 生效于 stage" + stage);
                    return;
                }
                tryControl(play, stage + 1);
            }
        }, 700L);
    }

    private void pushCurrentState() {
        if (controller == null || controller.getPlaybackState() == null) return;
        PlaybackState st = controller.getPlaybackState();
        int state = st.getState();
        int ps = mapState(state);
        if (state != lastState) {
            lastState = state;
            bridge.sendState(activeMediaType(), ps);
        }
        if (controller.getMetadata() != null) {
            // 桌面 UI 的歌名/播放按钮都在 onPlayAudioChanged 里更新，
            // 所以状态变化必须重发整条 sendPlayAudioChanged。
            pushSnapshot("state=" + state + "→ps=" + ps);
        }
    }

    private void pushProgress() {
        if (controller == null || controller.getPlaybackState() == null) return;
        PlaybackState st = controller.getPlaybackState();
        long pos = st.getPosition();
        if (pos < 0) return;
        long dur = controller.getMetadata() == null ? 0
                : controller.getMetadata().getLong(MediaMetadata.METADATA_KEY_DURATION);
        bridge.sendProgress(activeMediaType(), pos, dur);
    }

    private void log(String s) {
        Log.i(TAG, s);
        LogFile.append(this, "[bridge] " + s);
    }

    private static String quote(String s) {
        if (s == null) return "\"\"";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\');
            b.append(c);
        }
        return b.append('"').toString();
    }

    /**
     * PlaybackState -> 讯飞 playStatus。
     *
     * 这个编码是从桌面反编译**逐条确认**的，两个控件都在用，且必须同时满足：
     *   小播放条 MiniPlayerView$2.onChanged：setSelected(status == 1)
     *   主卡片 KWMusicView$11 / BluetoothMusicView$3：setSelected(status != 0)
     * 唯一兼容两者的编码就是：播放 = 1，暂停/停止 = 0。
     *
     * 注意：酷我埋点日志里的 ps（1=暂停 2=播放）是它自家统计协议，与 AIDL 传参无关，
     * 之前按它映射导致"桌面一直显示正在播放"，就是这个原因。
     */
    private static int mapState(int state) {
        switch (state) {
            case PlaybackState.STATE_PLAYING: return 1;
            case PlaybackState.STATE_PAUSED:
            case PlaybackState.STATE_STOPPED:
            case PlaybackState.STATE_NONE:
            case PlaybackState.STATE_ERROR:
            default: return 0;
        }
    }

    /** 桌面会对 id 做 Integer.parseInt 取歌词，必须纯数字。 */
    private static String numericId(String s) {
        if (s == null) return "0";
        String src = s;
        int us = s.lastIndexOf('_');
        if (us >= 0 && us + 1 < s.length()) src = s.substring(us + 1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < src.length(); i++) {
            char c = src.charAt(i);
            if (Character.isDigit(c)) sb.append(c);
        }
        if (sb.length() == 0) return "0";
        String r = sb.toString();
        if (r.length() > 9) r = r.substring(r.length() - 9);
        return r;
    }

    private static String str(CharSequence cs) {
        return cs == null ? null : cs.toString();
    }

    @Override
    public void onDestroy() {
        log("service onDestroy");
        running = false;
        try { if (controller != null) controller.unregisterCallback(cb); } catch (Throwable ignored) {}
        try { if (mediaBrowser != null) mediaBrowser.disconnect(); } catch (Throwable ignored) {}
        try { bridge.unbind(); } catch (Throwable ignored) {}
        progressHandler.removeCallbacks(progressTick);
        if (beatHandler != null) beatHandler.removeCallbacks(beatTick);
        super.onDestroy();
    }
}
