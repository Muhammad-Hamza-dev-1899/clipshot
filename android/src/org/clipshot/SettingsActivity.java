package org.clipshot;

import android.app.AlertDialog;
import android.app.StatusBarManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/** What is changed once and then left alone. */
public final class SettingsActivity extends Page {
    private TextView copying;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Store store = new Store(this);
        if (!store.paired()) {
            finish();
            return;
        }
        LinearLayout page = page();
        LinearLayout top = header("Settings");
        page.addView(top);
        // so that the arrow, not the space around it, is in line with the rest
        ((LinearLayout.LayoutParams) top.getChildAt(0).getLayoutParams()).setMarginStart(-dp(12));

        LinearLayout alone = group(page, "Automatic");
        toggle(alone, "Send new screenshots", "As soon as you take one", store.sendsShots(), (b, on) -> {
            store.sendsShots(on);
            if (on) store.shotsDone(-1); // from now on, not those taken in between
            SyncService.start(this);
        });
        if (hasAutoCopy()) {
            copying = action(alone, R.drawable.ic_clipboard, "Send copied text", "", v -> {
                if (autoCopyOn()) open(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                else explainCopying();
            }).findViewWithTag("detail");
        }
        toggle(alone, "Let the laptop ring this phone", "Also when it is silent. Without this, nothing keeps in touch "
                + "with the laptop while the screen is off.", store.findable(), (b, on) -> {
            store.findable(on);
            SyncService.start(this);
        });

        LinearLayout more = group(page, "More");
        action(more, R.drawable.ic_pictures, "Send older screenshots", "Those from before, or that were skipped", v -> older());
        if (Build.VERSION.SDK_INT >= 33) {
            action(more, R.drawable.ic_add, "Add a button to quick settings", "Sends copied text from any app",
                    v -> getSystemService(StatusBarManager.class).requestAddTileService(
                            new ComponentName(this, SendTile.class), "Send copied text",
                            Icon.createWithResource(this, R.drawable.ic_clipboard), getMainExecutor(), result -> {
                                if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED) {
                                    toast("It is there already");
                                }
                            }));
        }
        action(more, R.drawable.ic_laptop, "Pair with another laptop", store.met() ? "Now it is " + store.name() : null,
                v -> startActivity(new Intent(this, MainActivity.class).setAction(MainActivity.PAIR)));

        Routes.get(this); // finds out the version
        TextView version = label("ClipShot " + Link.version, 14, R.color.faint);
        version.setGravity(Gravity.CENTER);
        page.addView(version, spaced(28));
    }

    @Override protected void onResume() {
        super.onResume();
        if (copying != null) set(copying, autoCopyOn() ? "On. Tap to change it in Android's settings." : "Off. Tap to set it up.");
    }

    private void older() {
        if (!SyncService.canReadPhotos(this)) {
            requestPermissions(new String[] {MainActivity.photoPermission()}, 1);
            return;
        }
        int[] days = {1, 7, 30, 3650};
        new AlertDialog.Builder(this).setTitle("Send screenshots from")
                .setItems(new String[] {"The last 24 hours", "The last 7 days", "The last 30 days", "All of them"}, (d, which) -> {
                    SyncService.sendOlder(this, days[which]);
                    finish(); // the first screen shows how far it is
                }).setNegativeButton("Cancel", null).show();
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) older();
        else openAppInfo();
    }
}
