package com.car.autostart;

import android.content.Context;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.util.Log;

/**
 * 我们实现 IMediaAidlinterCallBack 的 Binder Stub，注册给讯飞媒体服务的 mediaType。
 * 桌面音乐卡片是"拉取模式"：它会调 onGetMediaData(mediaType, emitter)，
 * 我们把 emitter 保存下来，随后用 emitter.sendData(mediaType, bean) 把网易云歌曲回推给桌面。
 *
 * 同时桌面卡片的按钮操作（切歌/播放/暂停/收藏）会回调到本 Stub 的对应方法。
 *
 * 事务码来自 launcher.apk classes3.dex 反编译：
 *   IMediaAidlinterCallBack: onPause=1 onPlay=2 onPlayNext=3 onLastSong=4
 *                            onSeekToPosition=5 onGetLyric=6 onGetMediaData=7
 *                            onGetPlayList=8 onFullScreenPlay=9 onSubscribe=10
 *                            onFavorStateChanged=11 onPlayModeChanged=12
 *                            onPlaySpeedChanged=13 onCurrentPlayAudioSource=14
 *   IEmitterInterface:        sendLyric=1 sendData=2
 */
public class MediaCallbackStub extends Binder {
    private static final String TAG = "MusicBridge";

    private static final String DESC_CALLBACK =
            "com.iflytek.autofly.mediawidget.IMediaAidlinterCallBack";
    private static final String DESC_EMITTER =
            "com.iflytek.autofly.mediawidget.IEmitterInterface";

    // 桌面 -> 我们（控制回调）
    private static final int TX_ON_PAUSE = 1;
    private static final int TX_ON_PLAY = 2;
    private static final int TX_ON_PLAY_NEXT = 3;
    private static final int TX_ON_LAST_SONG = 4;
    private static final int TX_ON_SEEK = 5;
    private static final int TX_ON_GET_LYRIC = 6;
    private static final int TX_ON_GET_MEDIA_DATA = 7;
    private static final int TX_ON_GET_PLAY_LIST = 8;
    private static final int TX_ON_FULLSCREEN = 9;
    private static final int TX_ON_SUBSCRIBE = 10;
    private static final int TX_ON_FAVOR = 11;
    private static final int TX_ON_PLAY_MODE = 12;
    private static final int TX_ON_PLAY_SPEED = 13;
    private static final int TX_ON_CURRENT_SOURCE = 14;

    // 我们 -> 桌面（回推）
    private static final int TX_EMITTER_SEND_DATA = 2;

    /** 控制回调接口，由 BridgeService 实现（转成网易云 MediaController 指令） */
    public interface Control {
        void onPlay();
        void onPause();
        void onNext();
        void onPrev();
        /** position 单位毫秒 */
        void onSeek(long positionMs);
        /** 桌面点收藏：favor=true 表示要收藏 */
        void onFavor(String songId, boolean favor);
        /** 桌面点播放模式按钮：mode 0/1/2，桌面已算好"下一个模式" */
        void onPlayMode(int mode);
    }

    /** 实时 bean 提供者 */
    public interface BeanProvider {
        MediaMsgBean current();
    }

    private final int mediaType;
    private Control control;
    private BeanProvider provider;
    private IBinder emitter;
    private volatile MediaMsgBean current;
    private volatile String currentLyric = "";
    /** 桌面实际来拉数据时用的 mediaType */
    private volatile int desktopMediaType = -1;
    /** 桌面最近一次主动来拉数据的时刻（判断"桌面确实在消费我们的数据"的最硬证据） */
    private volatile long lastPullAt = 0L;

    private static volatile Context appCtx;
    private long lastTxLogAt = 0L;

    public MediaCallbackStub(int mediaType) { this.mediaType = mediaType; }

    public static void attach(Context c) {
        if (c != null) appCtx = c.getApplicationContext();
    }

    public void setBeanProvider(BeanProvider p) { this.provider = p; }

    public int getDesktopMediaType() { return desktopMediaType; }

    /** 距桌面上次来拉数据的毫秒数；从未拉过返回 -1 */
    public long getLastPullAgoMs() {
        long t = lastPullAt;
        return t == 0L ? -1L : (System.currentTimeMillis() - t);
    }

    public boolean hasEmitter() { return emitter != null; }

    private MediaMsgBean freshBean() {
        MediaMsgBean b = null;
        if (provider != null) {
            try { b = provider.current(); } catch (Throwable ignored) {}
        }
        if (b == null) b = current;
        return b;
    }

    public void setControl(Control c) { this.control = c; }

    public synchronized void updateBean(MediaMsgBean bean) {
        this.current = bean;
    }

    public synchronized void updateLyric(String lyric) {
        this.currentLyric = lyric == null ? "" : lyric;
    }

    public synchronized boolean pushToDesktop() {        MediaMsgBean b = freshBean();
        if (emitter == null || b == null) return false;
        return sendData(emitter, mediaType, b);
    }

