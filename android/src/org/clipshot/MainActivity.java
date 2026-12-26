package org.clipshot;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.AlertDialog;
import android.bluetooth.BluetoothAdapter;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The app's main screen. Before pairing: how to pair. Afterwards: the connection (with a button for what is wrong, if
 * something is), what you can do, what is on its way, and what came last. It draws itself anew when the service says that
 * something has changed, and does nothing in between.
 */
public final class MainActivity extends Page {
    /** Opened from a notification that offered help: does it right away. */
    static final String HELP = "org.clipshot.HELP";
    /** Opened from the settings: pairs with another laptop. */
    static final String PAIR = "org.clipshot.PAIR";
    private static final int PICK = 2, ENABLE_BLUETOOTH = 3, MOST_MOVES = 5;

    /** Whether the person is looking at it, and so needs no notification. */
    static volatile boolean visible;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable update = this::update;
    private Store store;
    private boolean pairAgain, busy;

    // pairing
    private View pairing, home;
    private EditText code, address;
    private Button pair, cancel;
    private TextView message;

    // home
    private LinkFigure figure;
    private TextView title, detail, news;
    private Button helpButton, pause, moreMoves;
    private View ring, setup;
    private TextView cast, castDetail;
    private LinearLayout moving, latest;
    private final Map<String, View> moves = new LinkedHashMap<>();
    private List<SyncService.Got> shown;
    private Step photos, notices, battery, bluetooth, copying;
    private long askedAt;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        store = new Store(this);
        LinearLayout page = page();
        pairing = pairingPage(page);
        home = homePage(page);
        if (saved != null) pairAgain = saved.getBoolean("pairAgain");
        else asked(getIntent());
    }

    private void asked(Intent intent) {
        if (HELP.equals(intent.getAction())) main.post(() -> help(Routes.advice(this)));
        if (PAIR.equals(intent.getAction())) pairAgain = true;
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("pairAgain", pairAgain);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        asked(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        visible = true;
        SyncService.watch(update);
        SyncService.start(this);
        SyncService.found(this);
        update();
    }

    @Override protected void onPause() {
        visible = false;
        SyncService.unwatch(update);
        super.onPause();
    }

    /** Something may have been switched in Android's quick settings meanwhile. */
    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) update();
    }

    @SuppressLint("GestureBackNavigation")
    @Override public void onBackPressed() {
        if (pairAgain && !busy) {
            pairAgain = false;
            update();
        } else {
            super.onBackPressed();
        }
    }

    // ------------------------------------------------------------ pairing

    private View pairingPage(LinearLayout page) {
        LinearLayout l = column();
        page.addView(l);
        LinkFigure drawing = new LinkFigure(this);
        drawing.show(LinkFigure.NEW, R.drawable.ic_add, 0, false);
        l.addView(drawing, spaced(20));
        TextView title = heading("Connect your laptop", 26);
        title.setGravity(Gravity.CENTER);
        l.addView(title, spaced(20));
        TextView about = label("Screenshots, text and files then go back and forth by themselves.", 16, R.color.faint);
        about.setGravity(Gravity.CENTER);
        l.addView(about, spaced(6));

        l.addView(step("1", "On the laptop, open ClipShot (Super+Shift+V) and choose “Pair a phone”."), spaced(28));
        l.addView(step("2", "Type the code it shows."), spaced(14));
        code = input(l, "XXXX-XXXX-XXXX", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD, 1001);
        code.setTypeface(Typeface.MONOSPACE);
        code.setTextSize(22);
        code.setGravity(Gravity.CENTER);
        code.setContentDescription("Code from the laptop");
        code.addTextChangedListener(new CodeFormat());
        message = label("", 15, R.color.text);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        show(message, false);
        l.addView(message, spaced(14));
        address = input(l, "Laptop's address, like 192.168.1.20", InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI, 1002);
        show(address, false);
        for (EditText field : new EditText[] {code, address}) { // the keyboard covers the button
            field.setImeOptions(EditorInfo.IME_ACTION_GO);
            field.setOnEditorActionListener((v, action, event) -> {
                pair();
                return true;
            });
        }
        pair = button("Pair", true, v -> pair());
        l.addView(pair, spaced(16));
        cancel = button("Cancel", false, v -> onBackPressed());
        l.addView(cancel, spaced(8));
        return l;
    }

    /** Writes the code in groups of four, the way the laptop shows it. */
    private static final class CodeFormat implements TextWatcher {
        private boolean own;
        @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
        @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
        @Override public void afterTextChanged(Editable s) {
            if (own) return;
            String nice = Codes.format(s.toString());
            if (nice.contentEquals(s)) return;
            own = true;
            s.replace(0, s.length(), nice);
            own = false;
        }
    }

    private void pair() {
        if (busy) return;
        String typed = code.getText().toString(), manual = address.getText().toString().trim();
        if (!Codes.complete(typed)) {
            say("The code has 12 letters and digits.");
            return;
        }
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(code.getWindowToken(), 0);
        busy = true;
        say("Looking for the laptop…");
        update();
        new Thread(() -> {
            Link.Paired paired = null;
            String problem = null, host = "";
            boolean missing = false;
            try {
                host = manual.isEmpty() ? Link.discover(null, 3000) : manual;
                if (host != null) {
                    paired = Link.pair(Link.Route.to(host), typed);
                } else {
                    host = "";
                    paired = Routes.get(this).pairOverBluetooth(typed);
                }
                if (paired == null) problem = "That code is wrong or has expired. Get a new one on the laptop and try again.";
            } catch (Exception e) {
                Log.w("ClipShot", "pairing failed", e);
                missing = true;
                problem = manual.isEmpty() ? "No laptop found. Put both on the same Wi-Fi or hotspot, or pair them in "
                        + "Bluetooth settings first. If it still isn't found, type the address the laptop shows below the code."
                        : "No answer from " + manual + ". Is it the address the laptop shows below the code?";
            }
            Link.Paired result = paired;
            String from = host, shown = problem;
            boolean askAddress = missing;
            main.post(() -> {
                busy = false;
                if (result != null) {
                    if (!result.fingerprint.equals(store.fingerprint())) { // nothing goes on with the laptop before
                        SyncService.discardAll(this);
                        CastService.end(this);
                    }
                    store.savePairing(result, from);
                    Routes.get(this).forget();
                    code.setText("");
                    pairAgain = false;
                    say(null);
                    Toast.makeText(this, "Paired", Toast.LENGTH_SHORT).show();
                    stopService(new Intent(this, SyncService.class)); // starts again with the new key
                    SyncService.start(this);
                } else {
                    say(shown);
                    if (askAddress) address.setVisibility(View.VISIBLE);
                }
                update();
            });
        }).start();
    }

    private void say(String text) {
        message.setText(text == null ? "" : text);
        message.setVisibility(text == null ? View.GONE : View.VISIBLE);
    }

    // ------------------------------------------------------------ home

    private View homePage(LinearLayout page) {
        LinearLayout l = column();
        page.addView(l);

        LinearLayout top = row();
        top.addView(heading("ClipShot", 20), new LinearLayout.LayoutParams(0, -2, 1));
        pause = button("Pause", false, v -> SyncService.setPaused(this, !store.paused()));
        pause.setMinWidth(0);
        pause.setMinimumWidth(0);
        top.addView(pause);
        LinearLayout.LayoutParams edge = new LinearLayout.LayoutParams(-2, -2);
        edge.setMarginEnd(-dp(12)); // so that the drawing, not the space around it, is in line with the rest
        top.addView(iconButton(R.drawable.ic_settings, "Settings",
                v -> startActivity(new Intent(this, SettingsActivity.class))), edge);
        l.addView(top);

        // ---- the connection
        figure = new LinkFigure(this);
        l.addView(figure, spaced(12));
        title = heading("", 24);
        title.setGravity(Gravity.CENTER);
        title.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        l.addView(title, spaced(12));
        detail = label("", 15, R.color.faint);
        detail.setGravity(Gravity.CENTER);
        l.addView(detail, spaced(2));
        helpButton = button("", true, v -> help(Routes.advice(this)));
        LinearLayout.LayoutParams middle = new LinearLayout.LayoutParams(-2, -2);
        middle.topMargin = dp(14);
        middle.gravity = Gravity.CENTER_HORIZONTAL;
        helpButton.setPadding(dp(24), 0, dp(24), 0);
        l.addView(helpButton, middle);
        news = label("", 14, R.color.on_good);
        news.setGravity(Gravity.CENTER);
        news.setMaxLines(2);
        news.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        news.setBackground(rounded(getColor(R.color.good), 16));
        news.setPadding(dp(14), dp(7), dp(14), dp(7));
        LinearLayout.LayoutParams chip = new LinearLayout.LayoutParams(middle);
        l.addView(news, chip);

        // ---- being looked for
        LinearLayout loud = column();
        loud.setPadding(dp(20), dp(18), dp(20), dp(18));
        loud.setBackground(rounded(getColor(R.color.alert), 24));
        TextView wanted = heading("Your laptop is looking for this phone", 17);
        wanted.setTextColor(getColor(R.color.on_alert));
        wanted.setGravity(Gravity.CENTER);
        loud.addView(wanted);
        loud.addView(button("Stop ringing", true, v -> SyncService.found(this)), spaced(12));
        l.addView(ring = loud, spaced(20));

        // ---- what you can do
        LinearLayout to = pairOfTiles(l, 24), from = pairOfTiles(l, 12);
        tile(to, R.drawable.ic_up, "Send files", "Photos, videos, anything", true, v -> pick());
        tile(to, R.drawable.ic_clipboard, "Send copied text", "What you copied last", false,
                v -> startActivity(new Intent(this, ClipActivity.class)));
        tile(from, R.drawable.ic_folder, "Laptop's files", "Look and fetch", false,
                v -> startActivity(new Intent(this, FilesActivity.class)));
        tile(from, R.drawable.ic_laptop, "Laptop's screen", "See it here", false,
                v -> startActivity(new Intent(this, WatchActivity.class)));

        LinearLayout screen = column();
        screen.setBackground(rounded(getColor(R.color.surface), 24));
        screen.setClipToOutline(true);
        View line = action(screen, R.drawable.ic_phone, "", "", v -> {
            if (CastService.active) CastService.end(this);
            else startActivity(new Intent(this, CastActivity.class));
        });
        cast = line.findViewWithTag("name");
        castDetail = line.findViewWithTag("detail");
        l.addView(screen, spaced(12));

        // ---- what is on its way
        moving = group(l, "On the way");
        moreMoves = button("", false, v -> {
            for (Moves.Move any : SyncService.moves.list()) SyncService.cancel(this, any.id);
        });
        moving.addView(moreMoves, new LinearLayout.LayoutParams(-1, dp(56)));

        // ---- what is missing
        LinearLayout missing = group(l, "Finish setting up");
        photos = new Step(missing, R.drawable.ic_pictures, "Send screenshots by themselves",
                "Choose “Allow all”, so that ClipShot sees new ones.", "Allow", v -> ask(photoPermission()));
        notices = new Step(missing, R.drawable.ic_bell, "Tell you about files",
                "For files from the laptop and for sharing screens.", "Allow", v -> ask(Manifest.permission.POST_NOTIFICATIONS));
        battery = new Step(missing, R.drawable.ic_battery, "Keep running",
                "Otherwise Android stops ClipShot after a while.", "Allow", v -> open(new Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()))));
        bluetooth = new Step(missing, R.drawable.ic_bluetooth, "Bluetooth", "", "Set up", v -> help(Routes.advice(this)));
        copying = new Step(missing, R.drawable.ic_clipboard, "Send copied text by itself",
                "Until then, tap “Send copied text” after copying.", "Set up", v -> explainCopying());
        setup = (View) missing.getParent();

        // ---- what came last
        latest = group(l, "From the laptop");
        TextView hint = label("From any other app: Share, then “ClipShot to laptop”.", 14, R.color.faint);
        hint.setGravity(Gravity.CENTER);
        l.addView(hint, spaced(24));
        return l;
    }

    /** Two next to each other. With large text they would be too narrow for a word, so then one below the other. */
    private LinearLayout pairOfTiles(LinearLayout page, int above) {
        boolean narrow = getResources().getConfiguration().fontScale > 1.4f;
        LinearLayout l = narrow ? column() : row();
        l.setTag(narrow);
        page.addView(l, spaced(above));
        return l;
    }

    private void tile(LinearLayout two, int icon, String name, String about, boolean strong, View.OnClickListener action) {
        LinearLayout l = column();
        l.setPadding(dp(18), dp(16), dp(14), dp(16));
        l.setBackground(tappable(getColor(strong ? R.color.primary : R.color.surface), 24));
        l.setOnClickListener(action);
        ImageView i = new ImageView(this);
        i.setImageResource(icon);
        i.setImageTintList(ColorStateList.valueOf(getColor(strong ? R.color.on_primary : R.color.primary)));
        i.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        l.addView(i, new LinearLayout.LayoutParams(dp(26), dp(26)));
        TextView n = heading(name, 16), d = label(about, 13, strong ? R.color.on_primary : R.color.faint);
        if (Build.VERSION.SDK_INT >= 28) n.setAccessibilityHeading(false); // a button
        if (strong) n.setTextColor(getColor(R.color.on_primary));
        l.addView(n, spaced(14));
        l.addView(d, spaced(1));
        boolean below = (boolean) two.getTag(), second = two.getChildCount() > 0;
        LinearLayout.LayoutParams p = below ? new LinearLayout.LayoutParams(-1, -2) : new LinearLayout.LayoutParams(0, -1, 1);
        if (second && below) p.topMargin = dp(12);
        else if (second) p.setMarginStart(dp(12));
        two.addView(l, p);
    }

    private void update() {
        boolean paired = store.paired(), showPairing = !paired || pairAgain;
        show(pairing, showPairing);
        show(home, !showPairing);
        if (showPairing) {
            pair.setEnabled(!busy);
            pair.setAlpha(busy ? 0.5f : 1);
            set(pair, busy ? "Pairing…" : "Pair");
            show(cancel, paired && !busy);
            return;
        }
        List<Moves.Move> all = SyncService.moves.list();
        showState(all);
        show(ring, SyncService.ringing);
        set(cast, CastService.active ? "Stop showing this phone" : "Show this phone on the laptop");
        set(castDetail, CastService.active ? "The laptop sees your screen now" : "In a window there");
        set(pause, store.paused() ? "Resume" : "Pause");
        showMoves(all);
        showLatest();

        photos.missing(store.sendsShots() && !SyncService.canReadPhotos(this));
        notices.missing(Build.VERSION.SDK_INT >= 33 && !granted(Manifest.permission.POST_NOTIFICATIONS));
        battery.missing(!getSystemService(PowerManager.class).isIgnoringBatteryOptimizations(getPackageName()));
        copying.missing(hasAutoCopy() && !autoCopyOn());
        Advice advice = Routes.advice(this);
        // When it is said at the top already, not a second time here.
        bluetooth.missing(advice.button != null && SyncService.state.advice != advice);
        set(bluetooth.detail, advice.detail);
        boolean any = false;
        for (Step s : new Step[] {photos, notices, battery, bluetooth, copying}) any |= s.view.getVisibility() == View.VISIBLE;
        show(setup, any);
    }

    private void showState(List<Moves.Move> all) {
        State now = SyncService.state;
        int way = 0;
        figure.battery(Health.level(this));
        for (Moves.Move m : all) if (m.done >= 0) way = m.out ? 1 : -1;
        switch (now.kind) {
            case CONNECTED:
                if (now.pausedThere) {
                    figure.show(LinkFigure.RESTING, R.drawable.ic_pause, 0, SyncService.ringing);
                    break;
                }
                figure.show(LinkFigure.JOINED, now.route == Link.Route.BLUETOOTH ? R.drawable.ic_bluetooth
                        : now.route == Link.Route.FAR ? R.drawable.ic_globe : R.drawable.ic_wifi, way, SyncService.ringing);
                break;
            case SEARCHING:
                figure.show(LinkFigure.SEARCHING, 0, 0, SyncService.ringing);
                break;
            case PAUSED:
                figure.show(LinkFigure.RESTING, R.drawable.ic_pause, 0, SyncService.ringing);
                break;
            default:
                figure.show(LinkFigure.APART, R.drawable.ic_close, 0, SyncService.ringing);
        }
        set(title, now.title);
        set(detail, now.detail);
        String button = now.kind == State.Kind.FORGOTTEN ? "Pair again" : now.advice == null ? null : now.advice.button;
        show(helpButton, button != null);
        if (button != null) set(helpButton, button);
        // While something is on its way, the list below says more.
        String event = SyncService.event;
        boolean say = now.kind == State.Kind.CONNECTED && event != null && all.isEmpty();
        show(news, say);
        if (say) set(news, event);
    }

    // -------- what is on its way

    private void showMoves(List<Moves.Move> all) {
        show((View) moving.getParent(), !all.isEmpty());
        List<Moves.Move> few = all.subList(0, Math.min(all.size(), MOST_MOVES));
        Set<String> ids = new HashSet<>();
        for (Moves.Move m : few) ids.add(m.id);
        moves.entrySet().removeIf(e -> {
            if (ids.contains(e.getKey())) return false;
            moving.removeView(e.getValue());
            return true;
        });
        boolean pausedThere = SyncService.state.pausedThere, connected = SyncService.state.kind == State.Kind.CONNECTED;
        String until = store.paused() ? "you resume" : pausedThere ? "you resume on the laptop" : "the laptop can be reached";
        int at = 0;
        for (Moves.Move m : few) {
            View line = moves.get(m.id);
            if (line == null) moves.put(m.id, line = moveLine(m));
            if (moving.indexOfChild(line) != at) {
                moving.removeView(line);
                moving.addView(line, at);
            }
            at++;
            set(line.findViewWithTag("name"), m.name);
            describe(line.findViewWithTag("stop"), "Stop " + m.name);
            int percent = m.percent();
            String size = m.total > 100_000 ? " of " + Formatter.formatShortFileSize(this, m.total) : "";
            set(line.findViewWithTag("detail"), percent >= 0 ? percent + "%" + size
                    : connected && !pausedThere ? (m.out && SyncService.full ? "Waits, because the laptop's disk is full"
                    : "Waiting for its turn") : (m.out ? "Sent when " : "Goes on when ") + until);
            ProgressBar bar = line.findViewWithTag("bar");
            show(bar, percent >= 0);
            bar.setProgress(Math.max(0, percent), true);
        }
        show(moreMoves, all.size() > few.size());
        set(moreMoves, "Stop all " + all.size());
    }

    private View moveLine(Moves.Move m) {
        LinearLayout line = row();
        line.setMinimumHeight(dp(64));
        line.setPadding(dp(20), dp(8), dp(8), dp(8));
        ImageView way = new ImageView(this);
        way.setImageResource(m.out ? R.drawable.ic_up : R.drawable.ic_down);
        way.setImageTintList(ColorStateList.valueOf(getColor(R.color.primary)));
        way.setContentDescription(m.out ? "To the laptop" : "To this phone");
        line.addView(way, new LinearLayout.LayoutParams(dp(24), dp(24)));
        LinearLayout words = column();
        TextView name = label("", 16, R.color.text), detail = label("", 14, R.color.faint);
        name.setTag("name");
        name.setSingleLine();
        name.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        detail.setTag("detail");
        words.addView(name);
        words.addView(detail);
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setTag("bar");
        bar.setProgressTintList(ColorStateList.valueOf(getColor(R.color.primary)));
        bar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO); // the words say it
        LinearLayout.LayoutParams low = spaced(4);
        low.height = dp(6);
        words.addView(bar, low);
        LinearLayout.LayoutParams beside = new LinearLayout.LayoutParams(0, -2, 1);
        beside.setMarginStart(dp(20));
        line.addView(words, beside);
        ImageView stop = iconButton(R.drawable.ic_close, "Stop", v -> SyncService.cancel(this, m.id));
        stop.setTag("stop");
        line.addView(stop);
        line.setLayoutParams(new LinearLayout.LayoutParams(-1, -2));
        return line;
    }

    // -------- what came last

    private void showLatest() {
        List<SyncService.Got> got = SyncService.got();
        if (got.equals(shown)) return;
        shown = got;
        latest.removeAllViews();
        if (got.isEmpty()) {
            TextView none = label("What you copy or send there arrives here, ready to paste.", 15, R.color.faint);
            none.setPadding(dp(20), dp(18), dp(20), dp(18));
            latest.addView(none);
        }
        for (SyncService.Got g : got) {
            boolean text = g.text != null, file = !g.name.isEmpty();
            String time = DateUtils.formatDateTime(this, g.when, DateUtils.FORMAT_SHOW_TIME);
            // The beginning is enough for two lines; what was copied may be a whole book.
            String name = text ? g.text.substring(0, Math.min(g.text.length(), 1000)).trim().replaceAll("\\s+", " ")
                    : file ? g.name : "Picture";
            int icon = text ? R.drawable.ic_text : file && !Inbox.type(g.name).startsWith("image/") ? R.drawable.ic_file
                    : R.drawable.ic_pictures;
            View line = action(latest, icon, name, time + (file ? " · Tap to open" : " · Tap to copy"), v -> again(g));
            TextView n = line.findViewWithTag("name");
            n.setMaxLines(text ? 2 : 1);
            n.setEllipsize(file ? TextUtils.TruncateAt.MIDDLE : TextUtils.TruncateAt.END);
        }
    }

    private void again(SyncService.Got g) {
        if (g.text == null && !g.name.isEmpty()) {
            if (!view(g.uri, g.name)) toast("That file has been moved or deleted");
            return;
        }
        ClipData clip = g.text != null ? ClipData.newPlainText("Laptop text", g.text)
                : ClipData.newUri(getContentResolver(), "Laptop image", g.uri);
        if (g.text != null) SyncService.lastText = g.text; // or it would go back to where it came from
        try {
            getSystemService(android.content.ClipboardManager.class).setPrimaryClip(clip);
            if (Build.VERSION.SDK_INT < 33) toast("Copied"); // newer versions of Android say so themselves
        } catch (RuntimeException e) {
            toast("Android didn't let it be copied");
        }
    }

    // ------------------------------------------------------------ actions

    private void help(Advice advice) {
        if (SyncService.state.kind == State.Kind.FORGOTTEN) {
            pairAgain = true;
            update();
        } else if (advice == Advice.BLUETOOTH_NOT_ALLOWED) {
            ask(Manifest.permission.BLUETOOTH_CONNECT);
        } else if (advice == Advice.BLUETOOTH_OFF) {
            try {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), ENABLE_BLUETOOTH);
            } catch (RuntimeException e) {
                open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
            }
        } else if (advice == Advice.NOT_PAIRED) {
            toast("Open Bluetooth settings on the laptop, too, then choose it here");
            open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS));
        }
    }

    private void pick() {
        startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), PICK);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        if (request != PICK || result != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        ClipData many = data.getClipData();
        if (many != null) for (int i = 0; i < many.getItemCount(); i++) uris.add(many.getItemAt(i).getUri());
        else if (data.getData() != null) uris.add(data.getData());
        SyncService.sendFiles(this, uris);
    }

    static String photoPermission() {
        return Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean granted(String permission) { return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED; }

    private void ask(String permission) {
        askedAt = SystemClock.uptimeMillis();
        requestPermissions(new String[] {permission}, 1);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        boolean yes = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        // After two refusals Android answers by itself without showing the question. Its settings still work.
        if (!yes && results.length > 0 && SystemClock.uptimeMillis() - askedAt < 400) openAppInfo();
        if (yes) SyncService.start(this);
        update();
    }

    // ------------------------------------------------------------ building blocks

    /** Something still to be set up; hidden once it is done. */
    private final class Step {
        final View view;
        final TextView detail;
        Step(LinearLayout group, int icon, String name, String about, String todo, View.OnClickListener action) {
            view = action(group, icon, name, about, action);
            TextView go = heading(todo, 15);
            go.setTextColor(getColor(R.color.primary));
            go.setPadding(dp(12), 0, 0, 0);
            ((LinearLayout) view).addView(go);
            detail = view.findViewWithTag("detail");
        }
        void missing(boolean yes) { show(view, yes); }
    }
}
