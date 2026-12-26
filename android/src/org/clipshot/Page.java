package org.clipshot;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.TextUtils;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.io.IOException;

/** What the app's screens are made of, so that they look alike. */
abstract class Page extends Activity {
    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        boolean dark = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        getWindow().setStatusBarColor(0);
        getWindow().setNavigationBarColor(0);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | (dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR));
    }

    /** Only when different: otherwise a screen reader would say it again. */
    static void set(TextView t, String s) { if (!s.contentEquals(t.getText())) t.setText(s); }

    final int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    /** A page that scrolls. On a wide screen it stays in the middle, or lines would be too long to read. */
    final LinearLayout page() {
        LinearLayout page = column();
        int side = Math.max(dp(20), (getResources().getDisplayMetrics().widthPixels - dp(560)) / 2);
        page.setPadding(side, dp(12), side, dp(32));
        ScrollView scroll = new ScrollView(this);
        scroll.setDefaultFocusHighlightEnabled(false); // with a keyboard, Android would tint the whole page
        scroll.setFitsSystemWindows(true);
        scroll.addView(page);
        setContentView(scroll);
        return page;
    }

    final LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    final LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    final LinearLayout.LayoutParams spaced(int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = dp(top);
        return p;
    }

    final GradientDrawable rounded(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    final RippleDrawable tappable(int color, int radius) {
        return new RippleDrawable(ColorStateList.valueOf((getColor(R.color.primary) & 0xffffff) | 0x33000000),
                rounded(color, radius), rounded(0xffffffff, radius));
    }

    static void show(View v, boolean yes) { v.setVisibility(yes ? View.VISIBLE : View.GONE); }

    final TextView label(String s, int size, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(size);
        t.setTextColor(getColor(color));
        t.setLineSpacing(0, 1.1f);
        return t;
    }

    final TextView heading(String s, int size) {
        TextView t = label(s, size, R.color.text);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        if (Build.VERSION.SDK_INT >= 28) t.setAccessibilityHeading(true);
        return t;
    }

    /** A titled list; returns the box its lines go into. Its parent holds title and box together. */
    final LinearLayout group(LinearLayout page, String title) {
        LinearLayout both = column();
        TextView t = heading(title, 14);
        t.setTextColor(getColor(R.color.faint));
        t.setPadding(dp(4), 0, 0, 0);
        both.addView(t);
        LinearLayout box = column();
        box.setBackground(rounded(getColor(R.color.surface), 24));
        box.setClipToOutline(true);
        both.addView(box, spaced(8));
        page.addView(both, spaced(24));
        return box;
    }

    /** One line in a list: icon, name, and a word about it. */
    final View action(LinearLayout box, int icon, String name, String about, View.OnClickListener action) {
        LinearLayout l = row();
        l.setMinimumHeight(dp(64));
        l.setPadding(dp(20), dp(10), dp(20), dp(10));
        l.setBackground(tappable(0, 0));
        l.setOnClickListener(action);
        ImageView i = new ImageView(this);
        i.setImageResource(icon);
        i.setImageTintList(ColorStateList.valueOf(getColor(R.color.primary)));
        i.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        l.addView(i, new LinearLayout.LayoutParams(dp(24), dp(24)));
        LinearLayout words = column();
        TextView n = label(name, 16, R.color.text);
        n.setTag("name");
        words.addView(n);
        if (about != null) {
            TextView d = label(about, 14, R.color.faint);
            d.setTag("detail");
            words.addView(d);
        }
        LinearLayout.LayoutParams beside = new LinearLayout.LayoutParams(0, -2, 1);
        beside.setMarginStart(dp(20));
        l.addView(words, beside);
        box.addView(l, new LinearLayout.LayoutParams(-1, -2));
        return l;
    }

    /** The same, for something that is on or off. All of it is one switch, also to a screen reader. */
    final Switch toggle(LinearLayout box, String name, String about, boolean on, CompoundButton.OnCheckedChangeListener then) {
        Switch s = new Switch(this);
        SpannableStringBuilder text = new SpannableStringBuilder(name);
        if (about != null) {
            int from = text.length() + 1;
            text.append("\n").append(about);
            text.setSpan(new AbsoluteSizeSpan(14, true), from, text.length(), 0);
            text.setSpan(new ForegroundColorSpan(getColor(R.color.faint)), from, text.length(), 0);
        }
        s.setText(text);
        s.setTextSize(16);
        s.setTextColor(getColor(R.color.text));
        s.setLineSpacing(0, 1.1f);
        s.setMinHeight(dp(64));
        s.setGravity(Gravity.CENTER_VERTICAL);
        s.setPadding(dp(20), dp(12), dp(20), dp(12));
        s.setSwitchPadding(dp(16));
        s.setBackground(tappable(0, 0));
        s.setChecked(on);
        s.setOnCheckedChangeListener(then);
        box.addView(s, new LinearLayout.LayoutParams(-1, -2));
        return s;
    }

    final ImageView iconButton(int icon, String what, View.OnClickListener action) {
        ImageView b = new ImageView(this);
        b.setImageResource(icon);
        b.setImageTintList(ColorStateList.valueOf(getColor(R.color.text)));
        b.setPadding(dp(12), dp(12), dp(12), dp(12));
        b.setBackground(tappable(0, 24));
        b.setMinimumWidth(dp(48));
        b.setMinimumHeight(dp(48));
        describe(b, what);
        b.setOnClickListener(action);
        return b;
    }

    /** What a button without a word on it does: for screen readers, and after a long press. */
    static void describe(View v, String what) {
        if (what.contentEquals(String.valueOf(v.getContentDescription()))) return;
        v.setContentDescription(what);
        v.setTooltipText(what);
    }

    /** The top of a screen that was opened from another one. */
    final LinearLayout header(String name) {
        LinearLayout top = row();
        ImageView back = iconButton(R.drawable.ic_back, "Back", v -> onBackPressed());
        top.addView(back);
        TextView title = heading(name, 22);
        title.setTag("title");
        title.setSingleLine();
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        LinearLayout.LayoutParams beside = new LinearLayout.LayoutParams(0, -2, 1);
        beside.setMarginStart(dp(8));
        top.addView(title, beside);
        return top;
    }

    final void toast(String text) { Toast.makeText(this, text, Toast.LENGTH_LONG).show(); }

    final void open(Intent intent) {
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            Log.w("ClipShot", "no such screen on this phone", e);
            openAppInfo();
        }
    }

    final void openAppInfo() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
    }

    /** Opens a file from the laptop. Returns false when it is gone. */
    final boolean view(Uri uri, String name) {
        try (ParcelFileDescriptor f = getContentResolver().openFileDescriptor(uri, "r")) {
            if (f == null) return false;
        } catch (IOException | RuntimeException e) {
            return false;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, Inbox.type(name))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (RuntimeException e) {
            toast("No app on this phone opens such a file. It is in Download/ClipShot.");
        }
        return true;
    }

    /** Only the app file with automatic copying has this service; see build.sh. */
    final boolean hasAutoCopy() {
        try {
            getPackageManager().getServiceInfo(new ComponentName(this, "org.clipshot.CopyWatcher"), 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    final boolean autoCopyOn() {
        String all = Settings.Secure.getString(getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        return all != null && all.contains(getPackageName() + "/");
    }

    final void explainCopying() {
        new AlertDialog.Builder(this).setTitle("Send copied text by itself")
                .setMessage("Android only lets an accessibility service notice that you copied something. "
                        + "ClipShot uses it for just that: it reads the copied text and sends it to your laptop, "
                        + "encrypted. It doesn't read your screen, and skips what password managers mark as secret.\n\n"
                        + "In the next screen, choose ClipShot and turn it on.\n\n"
                        + "If it is greyed out: open App info below, tap ⋮ at the top, then “Allow restricted settings”.")
                .setPositiveButton("Open settings", (d, w) -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)))
                .setNeutralButton("App info", (d, w) -> openAppInfo())
                .setNegativeButton("Cancel", null).show();
    }

    final View step(String number, String what) {
        LinearLayout l = row();
        TextView n = heading(number, 15);
        n.setGravity(Gravity.CENTER);
        n.setTextColor(getColor(R.color.on_good));
        n.setBackground(rounded(getColor(R.color.good), 16));
        l.addView(n, new LinearLayout.LayoutParams(dp(32), dp(32)));
        LinearLayout.LayoutParams beside = new LinearLayout.LayoutParams(0, -2, 1);
        beside.setMarginStart(dp(14));
        l.addView(label(what, 16, R.color.text), beside);
        return l;
    }

    final EditText input(LinearLayout page, String hint, int type, int id) {
        EditText e = new EditText(this);
        e.setId(id); // so that Android keeps the text when the phone is turned
        e.setHint(hint);
        e.setInputType(type);
        e.setSingleLine();
        e.setTextColor(getColor(R.color.text));
        e.setHintTextColor((getColor(R.color.faint) & 0xffffff) | 0x99000000);
        GradientDrawable box = rounded(getColor(R.color.surface), 16);
        box.setStroke(dp(1), getColor(R.color.line));
        e.setBackground(box);
        e.setPadding(dp(16), dp(14), dp(16), dp(14));
        page.addView(e, spaced(14));
        return e;
    }

    final Button button(String label, boolean strong, View.OnClickListener action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setTextColor(getColor(strong ? R.color.on_primary : R.color.primary));
        b.setBackground(strong ? new RippleDrawable(ColorStateList.valueOf(0x33ffffff),
                rounded(getColor(R.color.primary), 24), null) : tappable(0, 24));
        b.setStateListAnimator(null);
        b.setMinHeight(dp(48));
        b.setPadding(dp(16), 0, dp(16), 0);
        b.setOnClickListener(action);
        return b;
    }
}
