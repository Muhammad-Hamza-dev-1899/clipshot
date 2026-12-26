package org.clipshot;

import android.app.Activity;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.widget.Toast;

/** Invisible: shows Android's own question before this phone's screen is shared. */
public final class CastActivity extends Activity {
    /** Says why no screen can be shared now, in either direction; false when there is no reason. */
    static boolean refused(Activity a) {
        Store store = new Store(a);
        String why = !store.paired() ? "Pair with your laptop first" : store.paused() ? "ClipShot is paused. Resume it first" : null;
        if (why != null) Toast.makeText(a, why, Toast.LENGTH_LONG).show();
        return why != null;
    }

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (refused(this)) {
            finish();
        } else if (saved == null) {
            startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(), 1);
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (result == RESULT_OK && data != null && !refused(this)) {
            startForegroundService(new Intent(this, CastService.class).putExtra("consent", data));
        }
        finish();
    }
}
