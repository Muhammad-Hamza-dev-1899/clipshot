package org.clipshot;

import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.ConnectivityManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.format.DateUtils;
import android.text.format.Formatter;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The laptop's folders, as far as they were chosen there for this phone: look into them, search, fetch a file. */
public final class FilesActivity extends Page {
    /** Where someone is: a folder ("" is the list of the chosen ones), or the results of a search. */
    private static final class Place {
        final String at, name, words;
        int first; // where the list was scrolled to
        Place(String at, String name, String words) { this.at = at; this.name = name; this.words = words; }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final List<Place> trail = new ArrayList<>();
    private List<Link.Entry> entries = Collections.emptyList();
    private Store store;
    private int request;
    private TextView title, message;
    private Button sort, again;
    private EditText words;
    private ProgressBar busy;
    private ListView list;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        store = new Store(this);
        if (!store.paired()) {
            finish();
            return;
        }
        LinearLayout page = column();
        page.setFitsSystemWindows(true);

        LinearLayout top = header("");
        top.setPadding(dp(8), dp(12), dp(12), dp(4));
        title = top.findViewWithTag("title");
        sort = button("", false, v -> {
            store.newestFirst(!store.newestFirst());
            load();
        });
        top.addView(sort);
        page.addView(top);

        LinearLayout search = column();
        search.setPadding(dp(20), 0, dp(20), dp(8));
        words = input(search, "Find a file by its name", InputType.TYPE_CLASS_TEXT, 1003);
        words.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        words.setOnEditorActionListener((v, action, event) -> {
            search();
            return true;
        });
        words.setVisibility(View.GONE); // until there is something to search
        page.addView(search);

        LinearLayout middle = column();
        middle.setGravity(Gravity.CENTER_HORIZONTAL);
        middle.setPadding(dp(32), dp(40), dp(32), 0);
        busy = new ProgressBar(this);
        middle.addView(busy, new LinearLayout.LayoutParams(dp(40), dp(40)));
        message = label("", 16, R.color.faint);
        message.setGravity(Gravity.CENTER);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        middle.addView(message, spaced(0));
        again = button("Try again", true, v -> load());
        middle.addView(again, spaced(20));
        page.addView(middle);

        list = new ListView(this);
        list.setDivider(null);
        list.setAdapter(adapter);
        list.setSelector(android.R.color.transparent);
        page.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(page);
        list.requestFocus(); // not the keyboard at once

        if (saved != null) {
            String[] all = saved.getStringArray("trail");
            for (int i = 0; all != null && i + 2 < all.length; i += 3) trail.add(new Place(all[i], all[i + 1], all[i + 2]));
        }
        if (trail.isEmpty()) trail.add(new Place("", store.name(), null));
        load();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        List<String> all = new ArrayList<>();
        for (Place p : trail) Collections.addAll(all, p.at, p.name, p.words);
        out.putStringArray("trail", all.toArray(new String[0]));
    }

    @Override protected void onResume() {
        super.onResume();
        SyncService.watch(refresh);
        SyncService.start(this);
        refresh.run();
    }

    @Override protected void onPause() {
        SyncService.unwatch(refresh);
        super.onPause();
    }

    @Override protected void onDestroy() {
        loader.shutdownNow();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (trail.size() < 2) {
            super.onBackPressed();
            return;
        }
        if (trail.remove(trail.size() - 1).words != null) words.setText("");
        load();
    }

    /** Files that are being fetched change on their own. */
    private final Runnable refresh = () -> {
        for (int i = 0; i < list.getChildCount(); i++) {
            int at = list.getFirstVisiblePosition() + i;
            if (at < entries.size()) state(list.getChildAt(i), entries.get(at));
        }
    };

    private Place here() { return trail.get(trail.size() - 1); }

    private void open(Place place) {
        here().first = list.getFirstVisiblePosition();
        trail.add(place);
        load();
    }

