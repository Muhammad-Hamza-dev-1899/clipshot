package org.clipshot;

import android.Manifest;
import android.app.AlarmManager;
import android.app.DownloadManager;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.database.Cursor;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Log;
import android.webkit.MimeTypeMap;
import android.widget.Toast;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs all the time: sends screenshots and files to the laptop, and receives what the laptop copies or sends. */
public final class SyncService extends Service {
    private static final String TAG = "ClipShot";
    private static final String CHANNEL = "sync", ASKS = "asks";
    private static final String PAUSE = "org.clipshot.PAUSE";
    private static final String RESUME = "org.clipshot.RESUME";
    private static final String FILES = "org.clipshot.FILES";
    private static final String OLDER = "org.clipshot.OLDER";
    private static final String CANCEL = "org.clipshot.CANCEL";
    private static final String FETCH = "org.clipshot.FETCH";
    private static final String FOUND = "org.clipshot.FOUND";
    private static final String LOOK = "org.clipshot.LOOK";
    private static final int HELP_ID = 30, RING_ID = 31;
    /** The connection, and what happened last (null: nothing since it was made or lost). */
    static volatile State state = State.off();
    static volatile String event;
    private static volatile int waitingShots, waitingFiles;
    static volatile boolean ringing;
    /** The laptop's disk was full at the last attempt to send something. */
    static volatile boolean full;

    // -------- for the app's screens

    private static final Set<Runnable> watchers = new CopyOnWriteArraySet<>();
    private static final AtomicBoolean telling = new AtomicBoolean();
    private static final Handler screens = new Handler(Looper.getMainLooper());

    /** From now on {@code r} runs on the main thread whenever something has changed that a screen may show. */
    static void watch(Runnable r) { watchers.add(r); }
    static void unwatch(Runnable r) { watchers.remove(r); }

    static void changed() {
        if (watchers.isEmpty() || !telling.compareAndSet(false, true)) return;
        screens.postDelayed(() -> {
            telling.set(false);
            for (Runnable r : watchers) r.run();
        }, 50);
    }

    /** What is on its way. The new and the older screenshots are one line each. */
    static final Moves moves = new Moves(SyncService::changed);
    private static final String SHOTS = "new screenshots", OLD_SHOTS = "older screenshots";
    /** The ids of what someone no longer wants. Whoever is working on it looks here. */
    private static final Set<String> cancelled = ConcurrentHashMap.newKeySet();

    /** Something the laptop copied or sent. Texts are in memory only, a picture is in this app's private cache. */
    static final class Got {
        final String name, text;
        final Uri uri;
        final long when = System.currentTimeMillis();
        Got(String name, String text, Uri uri) { this.name = name; this.text = text; this.uri = uri; }
        private boolean file() { return text == null && !name.isEmpty(); }
    }
    private static final int MOST_GOT = 5;
    private static List<Got> got = new ArrayList<>();

    /** The last few, newest first. Like the clipboard, it forgets texts and pictures after an hour. */
    static synchronized List<Got> got() {
        got.removeIf(g -> !g.file() && System.currentTimeMillis() - g.when > ImageProvider.LIFETIME_MS);
        return new ArrayList<>(got);
    }

    private static void got(Got now) {
        synchronized (SyncService.class) {
            // Of the pictures, only the last one is still there to be pasted.
            got.removeIf(g -> now.text != null ? now.text.equals(g.text)
                    : now.file() ? now.uri.equals(g.uri) : g.uri != null && !g.file());
            got.add(0, now);
            if (got.size() > MOST_GOT) got.remove(MOST_GOT);
        }
        changed();
    }

    /** A file being fetched from the laptop's folders, for the screen that shows them. */
    static final class Fetch {
        volatile int percent = -1; // -1: its turn hasn't come yet
        volatile Uri uri;
        volatile String problem;
    }
    static final Map<String, Fetch> fetches = new ConcurrentHashMap<>();

    /** Text or an image to send. Kept in memory only. {@code quiet}: sent by itself, so no message about it. */
    static final class Outgoing {
        final String text;
        final byte[] image;
        final boolean quiet;
        final long born = System.currentTimeMillis();
        Outgoing(String text, byte[] image, boolean quiet) { this.text = text; this.image = image; this.quiet = quiet; }
    }

    /** A file on its way to the laptop. Its id lets an interrupted upload continue. */
    private static final class OutFile {
        final String id, kind;
        final Uri uri;
        final long born;
        volatile File copy; // this app's own, once there is one; see Waiting
        volatile String name = "file";
        long size = -1;
        OutFile(Uri uri) {
            this.id = java.util.UUID.randomUUID().toString(); this.kind = "file"; this.uri = uri;
            this.born = System.currentTimeMillis();
        }
        OutFile(Waiting.Item kept) {
            id = kept.id; kind = kept.kind; uri = null; born = kept.born; copy = kept.file; name = kept.name;
            size = kept.file.length();
        }
    }

    /** The text last shared in either direction, so that it isn't sent back and forth. */
    static volatile String lastText;

    private static final ConcurrentLinkedQueue<Outgoing> outgoing = new ConcurrentLinkedQueue<>();

    private final ConcurrentLinkedQueue<OutFile> outFiles = new ConcurrentLinkedQueue<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object wake = new Object();
    private final Retry retry = new Retry();
    private boolean kicked;
    private volatile boolean running;
    private Store store;
    private Routes routes;
    private PowerManager power;
    private ExecutorService files;
    private PowerManager.WakeLock awake, awakeShots, awakeHealth;
    private volatile long todoSeen;
    private HandlerThread sender, scout;
    private Handler sendHandler, scoutHandler;
    private ClipData waitingForUnlock;
    private volatile boolean skipMissed;
    private Waiting waitingRoom;
    private Ringer ringer;
    private ExecutorService quick; // for ringing, which can't wait until a big file is through
    private PowerManager.WakeLock awakeNap;
    private Knock door;

    static void start(Context c) {
        if (!new Store(c).paired()) return;
        try {
            c.startForegroundService(new Intent(c, SyncService.class));
        } catch (RuntimeException e) {
            Log.w(TAG, "could not start", e);
        }
    }

    static void send(Context c, Outgoing item) {
        outgoing.add(item);
        start(c);
    }

    static void sendFiles(Context c, List<Uri> uris) {
        if (uris.isEmpty()) return;
        ClipData all = ClipData.newRawUri("files", uris.get(0));
        for (Uri u : uris.subList(1, uris.size())) all.addItem(new ClipData.Item(u));
        // The permission to read these files belongs to a screen that is about to close; this passes it on.
        Intent intent = new Intent(c, SyncService.class).setAction(FILES).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(all);
        c.startForegroundService(intent);
    }

    static void sendOlder(Context c, int days) {
        c.startForegroundService(new Intent(c, SyncService.class).setAction(OLDER).putExtra("days", days));
    }

    /** Fetches a file from the laptop's folders. Asked for again after a failure, it goes on where it stopped. */
    static void fetch(Context c, Link.Entry e) {
        Link.Task task = Link.Task.fetch(e.at, e.name, e.size, e.time);
        cancelled.remove(task.id);
        fetches.put(task.id, new Fetch());
        moves.add(task.id, e.name, false);
        c.startForegroundService(new Intent(c, SyncService.class).setAction(FETCH).putExtra("at", e.at)
                .putExtra("name", e.name).putExtra("size", e.size).putExtra("time", e.time));
    }

