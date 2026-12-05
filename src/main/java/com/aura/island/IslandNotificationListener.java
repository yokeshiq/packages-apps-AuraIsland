package com.aura.island;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.os.Bundle;
import android.os.Parcelable;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;

import java.util.HashSet;
import java.util.Set;

public class IslandNotificationListener extends NotificationListenerService {

    public interface Callback {
        void onAppMessage(String pkg, String sender, String message,
                PendingIntent contentIntent, int count);
        void onAppMessageRemoved(String pkg, int remainingCount);
        default void onLyricUpdate(String pkg, String lyric) {}
    }

    private static volatile Callback sCallback;

    public static void setCallback(Callback cb) {
        sCallback = cb;
    }

    public static void ensureEnabled(Context context) {
        try {
            final ComponentName cn = new ComponentName(context, IslandNotificationListener.class);
            final android.app.NotificationManager nm =
                    context.getSystemService(android.app.NotificationManager.class);
            if (nm != null && !nm.isNotificationListenerAccessGranted(cn)) {
                nm.setNotificationListenerAccessGranted(cn, true, false);
            }
        } catch (Throwable t) {
            android.util.Log.w("AuraIsland", "grant notification listener failed", t);
        }
    }

    public static boolean isPackageAllowed(Context context, String pkg) {
        if (TextUtils.isEmpty(pkg)) return false;
        if (Settings.Global.getInt(context.getContentResolver(), "aura_island_on", 1) == 0) return false;
        if (Settings.Global.getInt(context.getContentResolver(), "aura_island_notif", 1) == 0) return false;
        final String raw = Settings.Global.getString(
                context.getContentResolver(), "aura_island_notif_apps");
        if (TextUtils.isEmpty(raw)) return false;
        for (String item : raw.split(",")) {
            if (pkg.equals(item.trim())) return true;
        }
        return false;
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) return;
        final Notification n = sbn.getNotification();
        if (n == null) return;

        final String pkg = sbn.getPackageName();
        // 兼容魅族状态栏歌词标准协议 (FLAG_ALWAYS_SHOW_TICKER = 0x01000000) 与常驻歌词通知
        final boolean isMeizuLyric = (n.flags & 0x01000000) != 0;
        if (isMeizuLyric || sbn.isOngoing()) {
            if (!isLyricAppAllowed(this, pkg)) {
                if (isMeizuLyric || sbn.isOngoing()) return;
            }
            final CharSequence ticker = n.tickerText;
            if (!TextUtils.isEmpty(ticker)) {
                final String lyric = ticker.toString().trim();
                if (!lyric.isEmpty() && sCallback != null) {
                    sCallback.onLyricUpdate(pkg, lyric);
                }
            }
            if (isMeizuLyric || sbn.isOngoing()) return;
        }
        if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        android.util.Log.i("AuraIsland", "notif posted pkg=" + pkg + " allowed=" + isPackageAllowed(this, pkg));
        if (!isPackageAllowed(this, pkg)) return;

        final Bundle extras = n.extras;
        if (extras == null) return;

        String title = charSeq(extras.getCharSequence(Notification.EXTRA_TITLE));
        String text = charSeq(extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
        if (TextUtils.isEmpty(text)) {
            text = charSeq(extras.getCharSequence(Notification.EXTRA_TEXT));
        }

        // 兼容微信 / QQ MessagingStyle 联系人与消息提取
        if (n.isStyle(Notification.MessagingStyle.class)) {
            final Parcelable[] msgs = extras.getParcelableArray(Notification.EXTRA_MESSAGES);
            if (msgs != null && msgs.length > 0) {
                var parsed = Notification.MessagingStyle.Message.getMessagesFromBundleArray(msgs);
                if (!parsed.isEmpty()) {
                    var last = parsed.get(parsed.size() - 1);
                    if (last.getSenderPerson() != null && !TextUtils.isEmpty(last.getSenderPerson().getName())) {
                        title = last.getSenderPerson().getName().toString();
                    }
                    if (!TextUtils.isEmpty(last.getText())) {
                        text = last.getText().toString();
                    }
                }
            }
        }

        if (TextUtils.isEmpty(title) && TextUtils.isEmpty(text)) return;
        if (TextUtils.isEmpty(title)) {
            try {
                title = getPackageManager().getApplicationLabel(
                        getPackageManager().getApplicationInfo(pkg, 0)).toString();
            } catch (Throwable ignored) {
                title = pkg;
            }
        }
        if (TextUtils.isEmpty(text)) text = "发来一条新消息";

        int count = countPackageMessages(pkg, n);
        final Callback cb = sCallback;
        android.util.Log.i("AuraIsland", "show island msg pkg=" + pkg + " title=" + title
                + " count=" + count + " cb=" + (cb != null));
        if (cb != null) {
            cb.onAppMessage(pkg, title, text, n.contentIntent, count);
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn != null && sCallback != null) {
            final String pkg = sbn.getPackageName();
            if (sbn.isOngoing()) {
                sCallback.onLyricUpdate(pkg, "");
                return;
            }
            final int rem = countPackageMessages(pkg, null);
            sCallback.onAppMessageRemoved(pkg, rem);
        }
    }

    private int countPackageMessages(String pkg, Notification latest) {
        int total = 0;
        try {
            final StatusBarNotification[] active = getActiveNotifications();
            if (active != null) {
                for (StatusBarNotification item : active) {
                    if (item == null || item.isOngoing() || !pkg.equals(item.getPackageName())) {
                        continue;
                    }
                    final Notification notif = item.getNotification();
                    if (notif == null || (notif.flags & Notification.FLAG_GROUP_SUMMARY) != 0) {
                        continue;
                    }
                    int itemCount = Math.max(1, notif.number);
                    if (notif.isStyle(Notification.MessagingStyle.class) && notif.extras != null) {
                        final Parcelable[] msgs = notif.extras.getParcelableArray(Notification.EXTRA_MESSAGES);
                        if (msgs != null && msgs.length > itemCount) {
                            itemCount = msgs.length;
                        }
                    }
                    total += itemCount;
                }
            }
        } catch (Throwable ignored) {
        }
        if (latest != null && total == 0) {
            total = Math.max(1, latest.number);
            if (latest.isStyle(Notification.MessagingStyle.class) && latest.extras != null) {
                final Parcelable[] msgs = latest.extras.getParcelableArray(Notification.EXTRA_MESSAGES);
                if (msgs != null && msgs.length > total) {
                    total = msgs.length;
                }
            }
        }
        return total;
    }

    private static String charSeq(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }

    public static boolean isLyricAppAllowed(android.content.Context context, String pkg) {
        if (context == null || pkg == null || pkg.isEmpty()) return false;
        final String raw = Settings.Global.getString(
                context.getContentResolver(), "aura_island_lyric_apps");
        if (raw == null || raw.trim().isEmpty()) return false;
        for (String item : raw.split(",")) {
            if (pkg.equals(item.trim())) return true;
        }
        return false;
    }
}
