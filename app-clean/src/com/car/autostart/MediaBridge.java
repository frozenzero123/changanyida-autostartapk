package com.car.autostart;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Parcel;

/**
 * 通过 Binder 事务码调用讯飞桌面 MediaRemoteServices（已实车验证可行）。
 * 服务: com.iflytek.mediaservices.services.MediaRemoteServices
 * action: com.iflytek.autofly.launcher.widget.action
 */
public class MediaBridge {
    public static final String ACTION = "com.iflytek.autofly.launcher.widget.action";
    private static final String DESCRIPTOR =
            "com.iflytek.autofly.mediawidget.IMediaAidlInterface";

    // 事务码（来自 IMediaAidlInterface$Stub$Proxy 反编译，实车验证正确）
    private static final int TX_SEND_PLAY_AUDIO = 1;
    private static final int TX_SEND_PLAY_STATE = 7;
    private static final int TX_SEND_PROGRESS = 5;
    private static final int TX_REGISTER_CALLBACK = 6;

    private IBinder binder;
    private Context ctx;
    public volatile boolean bound = false;
    private android.os.Handler handler;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            binder = service;
            bound = true;
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            bound = false;
            binder = null;
            retryBind();
        }
    };

    private void retryBind() {
        if (handler != null) handler.postDelayed(new Runnable() {
            public void run() { bind(); }
        }, 3000);
    }

    public MediaBridge(Context c, android.os.Handler h) { ctx = c; handler = h; }

    public void bind() {
        Intent i = new Intent(ACTION);
        i.setPackage("com.iflytek.autofly.launcher");
        try {
            boolean ok = ctx.bindService(i, conn, Context.BIND_AUTO_CREATE);
            if (!ok) retryBind();
        } catch (Throwable t) {
            retryBind();
        }
    }

    public void unbind() {
        try { if (bound) ctx.unbindService(conn); } catch (Throwable ignored) {}
        bound = false;
    }

    public boolean sendSong(int mediaType, MediaMsgBean bean) {
        if (!bound || binder == null) return false;
        Parcel d = Parcel.obtain(); Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESCRIPTOR);
            d.writeInt(mediaType);
            d.writeInt(1);              // bean 非 null
            bean.writeToParcel(d, 0);
            binder.transact(TX_SEND_PLAY_AUDIO, d, r, 0);
            r.readException();
            return true;
        } catch (Throwable t) {
            return false;
        } finally { r.recycle(); d.recycle(); }
    }

    /**
     * 推一条"无歌"（bean=null）给桌面。
     * 服务端逻辑：bean==null → onPlayNoSong() + setCurrentMediaType(-1)，
     * 桌面会回到"暂无播放音频"。用于用户关掉桥接开关时清场。
     */
    public boolean sendNoSong(int mediaType) {
        if (!bound || binder == null) return false;
        Parcel d = Parcel.obtain();
        Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESCRIPTOR);
            d.writeInt(mediaType);
            d.writeInt(0);              // bean == null
            binder.transact(TX_SEND_PLAY_AUDIO, d, r, 0);
            r.readException();
            return true;
        } catch (Throwable t) {
            return false;
        } finally {
            r.recycle();
            d.recycle();
        }
    }

    public boolean sendState(int mediaType, int state) {
        if (!bound || binder == null) return false;
        Parcel d = Parcel.obtain(); Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESCRIPTOR);
            d.writeInt(mediaType);
            d.writeInt(state);
            binder.transact(TX_SEND_PLAY_STATE, d, r, 0);
            r.readException();
            return true;
        } catch (Throwable t) { return false; }
        finally { r.recycle(); d.recycle(); }
    }

    public boolean sendProgress(int mediaType, long pos, long dur) {
        if (!bound || binder == null) return false;
        Parcel d = Parcel.obtain(); Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESCRIPTOR);
            d.writeInt(mediaType);
            d.writeLong(pos);
            d.writeLong(dur);
            binder.transact(TX_SEND_PROGRESS, d, r, 0);
            r.readException();
            return true;
        } catch (Throwable t) { return false; }
        finally { r.recycle(); d.recycle(); }
    }

    /**
     * 把我们的回调注册到媒体服务指定 mediaType（事务码 6）。
     * 服务端会移除同 mediaType 的旧注册（酷我/mediagroup），并把 emitter 交给我们的 Stub。
     * 这样桌面 getIMediaAidlinterCallBack(mediaType) 拉到的就是我们。
     */
    public boolean registerCallback(int mediaType, IBinder callbackStub) {
        if (!bound || binder == null) return false;
        Parcel d = Parcel.obtain(); Parcel r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESCRIPTOR);
            d.writeInt(mediaType);
            d.writeStrongBinder(callbackStub);   // null = 注销该 mediaType
            binder.transact(TX_REGISTER_CALLBACK, d, r, 0);
            r.readException();
            return true;
        } catch (Throwable t) { return false; }
        finally { r.recycle(); d.recycle(); }
    }
}
