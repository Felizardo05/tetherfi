package com.androidharness.tetherfi.boot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.androidharness.tetherfi.core.Store;
import com.androidharness.tetherfi.service.TetherForegroundService;

/** Auto-start after reboot only if the user enabled it (pref "autostart"). */
public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context ctx, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        Store store = new Store(ctx);
        if (!store.prefs().getBoolean("autostart", false)) return;
        Intent i = new Intent(ctx, TetherForegroundService.class)
            .setAction(TetherForegroundService.ACTION_START)
            .putExtra(TetherForegroundService.EXTRA_SSID, store.prefs().getString("ssid", "TetherFi"))
            .putExtra(TetherForegroundService.EXTRA_PASS, store.prefs().getString("pass", ""))
            .putExtra(TetherForegroundService.EXTRA_BAND, store.prefs().getInt("band", 0));
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }
}
