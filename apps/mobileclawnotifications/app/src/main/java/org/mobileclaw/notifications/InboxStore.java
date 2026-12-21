package org.mobileclaw.notifications;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.UUID;

final class InboxStore extends SQLiteOpenHelper {
    private static InboxStore instance;
    static synchronized InboxStore get(Context context) {
        if (instance == null) instance = new InboxStore(context.getApplicationContext());
        return instance;
    }
    private InboxStore(Context context) { super(context, "public-inbox.db", null, 2); }
    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT, body TEXT NOT NULL)");
        db.execSQL("CREATE TABLE meta (name TEXT PRIMARY KEY, value TEXT NOT NULL)");
        db.execSQL("CREATE TABLE fingerprints (name TEXT PRIMARY KEY, value TEXT NOT NULL)");
    }
    @Override public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
        if (oldV == 1 && newV == 2) {
            db.execSQL("CREATE TABLE fingerprints (name TEXT PRIMARY KEY, value TEXT NOT NULL)");
        } else throw new IllegalStateException("Inbox migration required");
    }
    private String meta(String key) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT value FROM meta WHERE name=?", new String[]{key})) {
            return c.moveToFirst() ? c.getString(0) : "";
        }
    }
    private void put(String key, String value) {
        ContentValues row = new ContentValues(); row.put("name", key); row.put("value", value);
        getWritableDatabase().insertWithOnConflict("meta", null, row, SQLiteDatabase.CONFLICT_REPLACE);
    }
    synchronized void begin() {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("events", null, null);
            db.delete("fingerprints", null, null);
            db.execSQL("DELETE FROM sqlite_sequence WHERE name='events'");
            put("epoch", UUID.randomUUID().toString()); put("error", "");
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        PublicNotificationListener listener = PublicNotificationListener.connected;
        if (listener == null) throw new IllegalStateException("Notification listener disconnected");
        listener.snapshot();
    }
    synchronized void removed(String key) {
        getWritableDatabase().delete("fingerprints", "name=?", new String[]{key});
    }
    synchronized void fail(String error) { put("error", error); }
    synchronized void append(JSONObject body, String kind) throws Exception {
        if (meta("epoch").isEmpty()) return;
        String key = body.getString("key"), fingerprint = body.toString();
        String previous = null;
        try (Cursor c = getReadableDatabase().rawQuery("SELECT value FROM fingerprints WHERE name=?", new String[]{key})) {
            if (c.moveToFirst()) previous = c.getString(0);
        }
        if (fingerprint.equals(previous)) return;
        long count = android.database.DatabaseUtils.queryNumEntries(getReadableDatabase(), "events");
        if (count >= 10000) { fail("Notification journal capacity exceeded"); return; }
        body.put("kind", previous != null ? "updated" : kind);
        body.put("received_at_ms", System.currentTimeMillis());
        ContentValues row = new ContentValues(); row.put("body", body.toString());
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.insertOrThrow("events", null, row);
            ContentValues seen = new ContentValues(); seen.put("name", key); seen.put("value", fingerprint);
            db.insertWithOnConflict("fingerprints", null, seen, SQLiteDatabase.CONFLICT_REPLACE);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
    }
    synchronized JSONObject read(long after) throws Exception {
        JSONArray events = new JSONArray();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT id, body FROM events WHERE id>? ORDER BY id LIMIT 64", new String[]{Long.toString(after)})) {
            while (c.moveToNext()) events.put(new JSONObject(c.getString(1)).put("sequence", c.getLong(0)));
        }
        return new JSONObject().put("protocol", "mobileclaw.public_notifications.v1")
            .put("epoch", meta("epoch")).put("connected", PublicNotificationListener.connected != null)
            .put("error", meta("error")).put("events", events);
    }
}
