package org.clipshot;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;

/** Which way to the laptop is taken, in every situation, with pretend ways instead of real networks. */
public final class ChooserTest {
    static final int NEAR = Link.Route.NEAR, FAR = Link.Route.FAR, BLUE = Link.Route.BLUETOOTH;
    static final int SLOW = 4; // all times are this much longer, so that a busy computer doesn't change the outcome
    static int failed;
    static void check(String what, boolean ok) { if (!ok) { System.out.println("FAIL chooser: " + what); failed++; } }

    static final class World implements Chooser.Ways {
        volatile int wifiMs = -1, farMs = -1, blueMs = -1; // -1: leads nowhere
        volatile int wifiFailMs = 0;
        volatile boolean rejected;
        int port = 1000;
        final List<String> log = Collections.synchronizedList(new ArrayList<>());
        final ConcurrentMap<String, Integer> asked = new ConcurrentHashMap<>();

        Link.Route go(int kind, String name, int ms, int failMs) throws IOException {
            asked.merge(name, 1, Integer::sum);
            sleep(ms < 0 ? failMs : ms);
            if (rejected && kind == NEAR) throw new Link.Rejected();
            if (ms < 0) { if (failMs % 2 == 0) return null; throw new IOException("nowhere"); }
            synchronized (this) { return new Link.Route(kind, name, "127.0.0.1:" + (kind == BLUE ? port++ : 100 + kind), Link.Net.DEFAULT); }
        }
        public List<Callable<Link.Route>> near() {
            return List.of(() -> go(NEAR, "wifi", wifiMs, wifiFailMs), () -> { throw new IOException("no such address"); });
        }
        public Link.Route far() throws IOException { return go(FAR, "far", farMs, 0); }
        public Link.Route bluetooth() throws IOException { return go(BLUE, "blue", blueMs, 1); }
        public void changed(Link.Route a, Link.Route b) { log.add("to " + (b == null ? "nothing" : b.name)); }
        public void discard(Link.Route r) { log.add("drop " + r.name); }
    }
    static void sleep(long ms) { try { Thread.sleep(ms * SLOW); } catch (InterruptedException e) { throw new RuntimeException(e); } }
    static long took;
    static Link.Route timed(Callable<Link.Route> c) throws Exception {
        long t = System.nanoTime();
        try { return c.call(); } finally { took = (System.nanoTime() - t) / 1_000_000 / SLOW; }
    }
    static String name(Link.Route r) { return r == null ? "nothing" : r.name; }

