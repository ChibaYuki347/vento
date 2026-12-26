// SPDX-FileCopyrightText: 2026 The Vento Titan contributors
// SPDX-License-Identifier: GPL-3.0-or-later

package net.pgaskin.remotedesktop;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Named parts of a connection's desktop, such as where one application's window
 * is, to show without zooming to them by hand. In a file of their own, since
 * they are about a screen rather than about how to connect to it.
 */
final class SavedViews {

    private static final String TAG = "SavedViews";
    private static final String FILE = "views";

    /** @param area as {@code SessionView.visibleArea} gives it */
    record Saved(String name, float[] area) {
    }

    private SavedViews() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** @param display which of a KVM's computers, each with a desktop of its own */
    static String key(Connection c, int display) {
        return c.id() + "#" + Math.max(0, display);
    }

    static List<Saved> all(Context ctx, String key) {
        final List<Saved> out = new ArrayList<>();
        try {
            final JSONArray a = new JSONArray(prefs(ctx).getString(key, "[]"));
            for (int i = 0; i < a.length(); i++) {
                final JSONObject o = a.getJSONObject(i);
                out.add(new Saved(o.getString("name"), new float[]{
                        (float) o.getDouble("x"), (float) o.getDouble("y"),
                        (float) o.getDouble("w")}));
            }
        } catch (JSONException e) {
            Log.w(TAG, "reading views", e);
        }
        return out;
    }

    /** Adds one, in the place of any with the same name. */
    static void save(Context ctx, String key, Saved view) {
        final List<Saved> list = all(ctx, key);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).name().equals(view.name())) {
                list.set(i, view);
                write(ctx, key, list);
                return;
            }
        }
        list.add(view);
        write(ctx, key, list);
    }

    static void delete(Context ctx, String key, String name) {
        final List<Saved> list = all(ctx, key);
        list.removeIf(v -> v.name().equals(name));
        write(ctx, key, list);
    }

    /** All of a deleted connection's. */
    static void forget(Context ctx, String connectionId) {
        final SharedPreferences.Editor e = prefs(ctx).edit();
        for (String key : prefs(ctx).getAll().keySet()) {
            if (key.startsWith(connectionId + "#")) {
                e.remove(key);
            }
        }
        e.apply();
    }

    private static void write(Context ctx, String key, List<Saved> list) {
        final JSONArray a = new JSONArray();
        try {
            for (Saved v : list) {
                a.put(new JSONObject().put("name", v.name())
                        .put("x", v.area()[0]).put("y", v.area()[1]).put("w", v.area()[2]));
            }
        } catch (JSONException e) {
            Log.w(TAG, "writing views", e);
            return;
        }
        prefs(ctx).edit().putString(key, a.toString()).apply();
    }
}
