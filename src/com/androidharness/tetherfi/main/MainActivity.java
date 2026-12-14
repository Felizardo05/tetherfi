package com.androidharness.tetherfi.main;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.androidharness.tetherfi.core.Policy;
import com.androidharness.tetherfi.core.Store;
import com.androidharness.tetherfi.service.TetherForegroundService;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Dashboard: start/stop, kill-switch, device approvals, domain blocklist, logs. */
public final class MainActivity extends Activity {

    private TextView status;
    private TextView logsView;
    private LinearLayout devices;
    private CheckBox killSwitch;
    private CheckBox autoStart;
    private EditText ssidInput;
    private EditText passInput;
    private EditText domainInput;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        public void run() { refresh(); handler.postDelayed(this, 2000); }
    };

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        requestPermissionsIfNeeded();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("TetherFi - zero-trust Wi-Fi sharing");
        title.setTextSize(20);
        root.addView(title);

        status = new TextView(this);
        status.setTextSize(13);
        root.addView(status);

        ssidInput = new EditText(this); ssidInput.setHint("Hotspot name (SSID)"); root.addView(ssidInput);
        passInput = new EditText(this); passInput.setHint("Password (min 8 chars, empty = open)"); root.addView(passInput);

        LinearLayout row = new LinearLayout(this);
        Button start = new Button(this); start.setText("Start sharing");
        start.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { startServiceIntent(); }
        });
        Button stop = new Button(this); stop.setText("Stop");
        stop.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startService(new Intent(MainActivity.this, TetherForegroundService.class)
                    .setAction(TetherForegroundService.ACTION_STOP));
                refresh();
            }
        });
        row.addView(start); row.addView(stop); root.addView(row);

        killSwitch = new CheckBox(this);
        killSwitch.setText("Kill-switch (block ALL client traffic)");
        killSwitch.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Policy p = policyOrNull();
                if (p == null) { Toast.makeText(MainActivity.this, "Start sharing first", Toast.LENGTH_SHORT).show(); killSwitch.setChecked(false); return; }
                p.settings.killSwitch = killSwitch.isChecked();
                p.addLog(killSwitch.isChecked() ? "Kill-switch ON" : "Kill-switch OFF");
                save(p);
                refresh();
            }
        });
        root.addView(killSwitch);

        autoStart = new CheckBox(this);
        autoStart.setText("Auto-start after reboot");
        autoStart.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                new Store(MainActivity.this).prefs().edit()
                    .putBoolean("autostart", autoStart.isChecked()).apply();
            }
        });
        root.addView(autoStart);

        TextView devTitle = new TextView(this);
        devTitle.setText("Devices (new devices are BLOCKED until Approved)");
        devTitle.setTextSize(16);
        root.addView(devTitle);
        devices = new LinearLayout(this);
        devices.setOrientation(LinearLayout.VERTICAL);
        root.addView(devices);

        LinearLayout domRow = new LinearLayout(this);
        domainInput = new EditText(this);
        domainInput.setHint("domain to block, e.g. ads.example.com");
        domainInput.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
        Button addDom = new Button(this); addDom.setText("Block");
        addDom.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Policy p = policyOrNull();
                String d = domainInput.getText().toString().trim().toLowerCase(Locale.US);
                if (p == null || d.isEmpty()) return;
                p.settings.blockedDomains.add(d);
                p.addLog("Blocked domain " + d);
                save(p); domainInput.setText(""); refresh();
            }
        });
        domRow.addView(domainInput); domRow.addView(addDom); root.addView(domRow);

        logsView = new TextView(this);
        logsView.setTextSize(11);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(logsView);
        root.addView(scroll);

        setContentView(root);
        Store store = new Store(this);
        autoStart.setChecked(store.prefs().getBoolean("autostart", false));
        ssidInput.setText(store.prefs().getString("ssid", ""));
        passInput.setText(store.prefs().getString("pass", ""));
        refresh();
    }

    @Override protected void onResume() { super.onResume(); handler.removeCallbacks(ticker); ticker.run(); }
    @Override protected void onPause() { handler.removeCallbacks(ticker); super.onPause(); }

    private void requestPermissionsIfNeeded() {
        List<String> need = new ArrayList<String>();
        need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS);
        List<String> ask = new ArrayList<String>();
        for (String p : need) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) ask.add(p);
        }
        if (!ask.isEmpty()) requestPermissions(ask.toArray(new String[0]), 1);
    }

    private Policy policyOrNull() {
        TetherForegroundService s = TetherForegroundService.getInstance();
        return s == null ? null : s.policy();
    }

    private void save(Policy p) {
        TetherForegroundService s = TetherForegroundService.getInstance();
        if (s != null) s.store().save(p);
    }

    private void startServiceIntent() {
        String ssid = ssidInput.getText().toString().trim();
        String pass = passInput.getText().toString().trim();
        if (!pass.isEmpty() && pass.length() < 8) {
            Toast.makeText(this, "Password needs 8+ chars or empty", Toast.LENGTH_LONG).show();
            return;
        }
        Store store = new Store(this);
        store.prefs().edit()
            .putString("ssid", ssid).putString("pass", pass)
            .putInt("band", 0).apply();
        Intent i = new Intent(this, TetherForegroundService.class)
            .setAction(TetherForegroundService.ACTION_START)
            .putExtra(TetherForegroundService.EXTRA_SSID, ssid)
            .putExtra(TetherForegroundService.EXTRA_PASS, pass)
            .putExtra(TetherForegroundService.EXTRA_BAND, 0);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i);
        else startService(i);
        refresh();
    }

    private void refresh() {
        TetherForegroundService s = TetherForegroundService.getInstance();
        Policy p = policyOrNull();
        if (s == null || p == null) {
            status.setText("Service stopped. New devices will be blocked until approved.");
            devices.removeAllViews();
            logsView.setText("");
            return;
        }
        killSwitch.setChecked(p.settings.killSwitch);
        StringBuilder sb = new StringBuilder();
        sb.append(s.groupInfo()).append("\n");
        sb.append("Proxy: HTTP :").append(s.httpPort()).append("   SOCKS5 :").append(s.socksPort()).append("\n");
        if (p.settings.killSwitch) sb.append("KILL-SWITCH ACTIVE\n");
        sb.append("Blocked domains: ").append(p.settings.blockedDomains).append("\n");
        sb.append("Clients: ").append(p.clients.size());
        status.setText(sb.toString());

        devices.removeAllViews();
        for (final Policy.Client c : new ArrayList<Policy.Client>(p.clients.values())) {
            LinearLayout r = new LinearLayout(this);
            TextView t = new TextView(this);
            t.setText(c.status + "  " + c.id + "  ip=" + c.ip
                + "  used=" + String.format(Locale.US, "%.1f", c.dayBytes / 1048576.0) + "MB"
                + (c.quotaMb > 0 ? "/" + c.quotaMb + "MB" : "")
                + (c.throttleKbps > 0 ? "  @" + c.throttleKbps + "kbps" : ""));
            t.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1));
            r.addView(t);
            r.addView(smallBtn(c.status == Policy.Status.APPROVED ? "Revoke" : "Approve", new Runnable() {
                public void run() {
                    Policy.Client live = findLive(c);
                    if (live == null) return;
                    live.status = live.status == Policy.Status.APPROVED ? Policy.Status.BLOCKED : Policy.Status.APPROVED;
                    live.banReason = "";
                    policyOrNull().addLog("Manual status " + live.id + " -> " + live.status);
                    save(policyOrNull()); refresh();
                }
            }));
            r.addView(smallBtn(c.status == Policy.Status.BANNED ? "Unban" : "Ban", new Runnable() {
                public void run() {
                    Policy.Client live = findLive(c);
                    if (live == null) return;
                    if (live.status == Policy.Status.BANNED) {
                        live.status = Policy.Status.BLOCKED; live.banReason = "";
                    } else {
                        live.status = Policy.Status.BANNED; live.banReason = "manual ban";
                    }
                    policyOrNull().addLog("Manual status " + live.id + " -> " + live.status);
                    save(policyOrNull()); refresh();
                }
            }));
            devices.addView(r);
        }

        StringBuilder lb = new StringBuilder();
        int from = Math.max(0, p.log.size() - 60);
        for (int i = from; i < p.log.size(); i++) lb.append(p.log.get(i)).append("\n");
        logsView.setText(lb.toString());
    }

    private Policy.Client findLive(Policy.Client snapshot) {
        Policy p = policyOrNull();
        return p == null ? null : p.clients.get(snapshot.id);
    }

    private Button smallBtn(String label, final Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setTextSize(11);
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { action.run(); }
        });
        return b;
    }
}
