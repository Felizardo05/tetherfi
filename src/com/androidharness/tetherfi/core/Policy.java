package com.androidharness.tetherfi.core;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Zero-trust policy engine. Pure Java (no Android deps) so logic is host-testable.
 *
 * Mandatory evaluation order for every proxy connection:
 *   1. IP/MAC ban
 *   2. Global kill-switch, or outside allowed schedule window
 *   3. Unapproved device (new devices start PENDING = blocked)
 *   4. Domain blocklist (LAN guard)
 *   5. Daily data quota exhausted
 *   6. Approved, with per-client throttle
 */
public final class Policy {

    public enum Status { PENDING, APPROVED, BLOCKED, BANNED }
    public enum Result { BANNED, KILL_SWITCH, UNAPPROVED, DOMAIN_BLOCKED, QUOTA_EXCEEDED, APPROVED }

    public static final class Client {
        public String id;            // MAC if known, else IP
        public String ip = "";
        public String mac = "";
        public Status status = Status.PENDING;
        public long dayBytes = 0;
        public String dayKey = "";   // yyyyMMdd the counter belongs to
        public long quotaMb = 0;     // 0 = unlimited (per day)
        public int throttleKbps = 0; // 0 = unlimited
        public long lastSeen = 0;
        public String banReason = "";

        public Client() {}
        public Client(String id) { this.id = id; }
    }

    public static final class Settings {
        public boolean killSwitch = false;
        public int scheduleStartHour = -1; // -1 = schedule disabled
        public int scheduleEndHour = -1;
        public Set<String> blockedDomains = new HashSet<String>();
    }

    public final Map<String, Client> clients = new HashMap<String, Client>();
    public final Settings settings = new Settings();
    public final List<String> log = new ArrayList<String>();

    public static String clientId(String ip, String mac) {
        if (mac != null && !mac.isEmpty() && !"02:00:00:00:00:00".equalsIgnoreCase(mac)) {
            return mac.toLowerCase(Locale.US);
        }
        return ip == null ? "unknown" : ip;
    }

    public Client getOrCreate(String ip, String mac) {
        String id = clientId(ip, mac);
        Client c = clients.get(id);
        if (c == null) {
            c = new Client(id);
            c.ip = ip == null ? "" : ip;
            c.mac = mac == null ? "" : mac;
            // Zero-trust default: PENDING, no internet until user approves.
            clients.put(id, c);
            addLog("NEW DEVICE " + id + " PENDING approval");
        }
        if (ip != null && !ip.isEmpty()) c.ip = ip;
        if (mac != null && !mac.isEmpty()) c.mac = mac;
        c.lastSeen = System.currentTimeMillis();
        return c;
    }

    public Client find(String ip, String mac) {
        return clients.get(clientId(ip, mac));
    }

    public static String todayKey() {
        Calendar cal = Calendar.getInstance();
        return String.format(Locale.US, "%04d%02d%02d",
            cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH));
    }

    private Result out(Client c, Result r, String reason) {
        addLog(r.name() + " " + (c == null ? "?" : c.id) + " " + reason);
        return r;
    }

    public boolean isOutsideSchedule() {
        if (settings.scheduleStartHour < 0 || settings.scheduleEndHour < 0) return false;
        int h = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        int s = settings.scheduleStartHour, e = settings.scheduleEndHour;
        if (s <= e) return h < s || h >= e;
        return h >= e && h < s; // window wraps midnight
    }

    public boolean isDomainBlocked(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.US).trim();
        for (String d : settings.blockedDomains) {
            String p = d.toLowerCase(Locale.US).trim();
            if (!p.isEmpty() && (h.equals(p) || h.endsWith("." + p))) return true;
        }
        return false;
    }

    /** Evaluate one connection in strict order. Creates the client (PENDING) if new. */
    public Result evaluate(String ip, String mac, String targetHost) {
        Client c = getOrCreate(ip, mac);
        // Lazy daily-quota reset.
        String today = todayKey();
        if (!today.equals(c.dayKey)) { c.dayKey = today; c.dayBytes = 0; }

        // 1. Ban
        if (c.status == Status.BANNED) return out(c, Result.BANNED, c.banReason);
        // 2. Kill-switch / schedule
        if (settings.killSwitch) return out(c, Result.KILL_SWITCH, "kill-switch active");
        if (isOutsideSchedule()) return out(c, Result.KILL_SWITCH, "outside allowed schedule");
        // 3. Approval (zero-trust)
        if (c.status == Status.PENDING) return out(c, Result.UNAPPROVED, "awaiting approval");
        if (c.status == Status.BLOCKED) return out(c, Result.BANNED, "manually blocked");
        // 4. Domain / LAN guard
        if (isDomainBlocked(targetHost)) return out(c, Result.DOMAIN_BLOCKED, "blocked domain " + targetHost);
        // 5. Quota
        if (c.quotaMb > 0 && c.dayBytes >= c.quotaMb * 1024L * 1024L) {
            return out(c, Result.QUOTA_EXCEEDED, "daily quota " + c.quotaMb + "MB exhausted");
        }
        // 6. Approved
        addLog("APPROVED " + c.id + " throttle=" + c.throttleKbps + "kbps");
        return Result.APPROVED;
    }

    public void recordBytes(Client c, long bytes) {
        if (c == null || bytes <= 0) return;
        String today = todayKey();
        if (!today.equals(c.dayKey)) { c.dayKey = today; c.dayBytes = 0; }
        c.dayBytes += bytes;
        c.lastSeen = System.currentTimeMillis();
    }

    public void setStatus(Client c, Status s, String reason) {
        if (c == null) return;
        c.status = s;
        c.banReason = (s == Status.BANNED && reason != null) ? reason : "";
        addLog("STATUS " + c.id + " -> " + s + (reason == null || reason.isEmpty() ? "" : " (" + reason + ")"));
    }

    public void addLog(String line) {
        log.add(System.currentTimeMillis() + " " + line);
        while (log.size() > 500) log.remove(0);
    }
}
