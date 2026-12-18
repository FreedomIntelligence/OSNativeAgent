package org.mobileclaw.notifications;

import android.app.Notification;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import org.json.JSONArray;
import org.json.JSONObject;

/** Ordinary user-authorized Android notifications. No World/provider/GUI access. */
public final class PublicNotificationListener extends NotificationListenerService {
    static volatile PublicNotificationListener connected;

    @Override public void onListenerConnected() { connected = this; }
    @Override public void onListenerDisconnected() { connected = null; }

    @Override public void onNotificationPosted(StatusBarNotification sbn) {
        publish(sbn, "posted");
    }

    @Override public void onNotificationRemoved(StatusBarNotification sbn) {
        InboxStore.get(this).removed(sbn.getKey());
    }

    void snapshot() {
        for (StatusBarNotification sbn : getActiveNotifications()) publish(sbn, "current");
    }

    private void publish(StatusBarNotification sbn, String kind) {
        String pkg = sbn.getPackageName();
        // The Agent's own helper and the isolated competing Agent are not external inputs.
        if (pkg.equals(getPackageName()) || pkg.equals("com.wisewk.assistant")
                || pkg.equals("org.osnative.agent")) return;
        try {
            Notification n = sbn.getNotification();
            JSONObject event = new JSONObject()
                .put("package", pkg).put("key", sbn.getKey())
                .put("post_time_ms", sbn.getPostTime()).put("channel", n.getChannelId() == null ? "" : n.getChannelId())
                .put("group_summary", (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0);
            boolean truncated = false;
            String[] fields = {Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT};
            String[] names = {"title", "text", "big_text"};
            for (int i = 0; i < fields.length; i++) {
                CharSequence value = n.extras.getCharSequence(fields[i]);
                String text = value == null ? "" : value.toString();
                truncated |= text.length() > 8192;
                event.put(names[i], text.substring(0, Math.min(text.length(), 8192)));
            }
            JSONArray lines = new JSONArray();
            CharSequence[] values = n.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            if (values != null) {
                truncated |= values.length > 32;
                for (int i = 0; i < Math.min(values.length, 32); i++) {
                    String text = values[i] == null ? "" : values[i].toString();
                    truncated |= text.length() > 8192;
                    lines.put(text.substring(0, Math.min(text.length(), 8192)));
                }
            }
            event.put("text_lines", lines).put("truncated", truncated);
            InboxStore.get(this).append(event, kind);
        } catch (Exception e) { InboxStore.get(this).fail(e.toString()); }
    }
}
