package com.car.autostart;

import android.os.Parcel;
import android.os.Parcelable;

/**
 * 与桌面 com.iflytek.autofly.mediawidget.entity.MediaMsgBean 逐字段对齐。
 * 字段顺序来自 launcher.apk classes3.dex 的 writeToParcel 反编译，
 * 跨进程传输必须严格一致，否则桌面读到错位数据。
 */
public class MediaMsgBean implements Parcelable {

    public String title;
    public String author;
    public boolean isFavor;
    public int PlayMode;
    public boolean isSubscribe;
    public float speed;
    public String customJson;
    public String id;
    public String coverUrl;
    public int playStatus;
    public boolean isKwRadio;
    public String AlbumId;
    public boolean isFirstSong;
    public boolean isLastSong;
    public int defaultTotalProgress;
    public int defaultCurrentProgress;

    public MediaMsgBean() {}

    protected MediaMsgBean(Parcel p) {
        title = p.readString();
        author = p.readString();
        isFavor = p.readByte() != 0;
        PlayMode = p.readInt();
        isSubscribe = p.readByte() != 0;
        speed = p.readFloat();
        customJson = p.readString();
        id = p.readString();
        coverUrl = p.readString();
        playStatus = p.readInt();
        // Parcel.writeBoolean/readBoolean (API 29+) 在本机 API 28 android.jar 不可用；
        // 其字节表示就是 int(0/1)，用 readInt 完全等价，跨进程兼容桌面端。
        isKwRadio = p.readInt() != 0;
        AlbumId = p.readString();
        isFirstSong = p.readInt() != 0;
        isLastSong = p.readInt() != 0;
        defaultTotalProgress = p.readInt();
        defaultCurrentProgress = p.readInt();
    }

    @Override
    public void writeToParcel(Parcel p, int flags) {
        p.writeString(title);
        p.writeString(author);
        p.writeByte((byte) (isFavor ? 1 : 0));
        p.writeInt(PlayMode);
        p.writeByte((byte) (isSubscribe ? 1 : 0));
        p.writeFloat(speed);
        p.writeString(customJson);
        p.writeString(id);
        p.writeString(coverUrl);
        p.writeInt(playStatus);
        // 等价于桌面端的 writeBoolean：Parcel 中 boolean 存为 int(0/1)
        p.writeInt(isKwRadio ? 1 : 0);
        p.writeString(AlbumId);
        p.writeInt(isFirstSong ? 1 : 0);
        p.writeInt(isLastSong ? 1 : 0);
        p.writeInt(defaultTotalProgress);
        p.writeInt(defaultCurrentProgress);
    }

    @Override
    public int describeContents() { return 0; }

    public static final Creator<MediaMsgBean> CREATOR = new Creator<MediaMsgBean>() {
        public MediaMsgBean createFromParcel(Parcel p) { return new MediaMsgBean(p); }
        public MediaMsgBean[] newArray(int size) { return new MediaMsgBean[size]; }
    };

    @Override
    public String toString() {
        return "title=" + title + " author=" + author + " status=" + playStatus
                + " cover=" + coverUrl + " pos=" + defaultCurrentProgress
                + "/" + defaultTotalProgress;
    }
}