    /**
     * IEmitterInterface.sendMediaPlayMode(int, int) 事务码 6。
     * 桌面收到后只会弹一个 Toast（列表循环/单曲循环/随机播放），不改图标。
     */
    public synchronized boolean pushPlayMode(int mt, int mode) {
        if (emitter == null) return false;
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC_EMITTER);
            d.writeInt(mt);
            d.writeInt(mode);
            emitter.transact(6, d, r, 0);
            r.readException();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "回推模式失败: " + t);
            return false;
        } finally {
            r.recycle();
            d.recycle();
        }
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
            throws RemoteException {
        if (code == INTERFACE_TRANSACTION) {
            reply.writeString(DESC_CALLBACK);
            return true;
        }

        // 节流写日志：歌词查询会高频，其余每个 code 200ms 内只记一条。
        // 之前每个事务都同步写一次文件（Binder 线程里），既慢又制造海量垃圾。
        long now = System.currentTimeMillis();
        boolean wantLog = (code != TX_ON_GET_LYRIC) && (now - lastTxLogAt > 200);
        if (wantLog) {
            lastTxLogAt = now;
            log("tx code=" + code);
        }

        try {
            switch (code) {
                case TX_ON_GET_MEDIA_DATA: {
                    data.enforceInterface(DESC_CALLBACK);
                    int mt = data.readInt();
                    IBinder em = data.readStrongBinder();
                    lastPullAt = System.currentTimeMillis();
                    log("桌面拉取 onGetMediaData mt=" + mt);
                    if (em != null) {
                        synchronized (this) {
                            emitter = em;
                            desktopMediaType = mt;
                        }
                        MediaMsgBean fb = freshBean();
                        log("回推实时 bean ps=" + (fb == null ? -1 : fb.playStatus));
                        sendData(em, mt, fb);
                    }
                    break;
                }
                case TX_ON_CURRENT_SOURCE: {
                    data.enforceInterface(DESC_CALLBACK);
                    int mt = data.readInt();
                    IBinder em = data.readStrongBinder();
                    log("onCurrentPlayAudioSource mt=" + mt);
                    if (em != null) {
                        synchronized (this) { emitter = em; }
                    }
                    break;
                }
                case TX_ON_PLAY: {
                    data.enforceInterface(DESC_CALLBACK);
                    int mt = data.readInt();
                    log("桌面点播放 mt=" + mt);
                    if (control != null) control.onPlay();
                    break;
                }
                case TX_ON_PAUSE: {
                    data.enforceInterface(DESC_CALLBACK);
                    int mt = data.readInt();
                    log("桌面点暂停 mt=" + mt);
                    if (control != null) control.onPause();
                    break;
                }
                case TX_ON_PLAY_NEXT: {
                    data.enforceInterface(DESC_CALLBACK);
                    int mt = data.readInt();
                    log("桌面点下一首 mt=" + mt);
                    if (control != null) control.onNext();
                    break;
                }
                case TX_ON_LAST_SONG: {
                    data.enforceInterface(DESC_CALLBACK);
                    int mt = data.readInt();
                    log("桌面点上一首 mt=" + mt);
                    if (control != null) control.onPrev();
                    break;
                }
                case TX_ON_SEEK: {
                    data.enforceInterface(DESC_CALLBACK);
                    int mt = data.readInt();
                    int pos = data.readInt();
                    log("桌面拖动进度 mt=" + mt + " pos=" + pos);
                    if (control != null) control.onSeek(pos);
                    break;
                }
                case TX_ON_GET_LYRIC: {
                    data.enforceInterface(DESC_CALLBACK);
                    int mt = data.readInt();
                    String id = data.readString();
                    IBinder em = data.readStrongBinder();
                    if (em != null) sendLyric(em, mt, currentLyric);
                    break;
                }
                case TX_ON_FAVOR: {
                    data.enforceInterface(DESC_CALLBACK);
                    int mt = data.readInt();
                    String id = data.readString();
                    boolean favor = data.readInt() != 0;
                    IBinder em = data.readStrongBinder();
                    log("桌面点收藏 mt=" + mt + " id=" + id + " favor=" + favor);
                    if (control != null) control.onFavor(id, favor);
                    break;
                }
                case TX_ON_PLAY_MODE: {
                    // 注意：onPlayModeChanged(int mode, IEmitterInterface) 没有 mediaType 参数
                    data.enforceInterface(DESC_CALLBACK);
                    int mode = data.readInt();
                    IBinder em = data.readStrongBinder();
                    log("桌面切播放模式 mode=" + mode);
                    if (em != null) {
                        synchronized (this) { emitter = em; }
                    }
                    if (control != null) control.onPlayMode(mode);
                    break;
                }
                case TX_ON_FULLSCREEN: {
                    data.enforceInterface(DESC_CALLBACK);
                    int mt = data.readInt();
                    log("桌面全屏播放 mt=" + mt);
                    break;
                }
                default:
                    break;
            }
        } catch (Throwable t) {
            Log.e(TAG, "onTransact code=" + code + " err=" + t);
        }
        if (reply != null) reply.writeNoException();
        return true;
    }

    private static boolean sendData(IBinder emitter, int mt, MediaMsgBean bean) {
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC_EMITTER);
            d.writeInt(mt);
            if (bean != null) {
                d.writeInt(1);
                bean.writeToParcel(d, 0);
            } else {
                d.writeInt(0);
            }
            emitter.transact(TX_EMITTER_SEND_DATA, d, r, 0);
            r.readException();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "回推失败: " + t);
            return false;
        } finally {
            r.recycle();
            d.recycle();
        }
    }

    /** IEmitterInterface.sendLyric(int, String, String) 事务码 1 */
    private static void sendLyric(IBinder emitter, int mt, String lyric) {
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESC_EMITTER);
            d.writeInt(mt);
            d.writeString(lyric);
            d.writeString("");
            emitter.transact(1, d, r, 0);
            r.readException();
        } catch (Throwable t) {
            Log.e(TAG, "回推歌词失败: " + t);
        } finally {
            r.recycle();
            d.recycle();
        }
    }

    private static void log(String s) {
        Log.i(TAG, "[stub] " + s);
        if (appCtx != null) {
            LogFile.append(appCtx, "[stub] " + s);
        }
    }
}