    private void search() {
        String wanted = words.getText().toString().trim();
        if (wanted.isEmpty()) return;
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(words.getWindowToken(), 0);
        list.requestFocus();
        if (here().words != null) trail.remove(trail.size() - 1); // a second search replaces the first
        open(new Place("", "“" + wanted + "”", wanted));
    }

    // ------------------------------------------------------------ asking the laptop

    private void load() {
        Place place = here();
        int mine = ++request;
        boolean newest = store.newestFirst();
        title.setText(place.name);
        sort.setText(newest ? "Newest" : "A–Z");
        sort.setContentDescription(newest ? "Sorted by date. Sort by name" : "Sorted by name. Sort by date");
        sort.setVisibility(place.at.isEmpty() ? View.GONE : View.VISIBLE);
        show(Collections.emptyList());
        busy.setVisibility(View.VISIBLE);
        say(null, false);
        loader.execute(() -> {
            if (mine != request) return;
            List<Link.Entry> found = null;
            String problem = null;
            try {
                found = ask(place, newest);
            } catch (Link.Rejected e) {
                problem = "The laptop no longer knows this phone. Pair again.";
            } catch (Link.Refused e) {
                problem = e.getMessage() + ".";
            } catch (IOException | RuntimeException e) {
                Log.i("ClipShot", "no list: " + e);
                problem = "Can't reach " + store.name() + ". It has to be switched on and awake.";
            }
            List<Link.Entry> result = found;
            String said = problem;
            main.post(() -> {
                if (mine != request || isDestroyed()) return;
                busy.setVisibility(View.GONE);
                if (result == null) {
                    say(said, true);
                    return;
                }
                show(result);
                if (!result.isEmpty()) words.setVisibility(View.VISIBLE);
                list.setSelection(place.first);
                if (result.isEmpty()) {
                    say(place.words != null ? "No file or folder with that name in the folders this phone may open."
                            : !place.at.isEmpty() ? "This folder is empty."
                            : "No folder has been chosen for this phone yet.\n\nOn the laptop, open ClipShot (Super+Shift+V), "
                            + "then ☰ and “Folders the phone may open…”.", place.at.isEmpty() && place.words == null);
                }
            });
        });
    }

