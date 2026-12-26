package org.clipshot;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.Collections;

/** Invisible: handles "ClipShot to laptop" in the text selection menu and in Android's share menu. */
public class SendActivity extends Activity {
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (!new Store(this).paired()) {
            finishWith("Open ClipShot and pair with your laptop first");
        } else if (saved == null) {
            begin();
        } else {
            finish(); // the screen was rotated; the first copy of this screen is already sending
        }
    }

    void begin() {
        Intent intent = getIntent();
        if (Intent.ACTION_PROCESS_TEXT.equals(intent.getAction())) {
            send(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT), null);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction())) {
            ArrayList<Uri> uris = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            files(uris == null ? new ArrayList<>() : uris);
        } else if (intent.getParcelableExtra(Intent.EXTRA_STREAM) != null) {
            Uri one = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            // A single picture also goes on the laptop's clipboard; everything else is a file.
            if (intent.getType() != null && intent.getType().startsWith("image/")) send(null, one);
            else files(new ArrayList<>(Collections.singletonList(one)));
        } else {
            send(intent.getCharSequenceExtra(Intent.EXTRA_TEXT), null);
        }
    }

    final void files(ArrayList<Uri> uris) {
        // Other apps could name this app's own private files here and so have them sent.
        uris.removeIf(u -> u == null || !"content".equals(u.getScheme())
                || String.valueOf(u.getAuthority()).startsWith(getPackageName()));
        if (uris.isEmpty()) {
            finishWith("Nothing to send");
            return;
        }
        try {
            SyncService.sendFiles(this, uris);
        } catch (SecurityException e) {
            // The other app didn't allow reading (all of) what it shared.
            uris.removeIf(u -> checkUriPermission(u, Process.myPid(), Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED);
            try {
                if (uris.isEmpty()) throw e;
                SyncService.sendFiles(this, uris);
            } catch (SecurityException again) {
                finishWith("The other app doesn't let ClipShot read that");
                return;
            }
        }
        finishWith(uris.size() == 1 ? "Sending to laptop" : "Sending " + uris.size() + " files to laptop");
    }

    final void send(CharSequence text, Uri image) {
        if (text != null && text.length() > Link.MAX_TEXT) {
            finishWith("That text is too long to send");
        } else if (text != null && !text.toString().trim().isEmpty()) {
            SyncService.send(this, new SyncService.Outgoing(text.toString(), null, false));
            finish();
        } else if (image != null) {
            // Android only lets this screen read the image, so read it before closing.
            new Thread(() -> {
                try {
                    byte[] bytes = Link.readAll(getContentResolver().openInputStream(image), Link.MAX_IMAGE);
                    runOnUiThread(() -> {
                        SyncService.send(this, new SyncService.Outgoing(null, bytes, false));
                        finish();
                    });
                } catch (Exception e) {
                    Log.w("ClipShot", "could not read image", e);
                    runOnUiThread(() -> finishWith("Could not read that image"));
                }
            }).start();
        } else {
            finishWith("Nothing to send: copy some text or an image first");
        }
    }

    final void finishWith(String message) {
        Toast.makeText(getApplicationContext(), message, Toast.LENGTH_LONG).show();
        finish();
    }
}
