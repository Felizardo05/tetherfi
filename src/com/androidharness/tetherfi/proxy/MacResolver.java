package com.androidharness.tetherfi.proxy;

import java.io.BufferedReader;
import java.io.FileReader;

/**
 * Best-effort IP -> MAC from /proc/net/arp (readable for the Wi-Fi Direct subnet
 * on stock Android; may be empty for other interfaces or with MAC randomization,
 * in which case Policy falls back to IP identity).
 */
public final class MacResolver {
    private MacResolver() {}

    public static String macForIp(String ip) {
        if (ip == null || ip.isEmpty()) return "";
        try {
            BufferedReader r = new BufferedReader(new FileReader("/proc/net/arp"));
            String line;
            while ((line = r.readLine()) != null) {
                String[] f = line.trim().split("\\s+");
                if (f.length >= 4 && ip.equals(f[0])) {
                    r.close();
                    String mac = f[3].toLowerCase();
                    return "00:00:00:00:00:00".equals(mac) ? "" : mac;
                }
            }
            r.close();
        } catch (Exception ignored) {}
        return "";
    }
}
