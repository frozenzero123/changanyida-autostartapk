package com.car.autostart;

import android.app.Notification;
import android.media.session.MediaSession;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

/**
 * 媒体通知监听（「通知使用权」）。
 *
 * 这一版只做观测，不改播放状态：
 *   1) 记录哪些播放器发了媒体通知、通知里有没有 MediaSession token；
 *   2) 为以后「通用音源」方案（拿 token 构造 MediaController）收集真实参数。
 *
 * 需要在 设置 → 通知使用权 里手动授予一次；没授予时本服务不会被系统拉起，不影响其他功能。
 */
public class MediaNotificationListener extends NotificationListenerService {

    private static final String TAG = "CarAutoStart";
    private String lastKey = "";
    private long lastAt = 0L;

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        LogFile.append(this, "[notif] 通知使用权已连接");
        Log.i(TAG, "notification listener connected");
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        try {
            if (sbn == null) {
                return;
            }
            Notification n = sbn.getNotification();
            if (n == null) {
                return;
            }
            Bundle ex = n.extras;
            if (ex == null) {
                return;
            }

            MediaSession.Token token =
                    (MediaSession.Token) ex.getParcelable(Notification.EXTRA_MEDIA_SESSION);
            CharSequence title = ex.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence text = ex.getCharSequence(Notification.EXTRA_TEXT);

            // 只关心媒体类：带 MediaSession token，或 category=transport
            boolean isMedia = token != null
                    || Notification.CATEGORY_TRANSPORT.equals(n.category);
            if (!isMedia) {
                return;
            }

            String pkg = sbn.getPackageName();
            String key = pkg + "|" + (title == null ? "" : title.toString());
            long now = System.currentTimeMillis();
            if (key.equals(lastKey) && now - lastAt < 5000L) {
                return;
            }
            lastKey = key;
            lastAt = now;

            LogFile.append(this, "[notif] pkg=" + pkg
                    + " token=" + (token != null ? "YES" : "no")
                    + " title=" + (title == null ? "" : title)
                    + " text=" + (text == null ? "" : text));
        } catch (Throwable t) {
            Log.e(TAG, "onNotificationPosted: " + t);
        }
    }
}