    /** Takes something off the list of what is on its way, also in the middle of it. */
    static void cancel(Context c, String id) {
        String name = "";
        for (Moves.Move m : moves.list()) if (m.id.equals(id)) name = m.name;
        cancelled.add(id);
        moves.end(id);
        fetches.remove(id);
        c.startForegroundService(new Intent(c, SyncService.class).setAction(CANCEL).putExtra("id", id).putExtra("name", name));
    }

    /** Whoever opens the app or taps the button has found the phone. */
    static void found(Context c) {
        if (ringing) c.startForegroundService(new Intent(c, SyncService.class).setAction(FOUND));
    }

    /** The files that wait for one laptop are not meant for another one. */
    static void discardAll(Context c) {
        new Waiting(new File(c.getFilesDir(), "waiting")).clear();
        fetches.clear();
        synchronized (SyncService.class) { got.clear(); }
    }

    static void setPaused(Context c, boolean paused) {
        c.startForegroundService(pauseIntent(c, paused));
    }

    private static Intent pauseIntent(Context c, boolean paused) {
        return new Intent(c, SyncService.class).setAction(paused ? PAUSE : RESUME);
    }

    /** What still has to reach the laptop, in words, or null. */
    static String waiting() { return State.waiting(waitingShots, waitingFiles); }

