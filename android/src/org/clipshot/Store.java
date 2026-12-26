package org.clipshot;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** What this phone remembers about the paired laptop. */
final class Store {
    private final SharedPreferences prefs;

    Store(Context context) { prefs = context.getSharedPreferences("laptop", Context.MODE_PRIVATE); }

    void savePairing(Link.Paired p, String host) {
        // What someone has chosen on this phone stays, and which screenshots are done, if it is the same laptop.
        boolean same = p.fingerprint.equals(fingerprint()), rings = findable(), shots = sendsShots(), newest = newestFirst();
        long done = same ? shotsDone() : -1;
        int volume = alarmVolume();
        prefs.edit().clear().putString("fingerprint", p.fingerprint).putString("key", p.key)
                .putString("addresses", p.addresses).putString("host", host).putBoolean("findable", rings)
                .putBoolean("sendsShots", shots).putBoolean("newestFirst", newest).putLong("shotsDone", done)
                .putInt("alarmVolume", volume).commit(); // not in a moment: losing it means pairing again
    }

    /** What the laptop said about itself; it may have moved, or got a relay, since pairing. */
    void about(Map<String, String> a) {
        if (a.get("addresses") == null) return; // a laptop version before 2.0
        SharedPreferences.Editor e = prefs.edit();
        // A laptop without any network has none to tell; the old ones are still worth trying later.
        if (!a.get("addresses").isEmpty()) e.putString("addresses", a.get("addresses"));
        if (a.get("name") != null) e.putString("name", a.get("name"));
        e.putString("relay", a.getOrDefault("relay", "")).putString("room", a.getOrDefault("room", ""));
        String blue = a.getOrDefault("bluetooth", "");
        if (!blue.isEmpty()) e.putString("bluetooth", blue);
        e.putBoolean("waits", a.get("wait") != null).putBoolean("rings", a.get("rings") != null);
        e.apply();
    }

    Set<String> nearAddresses() {
        Set<String> all = new LinkedHashSet<>();
        all.add(host());
        for (String a : prefs.getString("addresses", "").split(",")) all.add(a);
        all.remove("");
        return all;
    }

    /** Whether the laptop answers a request for news after the time asked for; versions before 2.1 take 50 seconds. */
    boolean waits() { return prefs.getBoolean("waits", false); }

    /** Whether the laptop can ring this phone; versions before 2.5 can't. */
    boolean rings() { return prefs.getBoolean("rings", false); }
    /** Whether it may. Then the connection also stays open while the screen is off. */
    boolean findable() { return prefs.getBoolean("findable", true); }
    void findable(boolean f) { prefs.edit().putBoolean("findable", f).apply(); }
    /** The alarm volume to go back to after ringing, or -1. Stored, because the phone may be switched off meanwhile. */
    int alarmVolume() { return prefs.getInt("alarmVolume", -1); }
    void alarmVolume(int v) { prefs.edit().putInt("alarmVolume", v).commit(); }
    /** How the laptop's folders are sorted. */
    boolean newestFirst() { return prefs.getBoolean("newestFirst", false); }
    void newestFirst(boolean n) { prefs.edit().putBoolean("newestFirst", n).apply(); }

    boolean paired() { return key() != null; }
    String fingerprint() { return prefs.getString("fingerprint", null); }
    String key() { return prefs.getString("key", null); }
    String host() { return prefs.getString("host", ""); }
    void host(String h) { prefs.edit().putString("host", h).apply(); }
    String name() { return prefs.getString("name", "your laptop"); }
    /** Whether the laptop has introduced itself. */
    boolean met() { return prefs.contains("name"); }
    String relay() { return prefs.getString("relay", ""); }
    String room() { return prefs.getString("room", ""); }
    String bluetooth() { return prefs.getString("bluetooth", ""); }
    void bluetooth(String address) { prefs.edit().putString("bluetooth", address).apply(); }
    /** When this phone last said what would help to reach the laptop. */
    long advised() { return prefs.getLong("advised", 0); }
    void advised(long time) { prefs.edit().putLong("advised", time).apply(); }
    /** Whether new screenshots go to the laptop by themselves. */
    boolean sendsShots() { return prefs.getBoolean("sendsShots", true); }
    void sendsShots(boolean s) { prefs.edit().putBoolean("sendsShots", s).apply(); }
    boolean paused() { return prefs.getBoolean("paused", false); }
    void paused(boolean p) { prefs.edit().putBoolean("paused", p).apply(); }

    /** The number of the last screenshot before a pause; -1: there was none since the screenshots were last looked at. */
    long pausedAfter() { return prefs.getLong("pausedAfter", -1); }
    void pausedAfter(long id) { prefs.edit().putLong("pausedAfter", id).apply(); }
    /** When the last pause ended, in seconds. */
    long pauseEnded() { return prefs.getLong("pauseEnded", 0); }
    void pauseEnded(long when) { prefs.edit().putLong("pauseEnded", when).apply(); }
    long lastShot() { return prefs.getLong("lastShot", 0); }
    void lastShot(long id) { prefs.edit().putLong("lastShot", id).apply(); }

    /** Screenshots up to this photo number are on the laptop, or were not meant for it. -1: not known yet. */
    long shotsDone() { return prefs.getLong("shotsDone", -1); }
    void shotsDone(long id) { prefs.edit().putLong("shotsDone", id).apply(); }

    /** Where a file that is still being received is stored, to continue after an interruption. */
    String partial(String task) { return prefs.getString("partial-" + task, null); }
    void partial(String task, String uri) { prefs.edit().putString("partial-" + task, uri).apply(); }
    /** The tasks with a file that is only half here. */
    Set<String> partials() {
        Set<String> tasks = new LinkedHashSet<>();
        for (String name : prefs.getAll().keySet()) if (name.startsWith("partial-")) tasks.add(name.substring(8));
        return tasks;
    }
}
