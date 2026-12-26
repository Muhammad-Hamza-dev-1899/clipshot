package org.clipshot;

import android.accessibilityservice.AccessibilityService;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import java.util.Locale;

/**
 * Optional: sends copied text to the laptop by itself. Android only shows the clipboard to the window you are
 * using, so after a tap on "Copy" this puts an invisible window in front for a moment and reads it from there.
 * It looks at nothing but whether something was copied: no screen contents, and nothing is stored.
 */
public final class CopyWatcher extends AccessibilityService {
    private final Handler main = new Handler(Looper.getMainLooper());
    private View window;
    private String copy = "copy", cut = "cut";

    @Override protected void onServiceConnected() {
        copy = getString(android.R.string.copy).toLowerCase(Locale.getDefault());
        cut = getString(android.R.string.cut).toLowerCase(Locale.getDefault());
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (looksLikeCopy(event)) {
            main.removeCallbacks(read);
            main.postDelayed(read, 250);
        }
    }

    private boolean looksLikeCopy(AccessibilityEvent event) {
        String app = String.valueOf(event.getPackageName());
        if (app.equals(getPackageName())) return false;
        if (event.getEventType() == AccessibilityEvent.TYPE_VIEW_CLICKED) {
            StringBuilder label = new StringBuilder();
            for (CharSequence t : event.getText()) label.append(t).append(' ');
            if (event.getContentDescription() != null) label.append(event.getContentDescription());
            // Buttons have short labels; this keeps taps on ordinary text that mentions copying out.
            String l = label.toString().toLowerCase(Locale.getDefault());
            return l.length() < 40 && (l.contains(copy) || l.contains(cut) || l.contains("copy"));
        }
        // Android 13 and later show a small preview whenever something is copied. It has no name of its own, but the
        // system's other windows (notifications, volume) come with a text. A mistake only means looking once in vain.
        return app.equals("com.android.systemui")
                && (event.getText().isEmpty() && "android.widget.FrameLayout".contentEquals(event.getClassName())
                || String.valueOf(event.getClassName()).toLowerCase(Locale.ROOT).contains("clipboard"));
    }

    private final Runnable read = () -> {
        if (window != null || new Store(this).paused() || !new Store(this).paired()) return;
        window = new View(this) {
            @Override public void onWindowFocusChanged(boolean focused) {
                if (!focused) return;
                try {
                    take(getContext().getSystemService(ClipboardManager.class).getPrimaryClip());
                } catch (RuntimeException e) {
                    Log.w("ClipShot", "clipboard not readable", e);
                }
                main.post(CopyWatcher.this::close); // Android still needs the window until this returns
            }
        };
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(1, 1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                // The second flag leaves an open keyboard where it is.
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.START;
        try {
            getSystemService(WindowManager.class).addView(window, p);
        } catch (RuntimeException e) {
            window = null;
            return;
        }
        main.postDelayed(this::close, 700); // in case it never gets the focus
    };

    private void close() {
        if (window == null) return;
        View old = window;
        window = null;
        getSystemService(WindowManager.class).removeViewImmediate(old);
    }

    private void take(ClipData clip) {
        if (clip == null || clip.getItemCount() == 0) return;
        ClipDescription about = clip.getDescription();
        // Password managers mark what must not be shown or passed on.
        if (about.getExtras() != null && (about.getExtras().getBoolean("android.content.extra.IS_SENSITIVE")
                || about.getExtras().getBoolean("x-kde-passwordManagerHint"))) return;
        CharSequence text = clip.getItemAt(0).getText();
        if (text == null || text.toString().trim().isEmpty() || text.length() > Link.MAX_TEXT) return;
        if (text.toString().equals(SyncService.lastText)) return;
        SyncService.send(this, new SyncService.Outgoing(text.toString(), null, true));
    }

    @Override public void onInterrupt() { }
}