    private List<Link.Entry> ask(Place place, boolean newest) throws IOException {
        if (store.paused()) throw new Link.Refused("ClipShot is paused. Resume it first");
        Routes routes = Routes.get(this);
        Link.Route to = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            to = routes.find(to); // the second time, the one that failed is not taken again unchecked
            if (to == null) break;
            try {
                return place.words != null ? routes.link().find(to, place.words) : routes.link().folder(to, place.at, newest);
            } catch (Link.Rejected | Link.Refused e) {
                throw e;
            } catch (IOException e) {
                Log.i("ClipShot", "asking again: " + e);
            }
        }
        throw new Link.Unreachable();
    }

    private void say(String text, boolean retry) {
        message.setText(text == null ? "" : text);
        message.setVisibility(text == null ? View.GONE : View.VISIBLE);
        again.setVisibility(retry ? View.VISIBLE : View.GONE);
        ((View) message.getParent()).setVisibility(text == null && busy.getVisibility() == View.GONE ? View.GONE : View.VISIBLE);
    }

    private void show(List<Link.Entry> found) {
        entries = found;
        adapter.notifyDataSetChanged();
        if (!found.isEmpty()) say(null, false);
        list.setVisibility(found.isEmpty() ? View.GONE : View.VISIBLE);
    }

    // ------------------------------------------------------------ the list

    private final BaseAdapter adapter = new BaseAdapter() {
        @Override public int getCount() { return entries.size(); }
        @Override public Object getItem(int i) { return entries.get(i); }
        @Override public long getItemId(int i) { return i; }
        @Override public View getView(int i, View old, ViewGroup parent) {
            View view = old != null ? old : line();
            Link.Entry e = entries.get(i);
            ImageView icon = view.findViewWithTag("icon");
            icon.setImageResource(e.folder ? R.drawable.ic_folder : Inbox.type(e.name).startsWith("image/")
                    ? R.drawable.ic_pictures : R.drawable.ic_file);
            ((TextView) view.findViewWithTag("name")).setText(e.name);
            view.setOnClickListener(v -> tapped(e));
            state(view, e);
            return view;
        }
    };

    private View line() {
        LinearLayout box = column();
        View line = action(box, R.drawable.ic_file, "", "", v -> { });
        box.removeView(line);
        TextView name = line.findViewWithTag("name");
        name.setMaxLines(2);
        name.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        ((LinearLayout) line).getChildAt(0).setTag("icon");
        ImageView mark = new ImageView(this);
        mark.setTag("mark");
        mark.setImageResource(R.drawable.ic_check);
        mark.setImageTintList(ColorStateList.valueOf(getColor(R.color.primary)));
        mark.setContentDescription("On this phone");
        ((LinearLayout) line).addView(mark, new LinearLayout.LayoutParams(dp(24), dp(24)));
        ImageView stop = iconButton(R.drawable.ic_close, "Stop", v -> { });
        stop.setTag("stop");
        LinearLayout.LayoutParams edge = new LinearLayout.LayoutParams(-2, -2);
        edge.setMarginEnd(-dp(12));
        ((LinearLayout) line).addView(stop, edge);
        return line;
    }

    private static Link.Task task(Link.Entry e) { return Link.Task.fetch(e.at, e.name, e.size, e.time); }

    /** What it says below the name: size and date, or how far the fetching is. */
    private void state(View view, Link.Entry e) {
        SyncService.Fetch f = e.folder ? null : SyncService.fetches.get(task(e).id);
        String about = (e.folder ? "" : Formatter.formatShortFileSize(this, e.size) + " · ")
                + DateUtils.formatDateTime(this, e.time * 1000, DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_ABBREV_MONTH);
        if (!e.where.isEmpty()) about += " · in " + e.where;
        if (here().at.isEmpty() && here().words == null) about = "Folder";
        if (f != null) {
            about = f.uri != null ? "On this phone, in Download/ClipShot. Tap to open." : f.problem != null ? f.problem
                    : f.percent < 0 ? "Waiting for its turn…" : "Fetching… " + f.percent + "%";
        }
        set(view.findViewWithTag("detail"), about);
        show(view.findViewWithTag("mark"), f != null && f.uri != null);
        View stop = view.findViewWithTag("stop");
        show(stop, f != null && f.uri == null && f.problem == null);
        describe(stop, "Stop " + e.name);
        stop.setOnClickListener(v -> SyncService.cancel(this, task(e).id));
    }

    private void tapped(Link.Entry e) {
        if (e.folder) {
            open(new Place(e.at, e.name, null));
            return;
        }
        SyncService.Fetch f = SyncService.fetches.get(task(e).id);
        if (f != null && f.uri != null) {
            if (!view(f.uri, e.name)) SyncService.fetches.remove(task(e).id); // deleted meanwhile: fetch it again
            return;
        }
        if (f != null && f.problem == null) return; // on its way
        Link.Route now = Routes.get(this).current();
        boolean slow = now != null && now.kind == Link.Route.BLUETOOTH && e.size > 3_000_000;
        boolean costly = !slow && e.size > 20_000_000 && getSystemService(ConnectivityManager.class).isActiveNetworkMetered();
        if (!slow && !costly) {
            SyncService.fetch(this, e);
            return;
        }
        String size = Formatter.formatShortFileSize(this, e.size);
        new AlertDialog.Builder(this).setTitle("Fetch " + e.name + "?")
                .setMessage(slow ? "It has " + size + ". Over Bluetooth that takes about " + Math.max(2, e.size / 1_800_000)
                        + " minutes; Wi-Fi is much faster." : "It has " + size + ", and you may be paying for this connection.")
                .setPositiveButton("Fetch", (d, w) -> SyncService.fetch(this, e)).setNegativeButton("Cancel", null).show();
    }
}
