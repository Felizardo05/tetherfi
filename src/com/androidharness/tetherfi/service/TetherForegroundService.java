package com.androidharness.tetherfi.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.p2p.WifiP2pDevice;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import com.androidharness.tetherfi.core.Policy;
import com.androidharness.tetherfi.core.Store;
import com.androidharness.tetherfi.main.MainActivity;
import com.androidharness.tetherfi.proxy.HttpProxyServer;
import com.androidharness.tetherfi.proxy.Socks5Server;
import com.androidharness.tetherfi.wifi.WifiDirectManager;

import java.util.Collection;

/** Single foreground service wiring: Wi-Fi Direct group + HTTP/SOCKS proxies + policy.
 *  Kill-switch is state in Policy (persisted), checked on every connection - no
 *  separate service needed. */
public final class TetherForegroundService extends Service implements
        HttpProxyServer.Listener, Socks5Server.Listener, WifiDirectManager.Listener {

    public static final String ACTION_START = "com.androidharness.tetherfi.START";
    public static final String ACTION_STOP = "com.androidharness.tetherfi.STOP";
    public static final String EXTRA_SSID = "ssid";
    public static final String EXTRA_PASS = "pass";
    public static final String EXTRA_BAND = "band";

    private static final String CHANNEL = "tetherfi_main";
    private static final int NOTIFICATION_ID = 42;
    private static final String TAG = "TetherFiSvc";

    private static TetherForegroundService instance;
    private Store store;
    private Policy policy;
    private HttpProxyServer httpProxy;
    private Socks5Server socks5;
    private WifiDirectManager wifi;
    private String ssid = "TetherFi";
    private String passphrase = "";
    private int bandMHz = 0;
    private String groupInfo = "Wi-Fi Direct: not formed";

    public static TetherForegroundService getInstance() { return instance; }

    public Policy policy() { return policy; }
    public Store store() { return store; }
    public boolean isRunning() { return httpProxy != null && httpProxy.isRunning(); }
    public int httpPort() { return httpProxy == null ? -1 : httpProxy.port; }
    public int socksPort() { return socks5 == null ? -1 : socks5.port; }
    public String groupInfo() { return groupInfo; }
    public String serviceIp() { return wifi == null ? "" : wifi.serviceIp(); }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        store = new Store(this);
        policy = store.loadPolicy();
        httpProxy = new HttpProxyServer(policy, store, this);
        socks5 = new Socks5Server(policy, store, this);
        wifi = new WifiDirectManager(this, this);
        createChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            shutdown();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null) {
            String s = intent.getStringExtra(EXTRA_SSID);
            if (s != null && !s.isEmpty()) ssid = s;
            String p = intent.getStringExtra(EXTRA_PASS);
            if (p != null) passphrase = p;
            bandMHz = intent.getIntExtra(EXTRA_BAND, 0);
        }
        startForegroundCompat(buildNotification());
        if (!httpProxy.isRunning()) httpProxy.start(8080);
        if (!socks5.isRunning()) socks5.start(1080);
        wifi.createGroup(ssid, passphrase, bandMHz);
        return START_STICKY;
    }

    private void shutdown() {
        if (httpProxy != null) httpProxy.stop();
        if (socks5 != null) socks5.stop();
        if (wifi != null) { wifi.removeGroup(); wifi.unregister(); }
        if (store != null && policy != null) store.save(policy);
        if (policy != null) policy.addLog("Service stopped");
    }

    @Override public void onDestroy() {
        shutdown();
        instance = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    // --- Listener callbacks (refresh the persistent notification only) ---

    public void onChanged() { updateNotification(); }

    public void onGroupFormed(String ssid, String passphrase, int band) {
        this.ssid = ssid == null || ssid.isEmpty() ? this.ssid : ssid;
        this.passphrase = passphrase == null ? "" : passphrase;
        String ip = serviceIp();
        groupInfo = "Wi-Fi Direct ON  SSID='" + this.ssid + "'  pass='" + this.passphrase
            + "'  proxy host " + (ip.isEmpty() ? "192.168.49.1" : ip);
        if (policy != null) policy.addLog("Group formed " + this.ssid);
        if (store != null && policy != null) store.save(policy);
        updateNotification();
        Log.i(TAG, groupInfo);
    }

    public void onPeers(Collection<WifiP2pDevice> peers) { updateNotification(); }

    public void onError(String message) {
        groupInfo = "Wi-Fi Direct error: " + message;
        if (policy != null) policy.addLog(groupInfo);
        updateNotification();
    }

    // --- Notification plumbing ---

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(
                    CHANNEL, "TetherFi sharing", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Wi-Fi sharing service status");
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification() {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
            new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        String text;
        if (policy != null && policy.settings.killSwitch) {
            text = "Kill-switch ON - all client traffic blocked";
        } else {
            int pending = 0;
            if (policy != null) {
                for (Policy.Client c : policy.clients.values()) {
                    if (c.status == Policy.Status.PENDING) pending++;
                }
            }
            text = "HTTP :" + httpPort() + "  SOCKS5 :" + socksPort()
                + (pending > 0 ? "  -  " + pending + " device(s) awaiting approval" : "");
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CHANNEL)
            : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("TetherFi sharing")
            .setContentText(text)
            .setContentIntent(pi)
            .setOngoing(true)
            .build();
    }

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }
    }

    private void updateNotification() {
        if (httpProxy == null) return; // service not fully created yet
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIFICATION_ID, buildNotification());
    }
}
