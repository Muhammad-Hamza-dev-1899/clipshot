package org.clipshot;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.net.Uri;
import java.util.ArrayList;

/** Invisible: sends whatever was last copied. Android only allows reading that from a focused screen. */
public final class ClipActivity extends SendActivity {
    private boolean waiting;

    @Override void begin() { waiting = true; }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused || !waiting) return;
        waiting = false;
        ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
        if (clip == null || clip.getItemCount() == 0) {
            send(null, null);
            return;
        }
        ClipData.Item item = clip.getItemAt(0);
        Uri uri = item.getUri();
        if (item.getText() != null) send(item.getText(), null);
        else if (uri != null && clip.getDescription().hasMimeType("image/*")) send(null, uri);
        else if (uri != null && "content".equals(uri.getScheme())) files(all(clip)); // documents, such as one from the laptop
        else send(uri == null ? null : uri.toString(), null);
    }

    private static ArrayList<Uri> all(ClipData clip) {
        ArrayList<Uri> uris = new ArrayList<>();
        for (int i = 0; i < clip.getItemCount(); i++) uris.add(clip.getItemAt(i).getUri());
        return uris;
    }
}
