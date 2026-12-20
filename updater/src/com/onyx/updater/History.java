package com.onyx.updater;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Update history: one entry per install attempt, newest first. Kept in the
 * app's private storage under /data (files/history.json), so a factory
 * reset clears it.
 */
final class History {

    static final int MAX = 50;

    static class Item {
        long time;
        String from, to, tag, why;
        boolean ok;
    }

    private History() {}

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), "history.json");
    }

    static synchronized List<Item> load(Context ctx) {
        List<Item> out = new ArrayList<>();
        try (InputStream in = new FileInputStream(file(ctx))) {
            JSONArray a = new JSONArray(Updates.readAll(in));
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.getJSONObject(i);
                Item it = new Item();
                it.time = o.optLong("time");
                it.from = o.optString("from");
                it.to = o.optString("to");
                it.tag = o.optString("tag");
                it.ok = o.optBoolean("ok");
                it.why = o.optString("why");
                out.add(it);
            }
        } catch (Exception e) {
            // no history yet
        }
        return out;
    }

    static synchronized void add(Context ctx, String from, String to, String tag, boolean ok, String why) {
        List<Item> items = load(ctx);
        Item it = new Item();
        it.time = System.currentTimeMillis();
        it.from = from;
        it.to = to;
        it.tag = tag;
        it.ok = ok;
        it.why = why;
        items.add(0, it);
        JSONArray a = new JSONArray();
        try {
            for (int i = 0; i < Math.min(items.size(), MAX); i++) {
                Item x = items.get(i);
                a.put(new JSONObject().put("time", x.time).put("from", x.from).put("to", x.to)
                        .put("tag", x.tag).put("ok", x.ok).put("why", x.why));
            }
            File tmp = new File(ctx.getFilesDir(), "history.json.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(a.toString(1).getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            tmp.renameTo(file(ctx));
        } catch (Exception e) {
            Log.w(Updates.TAG, "couldn't save the update history", e);
        }
    }
}
