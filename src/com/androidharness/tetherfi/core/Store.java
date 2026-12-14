package com.androidharness.tetherfi.core;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Persistence via SharedPreferences + JSON.
 * shortcut: no Room/SQLite (avoids AndroidX + annotation processing on the
 * Gradle-less route); upgrade to Room if client count grows past a few hundred.
 */
public final class Store {

    private static final String PREFS = "tetherfi";
    private final SharedPreferences sp;

    public Store(Context ctx) {
        sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public SharedPreferences prefs() { return sp; }

    public synchronized void save(Policy p) {
        try {
            JSONArray arr = new JSONArray();
            for (Policy.Client c : p.clients.values()) {
                JSONObject o = new JSONObject();
                o.put("id", c.id); o.put("ip", c.ip); o.put("mac", c.mac);
                o.put("status", c.status.name());
                o.put("dayBytes", c.dayBytes); o.put("dayKey", c.dayKey);
                o.put("quotaMb", c.quotaMb); o.put("throttleKbps", c.throttleKbps);
                o.put("lastSeen", c.lastSeen); o.put("banReason", c.banReason);
                arr.put(o);
            }
            JSONArray dom = new JSONArray();
            for (String d : p.settings.blockedDomains) dom.put(d);
            JSONArray logs = new JSONArray();
            for (String l : p.log) logs.put(l);

            sp.edit()
                .putString("clients", arr.toString())
                .putString("blockedDomains", dom.toString())
                .putString("log", logs.toString())
                .putBoolean("killSwitch", p.settings.killSwitch)
                .putInt("schedStart", p.settings.scheduleStartHour)
                .putInt("schedEnd", p.settings.scheduleEndHour)
                .apply();
        } catch (Exception ignored) { /* best-effort persistence */ }
    }

    public synchronized Policy loadPolicy() {
        Policy p = new Policy();
        p.settings.killSwitch = sp.getBoolean("killSwitch", false);
        p.settings.scheduleStartHour = sp.getInt("schedStart", -1);
        p.settings.scheduleEndHour = sp.getInt("schedEnd", -1);
        try {
            JSONArray dom = new JSONArray(sp.getString("blockedDomains", "[]"));
            for (int i = 0; i < dom.length(); i++) p.settings.blockedDomains.add(dom.optString(i));
            JSONArray logs = new JSONArray(sp.getString("log", "[]"));
            for (int i = 0; i < logs.length(); i++) p.log.add(logs.optString(i));
            JSONArray arr = new JSONArray(sp.getString("clients", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                Policy.Client c = new Policy.Client(o.optString("id"));
                c.ip = o.optString("ip"); c.mac = o.optString("mac");
                try { c.status = Policy.Status.valueOf(o.optString("status", "PENDING")); }
                catch (Exception e) { c.status = Policy.Status.PENDING; }
                c.dayBytes = o.optLong("dayBytes");
                c.dayKey = o.optString("dayKey");
                c.quotaMb = o.optLong("quotaMb");
                c.throttleKbps = o.optInt("throttleKbps");
                c.lastSeen = o.optLong("lastSeen");
                c.banReason = o.optString("banReason");
                if (c.id != null && !c.id.isEmpty()) p.clients.put(c.id, c);
            }
        } catch (Exception ignored) { /* start empty on corrupt storage */ }
        return p;
    }
}
