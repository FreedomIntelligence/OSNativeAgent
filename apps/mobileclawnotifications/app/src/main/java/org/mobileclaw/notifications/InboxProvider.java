package org.mobileclaw.notifications;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.util.Base64;
import java.nio.charset.StandardCharsets;

/** Debug transport only. Collection itself has no shell or system privileges. */
public final class InboxProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }
    @Override public Bundle call(String method, String argument, Bundle extras) {
        int uid = Binder.getCallingUid();
        if (uid != 0 && uid != 2000 && uid != Process.myUid()) throw new SecurityException("Host transport only");
        try {
            InboxStore store = InboxStore.get(getContext());
            if (method.equals("begin")) store.begin();
            else if (method.equals("cancel_acceptance")) {
                // Test-fixture cleanup only; never exposed as an Agent tool.
                if (argument == null || !argument.matches("mobileclaw-acceptance-[0-9a-f]{12}-(one|two)"))
                    throw new IllegalArgumentException("Not an acceptance notification tag");
                PublicNotificationListener listener = PublicNotificationListener.connected;
                if (listener == null) throw new IllegalStateException("Listener disconnected");
                for (android.service.notification.StatusBarNotification sbn : listener.getActiveNotifications()) {
                    if (sbn.getPackageName().equals("com.android.shell") && argument.equals(sbn.getTag()))
                        listener.cancelNotification(sbn.getKey());
                }
                argument = "0";
            }
            else if (!method.equals("read")) throw new IllegalArgumentException("Unknown method");
            long after = argument == null ? 0 : Long.parseLong(argument);
            String json = store.read(after).toString();
            Bundle result = new Bundle();
            result.putString("data", Base64.encodeToString(json.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
            return result;
        } catch (Exception e) { throw new IllegalStateException("Notification inbox: " + e, e); }
    }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { throw new UnsupportedOperationException(); }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
