package org.clipshot;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.Settings;

/** What the laptop shows about this phone. Nothing here needs a permission. */
final class Health {
    /** One "name=value" a line; see phone.py on the laptop. Rounded, so that it doesn't change all the time. */
    static String report(Context c, boolean ringing) {
        Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (b == null) return null;
        int plugged = b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        int status = b.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
        // For a moment after unplugging, some phones still say that they are charging.
        boolean charging = plugged != 0 && status == BatteryManager.BATTERY_STATUS_CHARGING;
        StringBuilder s = new StringBuilder("battery=" + level(b));
        s.append("\nplugged=").append(plugged == 0 ? "" : plugged == BatteryManager.BATTERY_PLUGGED_USB ? "usb"
                : plugged == BatteryManager.BATTERY_PLUGGED_WIRELESS ? "wireless" : "ac");
        s.append("\ncharging=").append(charging ? 1 : 0);
        s.append("\nfull=").append(status == BatteryManager.BATTERY_STATUS_FULL ? 1 : 0);
        if (charging && Build.VERSION.SDK_INT >= 28) {
            long ms = c.getSystemService(BatteryManager.class).computeChargeTimeRemaining(); // -1: not known (yet)
            if (ms > 0) s.append("\nleft=").append((ms / 60_000 + 4) / 5 * 5);
        }
        int tenths = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        if (tenths > 0) s.append("\nwarm=").append(Math.round(tenths / 10f));
        s.append("\nsaver=").append(c.getSystemService(PowerManager.class).isPowerSaveMode() ? 1 : 0);
        StatFs disk = new StatFs(Environment.getDataDirectory().getPath());
        s.append("\nfree=").append(disk.getAvailableBytes() / 100_000_000 * 100_000_000);
        s.append("\ntotal=").append(disk.getTotalBytes());
        int mode = c.getSystemService(AudioManager.class).getRingerMode();
        s.append("\nsound=").append(mode == AudioManager.RINGER_MODE_NORMAL ? "ring"
                : mode == AudioManager.RINGER_MODE_VIBRATE ? "vibrate" : "silent");
        s.append("\nmodel=").append(name(c)).append("\nfindable=").append(new Store(c).findable() ? 1 : 0);
        s.append("\npaused=").append(new Store(c).paused() ? 1 : 0);
        return s.append("\nringing=").append(ringing ? 1 : 0).toString();
    }

    /** What its owner calls this phone, else what its maker does. */
    private static String name(Context c) {
        String name = Settings.Global.getString(c.getContentResolver(), Settings.Global.DEVICE_NAME);
        return (name == null || name.trim().isEmpty() ? Build.MODEL : name).replaceAll("\\s+", " ").trim();
    }

    /** In percent. */
    static int level(Context c) {
        Intent b = c.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        return b == null ? 50 : level(b);
    }

    private static int level(Intent b) {
        int all = Math.max(1, b.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
        return Math.round(b.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100f / all);
    }

    /** Different when there is something new to tell. Android also announces every tenth of a degree. */
    static String gist(Intent b) {
        return level(b) + " " + b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) + " " + b.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
    }

    /** Different when the laptop has a message for it: plugged in or out, full, nearly empty. The rest can wait a while. */
    static String news(Intent b) {
        int level = level(b);
        return b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) + " " + (level <= 10 ? "very low" : level <= 20 ? "low" : "")
                + (level == 100 || b.getIntExtra(BatteryManager.EXTRA_STATUS, 0) == BatteryManager.BATTERY_STATUS_FULL ? "full" : "");
    }
}