    static boolean canReadPhotos(Context c) {
        String p = Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_IMAGES
                : Manifest.permission.READ_EXTERNAL_STORAGE;
        return c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    // ------------------------------------------------------------ lifecycle

    @Override public void onCreate() {
        super.onCreate();
        store = new Store(this);
        NotificationChannel channel = new NotificationChannel(CHANNEL, "Connection",
                NotificationManager.IMPORTANCE_LOW);
        channel.setShowBadge(false);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
        getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel(ASKS,
                "Files and screen sharing", NotificationManager.IMPORTANCE_HIGH));
        state = store.paused() ? State.paused() : State.searching();
        event = null;
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(1, notification());
        }
        try {
            routes = Routes.get(this);
            routes.link();
        } catch (IOException e) {
            Log.e(TAG, "no pairing", e);
            stopSelf();
            return;
        }
        running = true;
        ImageProvider.clean(this);
        power = getSystemService(PowerManager.class);
        files = Executors.newSingleThreadExecutor();
        quick = Executors.newSingleThreadExecutor();
        waitingRoom = new Waiting(new File(getFilesDir(), "waiting"));
        for (Waiting.Item kept : waitingRoom.all()) {
            outFiles.add(new OutFile(kept));
            moves.add(kept.id, kept.name, true);
        }
        count();
        ringer = new Ringer(this, store, this::ringing);
        awakeNap = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "clipshot:nap");
        awakeNap.setReferenceCounted(false);
        awake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "clipshot:files");
        awake.setReferenceCounted(false);
        awakeShots = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "clipshot:screenshots");
        awakeShots.setReferenceCounted(false);
        awakeHealth = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "clipshot:battery");
        awakeHealth.setReferenceCounted(false);

        sender = new HandlerThread("sender");
        sender.start();
        sendHandler = new Handler(sender.getLooper());
        scout = new HandlerThread("scout");
        scout.start();
        scoutHandler = new Handler(scout.getLooper());
        getContentResolver().registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, photos);

        IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screen, filter);
        filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(AudioManager.RINGER_MODE_CHANGED_ACTION);
        filter.addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        registerReceiver(health, filter);
        filter = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        registerReceiver(bluetooth, filter);
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        manager.registerDefaultNetworkCallback(network);
        // A Wi-Fi without internet never becomes Android's default, but may well have the laptop on it.
        manager.registerNetworkCallback(new NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), wifi);

        routes.listener = () -> {
            if (routes.current() == null) return; // whoever waits on the old one notices that by itself
            kick();
            improveSoon();
        };
        openDoor();
        new Thread(this::receiveLoop, "receiver").start();
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (!running) return START_NOT_STICKY;
        String action = intent == null ? null : intent.getAction();
        if (LOOK.equals(action)) {
            lookAgain();
            return START_STICKY;
        }
        if (FOUND.equals(action)) {
            quick.execute(ringer::stop);
            return START_STICKY;
        }
        if (PAUSE.equals(action) && !store.paused()) {
            if (store.pausedAfter() < 0) store.pausedAfter(Math.max(newestShot, store.shotsDone()));
            store.paused(true);
            show(State.paused());
            closeDoor();
            quick.execute(ringer::stop); // paused, it wouldn't hear that the laptop wants it to stop
            CastService.end(this); // nobody sees anything during a pause; WatchActivity closes by itself
            regroup(true);
            tellHealth();
        } else if (RESUME.equals(action) && store.paused()) {
            skipMissed = true; // what was copied during the pause stays private
            store.pauseEnded(System.currentTimeMillis() / 1000);
            store.paused(false);
            openDoor();
            show(State.searching());
        }
        if (FILES.equals(action) && intent.getClipData() != null) {
            for (int i = 0; i < intent.getClipData().getItemCount(); i++) {
                Uri uri = intent.getClipData().getItemAt(i).getUri();
                if (uri == null) continue;
                OutFile f = new OutFile(uri);
                outFiles.add(f);
                moves.add(f.id, "File", true);
                Tunnel.thread(() -> name(f)); // the app it comes from may take a moment to answer
            }
            count();
            files.execute(this::sendFiles);
        } else if (CANCEL.equals(action)) {
            cancel(intent.getStringExtra("id"));
            note("Stopped: " + intent.getStringExtra("name"));
            return START_STICKY;
        } else if (FETCH.equals(action)) {
            Link.Task task = Link.Task.fetch(intent.getStringExtra("at"), intent.getStringExtra("name"),
                    intent.getLongExtra("size", 0), intent.getLongExtra("time", 0));
            files.execute(() -> fetch(task));
        } else if (OLDER.equals(action)) {
            olderDays = Math.max(olderDays, intent.getIntExtra("days", 1));
            cancelled.remove(OLD_SHOTS);
            moves.add(OLD_SHOTS, "Older screenshots", true);
            files.execute(this::sendOlder);
        }
        sendHandler.post(this::sendOutgoing);
        if (waitingShots > 0 && !store.sendsShots()) sendHandler.post(findNew); // takes them off the list
        main.post(() -> regroup(false)); // whether the laptop may ring this phone could have been changed
        // The app was opened: look again, or make sure that the laptop is still there.
        if (state.kind == State.Kind.LOST) show(State.searching());
        else if (state.kind == State.Kind.CONNECTED) routes.doubt();
        tryNow();
        return START_STICKY;
    }

    @Override public void onDestroy() {
        if (running) {
            running = false;
            closeDoor();
            getContentResolver().unregisterContentObserver(photos);
            unregisterReceiver(screen);
            unregisterReceiver(bluetooth);
            unregisterReceiver(health);
            getSystemService(AlarmManager.class).cancel(look());
            quick.shutdownNow();
            ringer.stop();
            awakeNap.release();
            getSystemService(ConnectivityManager.class).unregisterNetworkCallback(network);
            getSystemService(ConnectivityManager.class).unregisterNetworkCallback(wifi);
            routes.listener = null;
            routes.recheck();
            sender.quitSafely();
            scout.quitSafely();
            files.shutdownNow();
            awake.release();
            awakeShots.release();
            kick();
        }
        state = State.off();
        event = null;
        waitingShots = waitingFiles = 0;
        ringing = full = false;
        moves.clear();
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private final BroadcastReceiver screen = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            ImageProvider.clean(c); // the timer below stands still while the phone sleeps
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                if (napsAllowed()) awakeNap.acquire(8000); // long enough to begin the nap
                regroup(false);
                kick();
                return;
            }
            if (Intent.ACTION_USER_PRESENT.equals(intent.getAction())) {
                if (ringer.on()) quick.execute(ringer::stop); // whoever unlocks it has found it
                if (waitingForUnlock != null) copy(waitingForUnlock);
            }
            regroup(false);
            retry.nudge();
            kick();
            tellHealth();
            improveSoon();
        }
    };

    private final BroadcastReceiver bluetooth = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            int now = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
            int bond = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
            if (now == BluetoothAdapter.STATE_ON || bond == BluetoothDevice.BOND_BONDED) tryNow();
            else if (now == BluetoothAdapter.STATE_OFF && state.kind == State.Kind.LOST) lost();
        }
    };

    // ------------------------------------------------------------ how this phone is doing

    private String gist = "", news = "";

    private final BroadcastReceiver health = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            boolean important = false;
            if (Intent.ACTION_BATTERY_CHANGED.equals(intent.getAction())) {
                String now = Health.gist(intent), what = Health.news(intent);
                if (now.equals(gist)) return;
                gist = now;
                important = !what.equals(news);
                news = what;
            }
            // With the screen off, waking the radio for every percent costs more than it is worth. See receiveLoop.
            if (important || power.isInteractive()) tellHealth();
        }
    };

    private void tellHealth() { sendHandler.post(this::sendHealth); }

    private String toldHealth = "";
    private long toldAt;

    /** Not worth looking for the laptop: it hears it as soon as there is a connection again. */
    private synchronized void sendHealth() {
        Link.Route to = routes.current();
        // The last word before a pause is that there is one, and that it doesn't ring.
        if (to == null || store.paused() && toldHealth.contains("\npaused=1") && toldHealth.endsWith("\nringing=0")) return;
        String now = Health.report(this, ringer.on());
        if (now == null || now.equals(toldHealth) && SystemClock.elapsedRealtime() - toldAt < 5 * 60_000) return;
        awakeHealth.acquire(20_000);
        try {
            link().report(to, now);
            toldHealth = now;
            toldAt = SystemClock.elapsedRealtime();
        } catch (IOException | RuntimeException e) {
            Log.i(TAG, "could not tell the battery level: " + e);
        } finally {
            awakeHealth.release();
        }
    }

    private synchronized void forgetHealth() { toldHealth = ""; }

    // ------------------------------------------------------------ connection

    private final ConnectivityManager.NetworkCallback network = new NetworkChange(), wifi = new NetworkChange();

    private final class NetworkChange extends ConnectivityManager.NetworkCallback {
        @Override public void onAvailable(Network n) {
            tryNow();
            // Screenshots taken out of reach may get through now, even with the screen off.
            sendHandler.removeCallbacks(findNew);
            sendHandler.postDelayed(findNew, 1000);
            scoutHandler.postDelayed(SyncService.this::improveNow, 500);
            improveSoon();
        }

        @Override public void onLost(Network n) {
            // Without this, a request that waits for news might only find out after its time limit.
            Link.Route now = routes.current();
            if (now != null && now.kind == Link.Route.NEAR) routes.recheck();
        }
    }

    private static final long IMPROVE_MS = 20_000, IMPROVE_MOST_MS = 5 * 60_000;
    private volatile long improveIn = IMPROVE_MS;

    /**
     * On Bluetooth or over the internet: looks whether there is a shared network again. A new Wi-Fi is noticed anyway, so
     * this is for the laptop coming into the one this phone is in, and gets rarer as long as nothing changes.
     */
    private final Runnable improve = new Runnable() {
        @Override public void run() {
            if (!running || !couldImprove()) return; // starts again with improveSoon
            improveNow();
            improveIn = Math.min(improveIn * 2, IMPROVE_MOST_MS);
            scoutHandler.postDelayed(this, improveIn);
        }
    };

    private void improveSoon() {
        scoutHandler.removeCallbacks(improve);
        improveIn = IMPROVE_MS;
        scoutHandler.postDelayed(improve, improveIn);
    }

    private boolean couldImprove() {
        Link.Route now = routes.current();
        return now != null && now.kind != Link.Route.NEAR && power.isInteractive() && !store.paused();
    }

    private void improveNow() {
        if (!couldImprove()) return;
        try {
            routes.improve();
        } catch (Link.Rejected | RuntimeException e) {
            Log.i(TAG, "no better route: " + e);
        }
    }

    /** Something changed that may help, so don't wait for the next attempt. */
    private void tryNow() {
        retry.reset();
        kick();
    }

    private void kick() {
        synchronized (wake) {
            kicked = true;
            wake.notifyAll();
        }
    }

    private void pause(long ms) {
        synchronized (wake) {
            long end = SystemClock.elapsedRealtime() + ms;
            while (!kicked && running) {
                long left = end - SystemClock.elapsedRealtime();
                if (left <= 0) break;
                try {
                    wake.wait(left);
                } catch (InterruptedException e) {
                    return;
                }
            }
            kicked = false;
        }
    }

    // ------------------------------------------------------------ laptop -> phone

    // With the screen off nobody pastes, so nothing is fetched. But the laptop may want to ring this phone. For that, one
    // request waits there for minutes, and the phone sleeps: the answer wakes it, as a chat message would. Then it asks
    // again. An alarm is only needed for when no answer comes, because the laptop is gone. When it is back, it knocks.

    /** Over the internet, some network in between may forget a connection that is silent for longer than this. */
    private static int napSeconds(Link.Route to) { return to.kind == Link.Route.FAR ? 300 : 540; }

    private void openDoor() {
        if (door != null || store.paused()) return;
        try {
            door = new Knock(Link.PORT, store.key(), this::knocked);
        } catch (IOException e) {
            Log.w(TAG, "can't hear the laptop knock", e); // then it takes until the next look
        }
    }

    private void closeDoor() {
        if (door != null) door.close();
        door = null;
    }

    /** The laptop is back, and got no request from this phone. So what this phone thinks it is waiting for is void. */
    private void knocked() {
        if (!running || !power.isInteractive() && !napsAllowed()) return;
        awakeNap.acquire(20_000);
        Log.i(TAG, "the laptop knocks");
        retry.reset();
        if (napping != null) routes.recheck();
        else kick();
    }

    /** What the running request waits for: true only ringing, false everything, null: none is running. */
    private volatile Boolean napping;
    private volatile boolean onPurpose;
    private volatile long napEnds;
    private long ringSeen;
    private int missed;

    private boolean napsAllowed() { return store.findable() && store.rings() && !store.paused(); }

    private boolean wantsNap() {
        return !power.isInteractive() && (waitingShots + waitingFiles == 0 || retry.tired());
    }

    /** Ends the running request when it waits for the wrong things: the screen went on or off. {@code always}: anyway. */
    private void regroup(boolean always) {
        Boolean now = napping;
        if (!running || now == null || !always && now == wantsNap() && (!now || napsAllowed())) return;
        onPurpose = true;
        routes.recheck();
        // It may have been a moment before the request really began.
        main.postDelayed(() -> regroup(false), 700);
    }

    private PendingIntent look() {
        return PendingIntent.getForegroundService(this, 4, new Intent(this, SyncService.class).setAction(LOOK),
                PendingIntent.FLAG_IMMUTABLE);
    }

    private void lookIn(long ms) {
        getSystemService(AlarmManager.class).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + ms, look());
    }

    /** The alarm: either the laptop was away and may be back, or it has left without a word. */
    private void lookAgain() {
        if (power.isInteractive()) return;
        awakeNap.acquire(40_000);
        Boolean now = napping;
        if (now == null) kick();
        else if (now && SystemClock.elapsedRealtime() > napEnds + 30_000) routes.recheck();
    }

    private boolean radioOff() {
        BluetoothAdapter blue = Routes.adapter(this);
        return getSystemService(ConnectivityManager.class).getActiveNetwork() == null && (blue == null || !blue.isEnabled());
    }

    private void receiveLoop() {
        Link.Route failed = null, shown = null;
        while (running) {
            // Turning the screen on wakes this up at once.
            boolean nap = wantsNap();
            if (store.paused() || nap && !napsAllowed()) {
                pause(15 * 60_000);
                continue;
            }
            if (nap) awakeNap.acquire(40_000);
            Link.Route to = null;
            long began = System.nanoTime();
            try {
                to = routes.find(failed);
                failed = null;
                if (store.paused()) continue;
                if (to == null) {
                    lost();
                    if (nap) {
                        // 15 and 30 minutes, 1 hour, then every 2. Without any radio, only its return can help.
                        if (radioOff()) getSystemService(AlarmManager.class).cancel(look());
                        else lookIn((15L << Math.min(missed++, 3)) * 60_000);
                        awakeNap.release();
                        pause(3 * 3_600_000L);
                    } else {
                        pause(retry.next(waitingShots + waitingFiles > 0));
                    }
                    continue;
                }
                missed = 0;
                if (to != shown || state.kind != State.Kind.CONNECTED) {
                    shown = to;
                    connected(to);
                }
                Link link = routes.link();
                if (skipMissed) {
                    store.lastShot(Math.max(store.lastShot(), link.latest(to)));
                    skipMissed = false;
                }
                began = System.nanoTime();
                onPurpose = false;
                Link.Shot shot;
                try {
                    int seconds = !nap ? 0 : napSeconds(to);
                    if (nap) {
                        sendHealth(); // the radio is awake anyway
                        napEnds = SystemClock.elapsedRealtime() + seconds * 1000L;
                        lookIn((seconds + 60) * 1000L);
                        awakeNap.acquire(to.kind == Link.Route.NEAR ? 2000 : 6000); // until the question is on its way
                    }
                    napping = nap;
                    if (nap != wantsNap()) continue; // changed just now
                    // How long it waits is also how long it takes to notice that the laptop is gone.
                    shot = nap ? link.nap(to, ringSeen, seconds) : link.next(to, store.lastShot(), todoSeen,
                            !store.waits() ? 50 : to.kind == Link.Route.NEAR && MainActivity.visible ? 8 : 30);
                } finally {
                    napping = null;
                }
                retry.reset();
                pausedThere(link.paused);
                if (shot == null || store.paused()) continue;
                if (shot.todo()) {
                    ringSeen = Math.max(ringSeen, shot.id);
                    if (nap) awakeNap.acquire(40_000);
                    else todoSeen = shot.id;
                    quick.execute(this::doRing);
                    if (!nap) files.execute(this::doTodo);
                    continue;
                }
                ClipData clip;
                if (shot.text != null) {
                    lastText = shot.text;
                    got(new Got("", shot.text, null));
                    clip = ClipData.newPlainText("Laptop text", shot.text); // never written to storage
                } else {
                    Uri picture = ImageProvider.save(this, shot);
                    got(new Got("", null, picture));
                    clip = ClipData.newUri(getContentResolver(), "Laptop image", picture);
                    main.postDelayed(() -> ImageProvider.clean(this), ImageProvider.LIFETIME_MS + 1000);
                }
                store.lastShot(shot.id);
                main.post(() -> copy(clip));
            } catch (Link.Rejected e) {
                show(State.forgotten());
                quick.execute(ringer::stop); // that laptop can't any more
                pause(5 * 60_000);
            } catch (IOException | RuntimeException e) {
                if (!running) return;
                if (onPurpose) {
                    onPurpose = false;
                    continue;
                }
                Log.i(TAG, "connection lost: " + e);
                failed = to;
                // When it worked for a while, or another route is in use already, go on at once.
                boolean quick = System.nanoTime() - began < 3_000_000_000L && to == routes.current();
                pause(quick ? retry.next(true) : 100);
            }
        }
    }

    private volatile boolean pausedThere;

    /** Whether sharing is paused on the laptop. What is meant for it waits then, and goes out by itself afterwards. */
    private synchronized void pausedThere(boolean now) {
        if (now == pausedThere) return;
        pausedThere = now;
        Link.Route to = routes.current();
        if (to == null || state.kind != State.Kind.CONNECTED) return; // connected() will say it
        if (now) show(State.connected(store.name(), to, true));
        else connected(to);
    }

    private void connected(Link.Route r) {
        show(State.connected(store.name(), r, pausedThere));
        getSystemService(NotificationManager.class).cancel(HELP_ID);
        // Whatever could not be sent or fetched so far
        sendHandler.removeCallbacks(findNew);
        sendHandler.post(this::forgetHealth); // the laptop may have been restarted
        sendHandler.post(this::sendHealth);
        sendHandler.post(this::sendOutgoing);
        sendHandler.post(findNew);
        quick.execute(this::doRing);
        files.execute(this::doTodo);
        files.execute(this::sendFiles);
        files.execute(this::sendOlder);
    }

    private void lost() {
        show(State.lost(Routes.advice(this)));
        if (advised != state.advice) getSystemService(NotificationManager.class).cancel(HELP_ID); // it says something else
        String waiting = waiting();
        // The person took a screenshot and nothing happens on the laptop: say what would help, but not again and again.
        if (waiting == null || state.advice.button == null || MainActivity.visible) return;
        if (System.currentTimeMillis() - store.advised() < 12 * 3_600_000L) return;
        store.advised(System.currentTimeMillis());
        advised = state.advice;
        getSystemService(NotificationManager.class).notify(HELP_ID, message(ASKS).setContentTitle(waiting).setContentText(state.detail)
                .setStyle(new Notification.BigTextStyle().bigText(state.detail)).setContentIntent(help()).setAutoCancel(true)
                .addAction(new Notification.Action.Builder(null, state.advice.button, help()).build()).build());
    }

    private PendingIntent help() {
        return PendingIntent.getActivity(this, HELP_ID, new Intent(this, MainActivity.class).setAction(MainActivity.HELP)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE);
    }

    private void copy(ClipData clip) {
        if (getSystemService(KeyguardManager.class).isDeviceLocked()) {
            waitingForUnlock = clip;
            return;
        }
        waitingForUnlock = null;
        try {
            getSystemService(ClipboardManager.class).setPrimaryClip(clip);
            note(clip.getDescription().getLabel() + " copied. Long-press to paste.");
        } catch (RuntimeException e) {
            Log.w(TAG, "clipboard refused", e);
            note(clip.getItemAt(0).getText() == null ? "Received, but Android didn't let it be copied"
                    : "Android refused what the laptop copied (too big?)");
        }
    }

    // ------------------------------------------------------------ phone -> laptop

    private final ContentObserver photos = new ContentObserver(main) {
        @Override public void onChange(boolean self) {
            sendHandler.removeCallbacks(findNew);
            sendHandler.postDelayed(findNew, 150);
        }
    };

    private final Runnable findNew = this::sendNewScreenshots;

    private static final class Photo {
        final long id, added, size;
        final String name;
        Photo(long id, long added, long size, String name) {
            this.id = id; this.added = added; this.size = size; this.name = name;
        }
    }

    /** Screenshots matching the condition, oldest first. */
    private List<Photo> screenshots(String where, long value) {
        boolean modern = Build.VERSION.SDK_INT >= 29;
        String folder = modern ? MediaStore.Images.Media.RELATIVE_PATH : MediaStore.Images.Media.DATA;
        List<Photo> found = new ArrayList<>();
        try (Cursor c = getContentResolver().query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                new String[] {MediaStore.Images.Media._ID, folder, MediaStore.Images.Media.DATE_ADDED,
                        MediaStore.Images.Media.SIZE, MediaStore.Images.Media.DISPLAY_NAME},
                where + (modern ? " AND is_pending=0" : ""),
                new String[] {String.valueOf(value)}, MediaStore.Images.Media._ID)) {
            while (c != null && c.moveToNext()) {
                String path = c.getString(1);
                if (path == null || !path.toLowerCase(Locale.ROOT).contains("screenshot")) continue;
                found.add(new Photo(c.getLong(0), c.getLong(2), c.getLong(3), String.valueOf(c.getString(4))));
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "could not look for screenshots", e);
        }
        return found;
    }

    /** Sends every screenshot since the last one that arrived, so nothing taken out of reach is lost. */
    private void sendNewScreenshots() {
        if (!canReadPhotos(this)) return;
        long done = store.shotsDone();
        if (done < 0) {
            // First run: what was taken before pairing stays here unless asked for.
            List<Photo> old = screenshots(MediaStore.Images.Media.DATE_ADDED + "<?", System.currentTimeMillis() / 1000 - 60);
            done = old.isEmpty() ? 0 : old.get(old.size() - 1).id;
            store.shotsDone(done);
        }
        List<Photo> fresh = screenshots(MediaStore.Images.Media._ID + ">?", done);
        long newest = fresh.isEmpty() ? 0 : fresh.get(fresh.size() - 1).id;
        if (newest > newestShot) retry.reset(); // one more reason to look for the laptop
        newestShot = Math.max(newestShot, newest);
        // What was waiting when a pause began goes out after it. What was taken during the pause never does.
        long before = store.pausedAfter(), ended = store.pauseEnded();
        if (before >= 0 && store.paused() && store.sendsShots() && !cancelled.contains(SHOTS)) return;
        if (before >= 0) fresh.removeIf(p -> p.id > before && p.added <= ended);
        int sent = 0;
        for (int i = 0; i < fresh.size(); i++) {
            Photo p = fresh.get(i);
            // Those taken while this is switched off are skipped for good, not sent afterwards.
            if (wantsShots()) {
                waitingShots = fresh.size() - i;
                int result = sendPhoto(p, SHOTS, waitingShots == 1 ? "Screenshot" : waitingShots + " screenshots");
                if ((result == UNREACHABLE || result == NOT_NOW) && wantsShots()) {
                    moves.add(SHOTS, waitingShots == 1 ? "Screenshot" : waitingShots + " screenshots", true);
                    moves.at(SHOTS, -1, 0);
                    refresh();
                    if (result == NOT_NOW && pausedThere) return; // goes on when that is over
                    // Without a connection, the loop above goes on looking for one and then starts this again.
                    if (routes.current() != null) sendHandler.postDelayed(findNew, result == NOT_NOW ? FULL_MS : 30_000);
                    else kick();
                    return;
                }
                if (result == SENT) sent++;
            }
            store.shotsDone(p.id);
        }
        if (newest > 0) store.shotsDone(newest);
        store.pausedAfter(-1);
        waitingShots = 0;
        cancelled.remove(SHOTS);
        moves.end(SHOTS);
        if (sent > 1 && !store.paused()) note(sent + " screenshots sent to laptop");
        else if (!fresh.isEmpty()) refresh();
    }

    private volatile long newestShot; // set by the sending thread

    private boolean wantsShots() { return !store.paused() && store.sendsShots() && !cancelled.contains(SHOTS); }

    private volatile int olderDays; // asked for on this phone and not all sent yet; 0: nothing

    private void sendOlder() {
        int days = olderDays;
        if (days == 0 || store.paused()) return;
        if (sendOlderScreenshots(days, OLD_SHOTS, null)) {
            if (olderDays == days) olderDays = 0; // else there are more to send meanwhile
            moves.end(OLD_SHOTS);
        } else {
            moves.at(OLD_SHOTS, -1, 0);
        }
    }

    /** {@code asked}: what the laptop calls it if it was asked for there. Returns false when the rest has to wait. */
    private boolean sendOlderScreenshots(int days, String id, Link.Task asked) {
        List<Photo> all = screenshots(MediaStore.Images.Media.DATE_ADDED + ">=?",
                System.currentTimeMillis() / 1000 - days * 86_400L);
        int sent = 0;
        long checked = SystemClock.elapsedRealtime();
        moves.add(id, "Older screenshots", true);
        for (int i = 0; i < all.size(); i++) {
            moves.at(id, i, all.size());
            note("Sending screenshots: " + i + " of " + all.size());
            if (asked != null && SystemClock.elapsedRealtime() - checked > 3000) {
                checked = SystemClock.elapsedRealtime();
                if (!stillWanted(asked)) cancelled.add(id);
            }
            int result = cancelled.contains(id) ? CANCELLED : sendPhoto(all.get(i), id, null);
            if (cancelled.contains(id)) {
                tell("Stopped. " + sent + " of " + all.size() + " screenshots were sent.", false);
                return true;
            }
            if (result == UNREACHABLE || result == NOT_NOW) { // goes on when that is over
                if (!store.paused()) {
                    tell(sent + " of " + all.size() + " screenshots sent. " + (result == NOT_NOW ? notNow + "."
                            : "The rest follows when the laptop can be reached."), true);
                }
                return false;
            }
            if (result == SENT) sent++; // the others were refused, or are gone from this phone
        }
        tell(all.isEmpty() ? "No screenshots in that time" : sent == 1 && all.size() == 1 ? "The screenshot is on the laptop"
                : (sent == all.size() ? "All " + sent : sent + " of " + all.size()) + " screenshots are on the laptop", true);
        return true;
    }

    /** Whether it is still on the laptop's list. Without an answer: probably. */
    private boolean stillWanted(Link.Task asked) {
        Link.Route to = routes.current();
        try {
            if (to == null) return true;
            for (Link.Task t : link().todo(to)) if (t.id.equals(asked.id)) return true;
            return false;
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    /** {@code name}: for the list of what is on its way. */
    private int sendPhoto(Photo p, String id, String name) {
        Uri uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, p.id);
        PowerManager.WakeLock lock = id.equals(SHOTS) ? awakeShots : awake; // sent from two threads
        lock.acquire(120_000);
        try {
            return deliver("Screenshot", false, 3, to -> {
                long age = Math.max(0, System.currentTimeMillis() / 1000 - p.added);
                ParcelFileDescriptor file;
                try {
                    file = getContentResolver().openFileDescriptor(uri, "r");
                } catch (IOException | RuntimeException e) {
                    throw new Link.Refused("A screenshot was deleted before it could be sent");
                }
                if (file == null) throw new Link.Refused("A screenshot was deleted before it could be sent");
                // What the gallery says about the size can be out of date right after the screenshot.
                long size = file.getStatSize() > 0 ? file.getStatSize() : p.size;
                return "copied".equals(link().upload(to, "shot-" + p.id + "-" + p.added, "shot", p.name, size, age,
                        new ParcelFileDescriptor.AutoCloseInputStream(file), progress(id, name, true, to, lock)));
            });
        } finally {
            lock.release();
        }
    }

    private Link link() throws IOException { return routes.link(); }

    private interface Sending { boolean to(Link.Route route) throws IOException; }

    /** What didn't get through. Text is only useful for a few minutes: later it would replace something newer. */
    private final List<Outgoing> later = new ArrayList<>(); // only for the sending thread
    private static final long TEXT_LIFE_MS = 10 * 60_000;
    private static final int MOST_LATER = 10;

    private void sendOutgoing() {
        List<Outgoing> all = new ArrayList<>();
        if (routes.current() != null) {
            all.addAll(later);
            later.clear();
            all.removeIf(o -> o.text != null && System.currentTimeMillis() - o.born > TEXT_LIFE_MS);
        }
        for (Outgoing item; (item = outgoing.poll()) != null; ) all.add(item);
        for (Outgoing o : all) {
            int result = SENT;
            if (store.paused()) {
                notNow = "ClipShot is paused. Resume it first";
                if (!o.quiet) result = NOT_NOW;
            } else if (o.text != null) {
                lastText = o.text;
                result = deliver("Text", !o.quiet, 3, to -> link().send(to, o.text));
            } else {
                result = deliver("Image", true, 3, to -> link().send(to, o.image));
            }
            boolean waits = o.image != null && !o.quiet && (result == NOT_NOW || result == UNREACHABLE) && keep(o);
            if (result == NOT_NOW) tell(waits ? waiting() + until(result) : notNow, !o.quiet); // a text is for now or never
            if (waits || result != UNREACHABLE) continue;
            if (o.quiet) later.removeIf(old -> old.quiet); // of what was copied, only the last counts
            if (later.size() >= MOST_LATER) later.remove(0);
            later.add(o);
        }
    }

    private static final int SENT = 0, REFUSED = 1, UNREACHABLE = 2, CANCELLED = 3, NOT_NOW = 4;
    /** Why the laptop doesn't take anything at the moment, after NOT_NOW. */
    private volatile String notNow = "";
    private static final long FULL_MS = 5 * 60_000; // how soon it is worth another try, when nobody says that it is over

    /** When it goes on, for what waits. */
    private String until(int result) {
        return store.paused() ? " until you resume." : result == NOT_NOW ? ". " + notNow + "."
                : ". Sent as soon as the laptop is reachable.";
    }

    /** {@code toast}: you asked for this one, so say how it went. */
    private int deliver(String what, boolean toast, int attempts, Sending sending) {
        Link.Route to = null;
        for (int attempt = 0; attempt < attempts && running; attempt++) {
            if (store.paused()) return UNREACHABLE;
            if (attempt > 1) android.os.SystemClock.sleep(1000);
            try {
                to = routes.find(to); // the first time any route will do, then the one that failed won't
                if (to == null) break;
                boolean copied = sending.to(to);
                full = false;
                tell(copied ? what + " copied to laptop. Press Ctrl+V there." : what + " sent to laptop", toast);
                return SENT;
            } catch (Link.Rejected e) {
                show(State.forgotten());
                if (toast) toast("The laptop forgot this phone. Pair again.");
                return UNREACHABLE;
            } catch (Link.NotNow e) {
                notNow = e.getMessage();
                if (e.told) pausedThere(true);
                else full = true;
                return NOT_NOW;
            } catch (Link.Refused e) {
                tell(e.getMessage(), toast);
                return REFUSED;
            } catch (Link.Cancelled e) {
                return CANCELLED;
            } catch (IOException | RuntimeException e) {
                Log.i(TAG, "send failed: " + e);
            }
        }
        if (toast) toast("Laptop not reachable. " + what + " is sent as soon as it is.");
        return UNREACHABLE;
    }

    // ------------------------------------------------------------ files

    /** Goes along with a transfer: shows how far it is, and ends it when nobody wants it any more. {@code name} may be null. */
    private Link.Progress progress(String id, String name, boolean out, Link.Route on, PowerManager.WakeLock lock) {
        long[] shown = {System.currentTimeMillis()};
        return (done, total) -> {
            if (!running) throw new IOException("stopped");
            if (cancelled.contains(id)) throw new Link.Cancelled();
            if (store.paused()) throw new IOException("paused"); // goes on where it stopped when that is over
            Link.Route now = routes.current();
            // The next attempt continues where this one stops, so nothing is lost by changing over.
            if (now != null && now.kind < on.kind) throw new IOException("there is a faster way now");
            long time = System.currentTimeMillis();
            if (time - shown[0] < 700) return;
            shown[0] = time;
            lock.acquire(120_000);
            if (name == null) return;
            moves.add(id, name, out);
            moves.at(id, done, total);
            note((out ? "Sending " : "Receiving ") + name + ": " + (total == 0 ? 100 : done * 100 / total) + "%");
        };
    }

    private void cancel(String id) {
        for (OutFile f : outFiles) if (f.id.equals(id)) done(f);
        if (id.equals(SHOTS)) {
            sendHandler.removeCallbacks(findNew);
            sendHandler.post(findNew); // skips them
        } else if (id.equals(OLD_SHOTS)) {
            olderDays = 0;
        } else if (id.matches("\\d+")) {
            files.execute(this::doTodo); // tells the laptop that it isn't wanted
        }
    }

    // -------- what waits has to survive a restart

    private void count() { waitingFiles = outFiles.size(); }

    /** A picture someone shared. It goes on as a file that the laptop treats like a screenshot. */
    private boolean keep(Outgoing o) {
        try {
            String name = "Shared picture " + new java.text.SimpleDateFormat("HH:mm", Locale.ROOT).format(o.born);
            Waiting.Item kept = waitingRoom.keep(java.util.UUID.randomUUID().toString(), name, "shot", o.born,
                    o.image.length, new ByteArrayInputStream(o.image));
            outFiles.add(new OutFile(kept));
            moves.add(kept.id, name, true);
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "a picture only waits in memory", e);
            return false;
        }
        count();
        refresh();
        if (routes.current() != null && !pausedThere && !store.paused()) {
            main.postDelayed(() -> { if (running) files.execute(this::sendFiles); }, 10_000);
        }
        return true;
    }

    /** Copies the files that can't be sent now. Without room for a copy, a file waits as long as the app runs. */
    private void keepFiles() {
        for (OutFile f : outFiles) {
            if (f.copy != null || !running) continue;
            awake.acquire(120_000);
            try {
                if (f.size < 0) describe(f);
                File copy = waitingRoom.keep(f.id, f.name, f.kind, f.born, f.size,
                        getContentResolver().openInputStream(f.uri)).file;
                if (outFiles.contains(f)) f.copy = copy;
                else waitingRoom.drop(f.id); // given up meanwhile
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "a file only waits in memory", e);
            }
        }
        count();
    }

    private void done(OutFile f) {
        outFiles.remove(f);
        waitingRoom.drop(f.id);
        moves.end(f.id);
        count();
    }

    private volatile Advice advised;
    private boolean waitingTold;

    private void sendFiles() {
        try {
            sendWaiting();
        } finally {
            awake.release(); // also when the laptop can't be reached: then there is nothing to stay awake for
        }
    }

    private void sendWaiting() {
        int sent = 0;
        String last = "";
        if (store.paused()) keepFiles();
        for (OutFile f; running && (f = outFiles.peek()) != null; ) {
            OutFile file = f;
            if (store.paused()) {
                tell("ClipShot is paused. Resume it to send files.", true);
                return;
            }
            awake.acquire(60_000);
            int result = REFUSED;
            try {
                if (file.size < 0) describe(file);
                moves.add(file.id, file.name, true);
                last = file.name;
                note("Sending " + file.name);
                result = deliver(file.name, false, 4, to -> {
                    InputStream in = file.copy != null ? new FileInputStream(file.copy)
                            : getContentResolver().openInputStream(file.uri);
                    link().upload(to, file.id, file.kind, file.name, file.size, (System.currentTimeMillis() - file.born) / 1000,
                            in, progress(file.id, file.name, true, to, awake));
                    return false;
                });
            } catch (IOException | RuntimeException e) {
                Log.w(TAG, "could not read file", e);
                tell("Could not read " + file.name, true);
            }
            if (result == UNREACHABLE || result == NOT_NOW) {
                if (!waitingTold) toast(waiting() + until(result));
                waitingTold = true;
                moves.at(file.id, -1, file.size);
                keepFiles();
                refresh();
                if (result == NOT_NOW && pausedThere) return; // goes on when that is over
                if (routes.current() == null) kick();
                else main.postDelayed(() -> { if (running) files.execute(this::sendFiles); }, result == NOT_NOW ? FULL_MS : 30_000);
                return;
            }
            done(file);
            if (result == SENT) sent++;
        }
        waitingTold = false;
        if (sent > 0) tell(sent == 1 ? last + " is on the laptop" : sent + " files are on the laptop", true);
    }

    /** For the list of what is on its way, as long as it isn't its turn. */
    private void name(OutFile f) {
        try {
            String name = Inbox.name(this, f.uri);
            if (f.size < 0 && outFiles.contains(f)) moves.add(f.id, name, true);
        } catch (RuntimeException e) {
            Log.i(TAG, "a file without a name: " + e); // describe() says more
        }
    }

    private void describe(OutFile f) throws IOException {
        String type = getContentResolver().getType(f.uri);
        try (Cursor c = getContentResolver().query(f.uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int name = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (name >= 0 && c.getString(name) != null) f.name = c.getString(name);
            }
        }
        if (f.name.indexOf('.') < 0 && type != null) {
            String extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(type);
            if (extension != null) f.name += "." + extension;
        }
        // The size other apps report can be wrong; count when it isn't a plain file.
        try (ParcelFileDescriptor fd = getContentResolver().openFileDescriptor(f.uri, "r")) {
            f.size = fd.getStatSize();
        } catch (IOException | RuntimeException e) {
            f.size = -1;
        }
        if (f.size < 0) {
            long size = 0;
            try (InputStream in = getContentResolver().openInputStream(f.uri)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = in.read(buffer)) > 0; ) size += n;
            }
            f.size = size;
        }
    }

    // ------------------------------------------------------------ the laptop's folders

    private void fetch(Link.Task task) {
        Fetch f = fetches.get(task.id);
        if (f == null || cancelled.contains(task.id)) {
            Inbox.drop(this, store, task.id); // what an earlier attempt has left
            return;
        }
        Link.Route from = null;
        try {
            for (int attempt = 0; attempt < 4 && running && !store.paused(); attempt++) {
                if (attempt > 1) SystemClock.sleep(1000);
                from = routes.find(from);
                if (from == null) break;
                awake.acquire(60_000);
                f.percent = Math.max(0, f.percent);
                note("Receiving " + task.name);
                Link.Progress shown = progress(task.id, task.name, false, from, awake);
                try {
                    Uri uri = Inbox.fetch(this, store, link(), from, task, (done, total) -> {
                        f.percent = total == 0 ? 100 : (int) (done * 100 / total);
                        shown.at(done, total);
                    });
                    f.uri = uri;
                    note("Received " + task.name);
                    received(Collections.singletonList(uri));
                    return;
                } catch (Link.Rejected | Link.Refused | Link.Cancelled e) {
                    throw e;
                } catch (IOException e) {
                    Log.i(TAG, "fetching failed: " + e);
                }
            }
            f.problem = store.paused() ? "ClipShot is paused. Tap to go on." : "Can't reach the laptop. Tap to go on.";
        } catch (Link.Cancelled e) {
            return;
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "could not fetch", e);
            f.problem = e instanceof Link.Refused ? e.getMessage() : "That didn't work. Tap to try again.";
        } finally {
            moves.end(task.id);
            awake.release();
        }
        note("Could not fetch " + task.name);
    }

    // ------------------------------------------------------------ being looked for

    private final java.util.Set<String> rang = new java.util.HashSet<>(); // only for the thread that rings

    private void doRing() {
        Link.Route to = routes.current();
        for (int attempt = 0; attempt < 3 && running && !store.paused(); attempt++) {
            try {
                if (attempt > 0) to = routes.find(to);
                if (to == null) return;
                for (Link.Task t : link().todo(to)) {
                    boolean ring = t.kind.equals("ring"), ok = true;
                    if (!ring && !t.kind.equals("hush")) continue;
                    if (rang.add(t.id)) { // else only the report about it got lost
                        if (ring) ok = store.findable() && ringer.start();
                        else ringer.stop();
                    }
                    link().done(to, t, ok);
                }
                return;
            } catch (Link.Rejected e) {
                return;
            } catch (IOException | RuntimeException e) {
                Log.i(TAG, "ringing: " + e);
            }
        }
    }

    /** It has begun or stopped. */
    private void ringing() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        ringing = running && ringer.on();
        changed();
        if (ringer.on()) {
            PendingIntent found = PendingIntent.getForegroundService(this, 5,
                    new Intent(this, SyncService.class).setAction(FOUND), PendingIntent.FLAG_IMMUTABLE);
            manager.notify(RING_ID, message(ASKS)
                    .setContentTitle("Your laptop is looking for this phone").setContentText("Tap to stop ringing.")
                    .setCategory(Notification.CATEGORY_ALARM).setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setContentIntent(found).setDeleteIntent(found).setOngoing(true)
                    .addAction(new Notification.Action.Builder(null, "Found it", found).build()).build());
        } else {
            manager.cancel(RING_ID);
        }
        if (running) tellHealth();
    }

    /** Does what the laptop asked for. Anything that fails stays on the laptop's list for the next time. */
    private void doTodo() {
        Link.Route from = routes.current();
        if (from == null || store.paused()) return;
        List<Uri> received = new ArrayList<>();
        try {
            doTodo(from, received);
        } finally {
            awake.release();
            if (!received.isEmpty()) received(received);
        }
    }

    /** Shows the files that are to come. What the laptop has taken off its list since is forgotten, also the half of it. */
    private void list(List<Link.Task> tasks) {
        Set<String> ids = new java.util.HashSet<>();
        for (Link.Task t : tasks) {
            ids.add(t.id);
            if (t.kind.equals("file") && !cancelled.contains(t.id)) moves.add(t.id, t.name, false);
        }
        for (Moves.Move m : moves.list()) {
            if (!m.id.matches("\\d+") || ids.contains(m.id)) continue;
            moves.end(m.id);
            note("Stopped on the laptop: " + m.name);
        }
        Inbox.dropOthers(this, store, ids);
    }

    private void doTodo(Link.Route from, List<Uri> received) {
        Map<String, Boolean> finished = new HashMap<>(); // not done again when only the report about it got lost
        for (int attempt = 0; attempt < 3 && running && !store.paused(); attempt++) {
            try {
                if (attempt > 0) from = routes.find(from);
                if (from == null) return;
                Link link = link();
                List<Link.Task> tasks = link.todo(from);
                pausedThere(link.paused);
                if (link.paused) return; // its list is empty until that is over
                list(tasks);
                for (int i = 0; i < tasks.size(); i++) {
                    Link.Task t = tasks.get(i);
                    if (t.kind.equals("ring") || t.kind.equals("hush")) continue; // see doRing
                    todoSeen = Math.max(todoSeen, Long.parseLong(t.id));
                    if (!finished.containsKey(t.id)) finished.put(t.id, doTask(link, from, t, received));
                    link.done(from, t, finished.get(t.id));
                    cancelled.remove(t.id);
                    // Files sent together get into the list one after the other, but belong on the clipboard together.
                    if (i == tasks.size() - 1) {
                        for (Link.Task more : link.todo(from)) {
                            if (finished.containsKey(more.id)) continue;
                            tasks.add(more);
                            if (more.kind.equals("file")) moves.add(more.id, more.name, false);
                        }
                    }
                }
                return;
            } catch (Link.Rejected e) {
                return;
            } catch (IOException | RuntimeException e) {
                Log.i(TAG, "todo failed: " + e);
                for (Moves.Move m : moves.list()) if (m.id.matches("\\d+")) moves.at(m.id, -1, m.total);
            }
        }
    }

    /** Returns false when it was refused or cancelled, and throws when it is worth another try. */
    private boolean doTask(Link link, Link.Route from, Link.Task t, List<Uri> received) throws IOException {
        if (t.kind.equals("file")) {
            awake.acquire(60_000);
            try {
                if (cancelled.contains(t.id)) throw new Link.Cancelled();
                received.add(Inbox.fetch(this, store, link, from, t, progress(t.id, t.name, false, from, awake)));
                note("Received " + t.name);
            } catch (Link.Refused e) {
                tell(e.getMessage(), true);
                moves.end(t.id);
                return false;
            } catch (Link.Cancelled e) {
                Inbox.drop(this, store, t.id);
                moves.end(t.id);
                return false;
            }
            moves.end(t.id);
        } else if (t.kind.equals("shots")) {
            if (!sendOlderScreenshots(t.days, t.id, t)) throw new Link.Unreachable();
            moves.end(t.id);
            return !cancelled.contains(t.id);
        } else if (t.kind.equals("cast")) {
            ask(20, "Show this screen on " + store.name() + "?", "Tap to start sharing", CastActivity.class);
        } else if (t.kind.equals("watch")) {
            ask(21, "See the screen of " + store.name(), "Tap to watch", WatchActivity.class);
        }
        return true;
    }

    private int receivedCount;

    /** Puts files that came together on the clipboard, and says so. Whatever they are pasted into may read just these. */
    private void received(List<Uri> files) {
        boolean one = files.size() == 1;
        List<String> names = new ArrayList<>();
        ArrayList<Uri> all = new ArrayList<>(files);
        ClipData clip;
        try {
            List<String> types = new ArrayList<>();
            for (Uri u : files) {
                names.add(Inbox.name(this, u));
                got(new Got(names.get(names.size() - 1), null, u));
                types.add(getContentResolver().getType(u));
            }
            clip = new ClipData(one ? names.get(0) : files.size() + " files", TempFiles.announced(types),
                    new ClipData.Item(files.get(0)));
            for (Uri u : files.subList(1, files.size())) clip.addItem(new ClipData.Item(u));
        } catch (RuntimeException e) {
            Log.w(TAG, "could not copy the files", e); // they are stored all the same
            return;
        }
        main.post(() -> copy(clip));

        String title = clip.getDescription().getLabel().toString(), type = one ? Inbox.type(title) : "*/*";
        boolean downloads = Build.VERSION.SDK_INT >= 29;
        Intent open = one ? new Intent(Intent.ACTION_VIEW).setDataAndType(files.get(0), type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                : downloads ? new Intent(DownloadManager.ACTION_VIEW_DOWNLOADS) : new Intent(this, MainActivity.class);
        // Not every app takes a file from the clipboard. This way reaches the others.
        Intent send = new Intent(one ? Intent.ACTION_SEND : Intent.ACTION_SEND_MULTIPLE).setType(type)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (one) send.putExtra(Intent.EXTRA_STREAM, files.get(0));
        else send.putParcelableArrayListExtra(Intent.EXTRA_STREAM, all);
        send.setClipData(clip);
        Intent share = Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

        int number = 100 + receivedCount++ % 20, flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        String text = "Copied, ready to paste." + (downloads ? " Saved in Download/ClipShot." : "");
        getSystemService(NotificationManager.class).notify(number, message(ASKS).setContentTitle(title).setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(one ? text : text + "\n" + String.join("\n", names)))
                .setContentIntent(PendingIntent.getActivity(this, number, open, flags)).setAutoCancel(true)
                .addAction(new Notification.Action.Builder(null, "Share",
                        PendingIntent.getActivity(this, number + 100, share, flags)).build())
                .setGroup("received " + number).build()); // or Android hides it together with "Connected"
    }

    /** Android doesn't let an app open a screen by itself, and for sharing a screen a tap is only right. */
    private void ask(int number, String title, String text, Class<?> screen) {
        PendingIntent open = PendingIntent.getActivity(this, number,
                new Intent(this, screen).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE);
        getSystemService(NotificationManager.class).notify(number, message(ASKS).setContentTitle(title).setContentText(text)
                .setContentIntent(open).setAutoCancel(true).setTimeoutAfter(120_000).build());
    }

    private void tell(String text, boolean toast) {
        if (!store.paused()) note(text);
        if (toast) toast(text);
    }

    private void toast(String text) { main.post(() -> Toast.makeText(this, text, Toast.LENGTH_LONG).show()); }

    // ------------------------------------------------------------ notification

    private void show(State now) {
        if (!running) return;
        State before = state;
        state = now;
        if (now.kind != before.kind || now.route != before.route || now.pausedThere != before.pausedThere) event = null;
        refresh();
    }

    /** Something happened; the connection is the same as before. */
    private void note(String text) {
        event = text;
        refresh();
    }

    private void refresh() {
        if (running) getSystemService(NotificationManager.class).notify(1, notification());
        changed();
    }

    private Notification.Builder message(String channel) {
        return new Notification.Builder(this, channel).setSmallIcon(R.drawable.status).setColor(getColor(R.color.primary));
    }

    private Notification notification() {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent sendCopied = PendingIntent.getActivity(this, 1,
                new Intent(this, ClipActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE);
        boolean paused = store.paused();
        PendingIntent pause = PendingIntent.getForegroundService(this, 2, pauseIntent(this, !paused),
                PendingIntent.FLAG_IMMUTABLE);
        State now = state;
        String waiting = waiting(), text = now.kind == State.Kind.CONNECTED && event != null ? event : now.detail;
        if (waiting != null && now.kind == State.Kind.LOST) text = waiting + ". " + text;
        Notification.Builder b = message(CHANNEL)
                .setContentTitle(now.title).setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false);
        if (now.advice != null && now.advice.button != null) {
            b.addAction(new Notification.Action.Builder(null, now.advice.button, help()).build());
        }
        return b.addAction(new Notification.Action.Builder(null, "Send copied text", sendCopied).build())
                .addAction(new Notification.Action.Builder(null, paused ? "Resume" : "Pause", pause).build()).build();
    }
}
