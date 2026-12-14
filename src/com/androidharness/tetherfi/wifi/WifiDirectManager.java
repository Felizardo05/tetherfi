package com.androidharness.tetherfi.wifi;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pDeviceList;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.Collection;

/**
 * Wi-Fi Direct group-owner setup (the "hotspot" clients join).
 *
 * Android constraints (documented, unavoidable without root):
 *  - API 29+ WifiP2pConfig.Builder can set SSID/passphrase/bandwidth.
 *  - Below API 29 the SSID/passphrase are system-generated; we can only read them
 *    back via requestGroupInfo(). Band forcing is not exposed at all on many ROMs:
 *    setGroupOperatingBandwidth is a hint, firmware may ignore it.
 *  - Android 12+/13 + location / NEARBY_WIFI_DEVICES permission required.
 *  - Once the group forms, DHCP is provided by the framework; clients get
 *    192.168.49.x and reach our proxy on this host's group IP (192.168.49.1).
 */
public final class WifiDirectManager implements WifiP2pManager.ConnectionInfoListener,
        WifiP2pManager.GroupInfoListener, WifiP2pManager.PeerListListener {

    public interface Listener {
        void onGroupFormed(String ssid, String passphrase, int bandMHz);
        void onPeers(Collection<WifiP2pDevice> peers);
        void onError(String message);
    }

    private final Context ctx;
    private final Listener listener;
    private final WifiP2pManager manager;
    private final WifiP2pManager.Channel channel;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private BroadcastReceiver receiver;
    private String serviceIp = "";

    public WifiDirectManager(Context ctx, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.listener = listener;
        manager = (WifiP2pManager) ctx.getSystemService(Context.WIFI_P2P_SERVICE);
        channel = manager.initialize(ctx, Looper.getMainLooper(), null);
    }

    public void register() {
        if (receiver != null || manager == null) return;
        receiver = new BroadcastReceiver() {
            public void onReceive(Context c, Intent i) {
                String a = i.getAction();
                if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(a)) {
                    manager.requestConnectionInfo(channel, WifiDirectManager.this);
                    manager.requestGroupInfo(channel, WifiDirectManager.this);
                } else if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(a)) {
                    manager.requestPeers(channel, WifiDirectManager.this);
                } else if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(a)) {
                    int s = i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1);
                    if (s != WifiP2pManager.WIFI_P2P_STATE_ENABLED && listener != null) {
                        listener.onError("Wi-Fi P2P disabled in system settings");
                    }
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        f.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        ctx.registerReceiver(receiver, f);
    }

    public void unregister() {
        if (receiver != null) { try { ctx.unregisterReceiver(receiver); } catch (Exception ignored) {} receiver = null; }
    }

    /**
     * Form a group. bandMHz: 0=auto, 2400, 5000 (hint only, API 29+).
     * On failure falls back to plain createGroup().
     */
    public void createGroup(final String ssid, final String passphrase, final int bandMHz) {
        if (manager == null) { if (listener != null) listener.onError("WifiP2pManager unavailable"); return; }
        register();
        WifiP2pManager.ActionListener done = new WifiP2pManager.ActionListener() {
            public void onSuccess() {
                handler.postDelayed(new Runnable() {
                    public void run() { manager.requestGroupInfo(channel, WifiDirectManager.this); }
                }, 1500);
            }
            public void onFailure(int reason) {
                // BUSY (common if a stale group exists): remove then retry once, plain.
                manager.removeGroup(channel, new WifiP2pManager.ActionListener() {
                    public void onSuccess() { manager.createGroup(channel, this); }
                    public void onFailure(int r2) { createGroupPlain(); }
                });
            }
        };
        boolean built = false;
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                WifiP2pConfig.Builder b = new WifiP2pConfig.Builder();
                if (bandMHz == 2400) b.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ);
                else if (bandMHz == 5000) b.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ);
                else b.setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_AUTO);
                if (ssid != null && !ssid.isEmpty()) b.setNetworkName(ssid);
                if (passphrase != null && passphrase.length() >= 8) b.setPassphrase(passphrase);
                manager.createGroup(channel, b.build(), done);
                built = true;
            } catch (Exception ignored) { built = false; }
        }
        if (!built) manager.createGroup(channel, done);
    }

    private void createGroupPlain() {
        manager.createGroup(channel, new WifiP2pManager.ActionListener() {
            public void onSuccess() { manager.requestGroupInfo(channel, WifiDirectManager.this); }
            public void onFailure(int reason) {
                if (listener != null) listener.onError("createGroup failed, reason=" + reason);
            }
        });
    }

    public void removeGroup() {
        if (manager != null) manager.removeGroup(channel, null);
    }

    public void discoverPeers() {
        if (manager != null) manager.discoverPeers(channel, null);
    }

    public String serviceIp() { return serviceIp; }

    // --- Callbacks ---

    public void onConnectionInfoAvailable(WifiP2pInfo info) {
        if (info.groupFormed && info.groupOwnerAddress != null) {
            serviceIp = info.groupOwnerAddress.getHostAddress();
        }
        manager.requestGroupInfo(channel, this);
    }

    public void onGroupInfoAvailable(WifiP2pGroup group) {
        if (group != null && group.isGroupOwner()) {
            String station = "";
            try {
                java.lang.reflect.Method m = group.getClass().getMethod("getFrequency");
                Object v = m.invoke(group);
                if (v instanceof Integer) {
                    int f = ((Integer) v).intValue();
                    station = f >= 4900 ? "5GHz" : (f > 0 ? "2.4GHz" : "auto");
                }
            } catch (Exception ignored) {}
            if (listener != null) listener.onGroupFormed(
                group.getNetworkName() == null ? "" : group.getNetworkName(),
                group.getPassphrase() == null ? "" : group.getPassphrase(), 0);
            if (serviceIp.isEmpty()) serviceIp = "192.168.49.1";
        }
    }

    public void onPeersAvailable(WifiP2pDeviceList peers) {
        if (listener != null && peers != null) listener.onPeers(peers.getDeviceList());
    }
}