    public static void main(String[] a) throws Exception {
        World w = new World();
        Chooser c = new Chooser(w, 150 * SLOW, 600 * SLOW);
        check("nothing reachable", timed(() -> c.find(null)) == null && c.current() == null && took < 140);
        check("no change reported for nothing", w.log.isEmpty());

        // Wi-Fi is preferred, and Bluetooth is left alone while it works.
        w = new World(); w.wifiMs = 30; w.blueMs = 0; w.farMs = 0;
        Chooser c1 = new Chooser(w, 150 * SLOW, 600 * SLOW);
        Link.Route wifi = c1.find(null);
        check("wifi first", name(wifi).equals("wifi") && !w.asked.containsKey("blue") && !w.asked.containsKey("far"));
        check("the same one without searching again", c1.find(null) == wifi && w.asked.get("wifi") == 1);

        // Wi-Fi is switched off: Bluetooth at once, not after a time limit.
        w.wifiMs = -1; w.farMs = -1; w.blueMs = 20;
        Link.Route blue = timed(() -> c1.find(wifi));
        check("no wifi: bluetooth, quickly (" + took + " ms)", name(blue).equals("blue") && took < 140);
        check("reported", w.log.equals(List.of("to wifi", "to blue", "drop wifi")));
        check("others who noticed the same failure get it, too", c1.find(wifi) == blue && w.asked.get("blue") == 1);

        // The laptop has left a Wi-Fi that still exists: attempts there hang, Bluetooth must not wait for them.
        w = new World(); w.wifiFailMs = 500; w.blueMs = 20;
        Chooser c2 = new Chooser(w, 150 * SLOW, 600 * SLOW);
        check("wifi hangs: bluetooth after the head start (" + timed(() -> c2.find(null)).name + " " + took + " ms)",
                name(c2.current()).equals("blue") && took >= 140 && took < 400);

        // Wi-Fi comes back.
        w.log.clear();
        check("nothing better yet", name(c2.improve()).equals("blue") && w.log.isEmpty());
        w.wifiMs = 20;
        check("back to wifi", name(c2.improve()).equals("wifi") && w.log.equals(List.of("to wifi", "drop blue")));
        int asked = w.asked.get("wifi");
        check("wifi needs no improving", name(c2.improve()).equals("wifi") && w.asked.get("wifi") == asked);

        // Bluetooth to the internet, and never from the internet to Bluetooth.
        w = new World(); w.blueMs = 10;
        Chooser c3 = new Chooser(w, 150 * SLOW, 600 * SLOW);
        c3.find(null);
        w.farMs = 10;
        check("internet is better than bluetooth", name(c3.improve()).equals("far"));
        check("bluetooth isn't better than the internet", name(c3.improve()).equals("far") && w.asked.get("blue") == 1);

        // Slow Wi-Fi answers when Bluetooth has already won: taken over, Bluetooth let go.
        w = new World(); w.wifiMs = 300; w.blueMs = 10;
        Chooser c4 = new Chooser(w, 100 * SLOW, 600 * SLOW);
        check("bluetooth for now", name(c4.find(null)).equals("blue"));
        sleep(350);
        check("late wifi is used", name(c4.current()).equals("wifi") && w.log.equals(List.of("to blue", "to wifi", "drop blue")));

        // Bluetooth takes longer than anyone waits: not thrown away, it is the only way.
        w = new World(); w.blueMs = 400;
        Chooser c5 = new Chooser(w, 50 * SLOW, 200 * SLOW);
        check("gives up in time", timed(() -> c5.find(null)) == null && took < 350);
        sleep(350);
        check("late bluetooth is used", name(c5.current()).equals("blue") && w.log.equals(List.of("to blue")));

        // Late Bluetooth when Wi-Fi has been found meanwhile: closed again.
        w = new World(); w.blueMs = 400;
        Chooser c6 = new Chooser(w, 50 * SLOW, 100 * SLOW);
        c6.find(null);
        w.wifiMs = 0;
        check("wifi meanwhile", name(c6.find(null)).equals("wifi"));
        sleep(450);
        check("late bluetooth is dropped", name(c6.current()).equals("wifi") && w.log.equals(List.of("to wifi", "drop blue")));

        // The laptop doesn't know this phone any more.
        w = new World(); w.rejected = true; w.blueMs = 0;
        Chooser c7 = new Chooser(w, 150 * SLOW, 600 * SLOW);
        boolean thrown = false;
        try { c7.find(null); } catch (Link.Rejected e) { thrown = true; }
        check("being rejected is not a missing connection", thrown && c7.current() == null);

        // Paired with another laptop: nothing of the old one stays, not even what is found a moment later.
        w = new World(); w.wifiMs = 0;
        Chooser c11 = new Chooser(w, 100 * SLOW, 200 * SLOW);
        c11.find(null);
        c11.forget();
        check("forgotten", c11.current() == null && w.log.equals(List.of("to wifi", "to nothing", "drop wifi")));
        check("found anew", name(c11.find(null)).equals("wifi") && w.asked.get("wifi") == 2);
        w = new World(); w.blueMs = 300;
        Chooser c12 = new Chooser(w, 10 * SLOW, 50 * SLOW);
        c12.find(null);
        c12.forget();
        sleep(400);
        check("late answer from the old laptop is ignored", c12.current() == null && w.log.equals(List.of("drop blue")));

        // Ten parts of the app notice at once: one search.
        w = new World(); w.blueMs = 50;
        World w8 = w;
        Chooser c8 = new Chooser(w, 20 * SLOW, 600 * SLOW);
        ExecutorService many = Executors.newCachedThreadPool();
        List<Future<Link.Route>> all = new ArrayList<>();
        for (int i = 0; i < 10; i++) all.add(many.submit(() -> c8.find(null)));
        Set<Link.Route> got = new HashSet<>();
        for (Future<Link.Route> f : all) got.add(f.get());
        check("one search for everyone", got.size() == 1 && w8.asked.get("blue") == 1);

        // Looking for something better doesn't hold up someone whose connection has just broken.
        w = new World(); w.blueMs = 10;
        Chooser c9 = new Chooser(w, 100 * SLOW, 600 * SLOW);
        Link.Route first = c9.find(null);
        w.wifiFailMs = 501;
        Future<Link.Route> better = many.submit(c9::improve);
        sleep(50);
        Link.Route again = timed(() -> c9.find(first));
        check("find isn't blocked by improve (" + took + " ms)", name(again).equals("blue") && again != first && took < 350);
        better.get();
        check("and stays", c9.current() == again);

        // Going back and forth never leaves a wrong idea of what is in use.
        w = new World();
        Chooser c10 = new Chooser(w, 5 * SLOW, 40 * SLOW);
        Random random = new Random(1);
        for (int i = 0; i < 150; i++) {
            w.wifiMs = random.nextInt(3) == 0 ? random.nextInt(12) : -1;
            w.farMs = random.nextInt(4) == 0 ? random.nextInt(12) : -1;
            w.blueMs = random.nextInt(2) == 0 ? random.nextInt(12) : -1;
            if (random.nextBoolean()) c10.improve(); else c10.find(random.nextBoolean() ? c10.current() : null);
        }
        sleep(60);
        String last = null;
        for (String s : w.log) if (s.startsWith("to ")) { check("no change reported twice: " + s, !s.equals(last) || s.contains("blue")); last = s; }
        check("last report is right", last != null && last.equals("to " + name(c10.current())));

        rest();
        many.shutdownNow();
        System.out.println(failed == 0 ? "PASS choosing the route, waiting times, wording" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }

    static void rest() {
        Retry r = new Retry();
        long[] first = new long[6];
        for (int i = 0; i < 6; i++) first[i] = r.next(false);
        check("soon at first " + Arrays.toString(first), Arrays.equals(first, new long[] {1000, 2000, 4000, 8000, 15000, 15000}));
        for (int i = 6; i < 15; i++) r.next(false);
        check("then every minute", r.next(false) == 60_000 && !r.tired());
        r.reset();
        for (int i = 0; i < 19; i++) check("something to send: often", r.next(true) <= 15_000);
        for (int i = 0; i < 1000; i++) r.next(true);
        check("much later: rarely, and no overflow", r.next(true) == 300_000 && r.tired());
        r.reset();
        check("starts over", r.next(true) == 1000 && !r.tired());
        r.reset();
        for (int i = 0; i < 4; i++) r.next(false);
        r.nudge();
        check("screen on, laptop just lost: starts over", r.next(false) == 1000);
        for (int i = 0; i < 100; i++) r.next(false);
        r.nudge();
        check("screen on, laptop long away: once a minute, not a new series", r.next(false) == 60_000 && !r.tired());
        long hour = 0;
        int searches = 0;
        for (; hour < 3_600_000; searches++) hour += r.next(false);
        check("an hour of looking at the phone without the laptop: " + searches + " searches", searches < 45);

        check("no bluetooth in this phone", Advice.of(false, false, false, false) == Advice.OUT_OF_REACH);
        check("not allowed comes first", Advice.of(true, false, false, false) == Advice.BLUETOOTH_NOT_ALLOWED);
        check("switched off", Advice.of(true, true, false, false) == Advice.BLUETOOTH_OFF);
        check("not paired", Advice.of(true, true, true, false) == Advice.NOT_PAIRED);
        check("all is well here", Advice.of(true, true, true, true) == Advice.OUT_OF_REACH && Advice.OUT_OF_REACH.button == null);

        check("waiting: none", State.waiting(0, 0) == null);
        check("waiting: one", State.waiting(1, 0).equals("1 screenshot is waiting") && State.waiting(0, 1).equals("1 file is waiting"));
        check("waiting: both", State.waiting(3, 1).equals("3 screenshots and 1 file are waiting"));
        check("route in words", State.connected("mint", Link.Route.to("10.0.0.1"), false).detail.equals("mint, over Wi-Fi"));
        State held = State.connected("mint", Link.Route.to("10.0.0.1"), true);
        check("paused there is not simply connected", held.pausedThere && held.title.equals("Paused on the laptop"));
        check("lost says what helps", State.lost(Advice.BLUETOOTH_OFF).detail.contains("Turn on Bluetooth"));
    }
}
