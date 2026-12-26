package org.clipshot;

import java.io.*;
import java.net.Socket;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Runs the phone's networking code against a real laptop service. args: pairing code, test folder, relay url, serial-link port, part */
public final class LinkTest {
    static final ExecutorService threads = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r);
        t.setDaemon(true); // or a failure would only show after a minute
        return t;
    });
    static final Link.Route HERE = Link.Route.to("127.0.0.1");
    static Path dir;
    static Link link;
    static String key;
    static int failed;

    private static long checked = System.nanoTime();

    static void check(String what, boolean ok) {
        if (ms(checked) > 5000) System.out.println("     SLOW, " + ms(checked) + " ms:");
        checked = System.nanoTime();
        System.out.println((ok ? "PASS " : "FAIL ") + what);
        if (!ok) failed++;
    }

    static String call(String method, String... args) throws Exception {
        List<String> c = new ArrayList<>(List.of("gdbus", "call", "--session", "--dest", "org.clipshot.Service",
                "--object-path", "/org/clipshot/Service", "--method", "org.clipshot.Service." + method));
        c.addAll(List.of(args));
        Process p = new ProcessBuilder(c).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), "UTF-8").trim();
        if (p.waitFor() != 0) System.out.println("     call failed: " + out);
        return out;
    }
    static String clipboard() throws Exception {
        Path f = dir.resolve("clipboard");
        for (int i = 0; i < 40 && !Files.exists(f); i++) Thread.sleep(50);
        String s = Files.exists(f) ? new String(Files.readAllBytes(f), "UTF-8") : "nothing";
        Files.deleteIfExists(f);
        return s;
    }
    static Link.Shot poll(Link.Route r, long after, long todo, int ms) throws Exception {
        Future<Link.Shot> f = threads.submit(() -> link.next(r, after, todo, 20));
        try { return f.get(ms, TimeUnit.MILLISECONDS); } catch (TimeoutException e) { return null; }
    }
    static String upload(Link.Route r, String id, String kind, String name, byte[] data, long age) throws Exception {
        return link.upload(r, id, kind, name, data.length, age, new ByteArrayInputStream(data), null);
    }
    static byte[] random(int size) { byte[] b = new byte[size]; new Random(size).nextBytes(b); return b; }
    static byte[] read(Path p) throws Exception { return Files.exists(p) ? Files.readAllBytes(p) : null; }

    public static void main(String[] a) throws Exception {
        dir = Paths.get(a[1]);
        check("wrong code refused", Link.pair(HERE, "AAAA-BBBB-CCCC") == null);
        Link.Paired p = Link.pair(HERE, a[0].toLowerCase());
        check("right code pairs", p != null && p.key.length() == 64);
        check("code works only once", Link.pair(HERE, a[0]) == null);
        boolean refused = false;
        try { new Link(p.fingerprint, "bad").send(HERE, "x"); } catch (Link.Rejected e) { refused = true; }
        check("wrong key refused", refused);
        refused = false;
        try { new Link(p.fingerprint, "bad").upload(HERE, "i", "file", "n", 1, 0, new ByteArrayInputStream(new byte[1]), null); }
        catch (Link.Rejected e) { refused = true; }
        check("wrong key can't upload", refused);
        for (String path : new String[] {"/screen?size=640&kbps=500"}) {
            refused = false;
            try { new Link(p.fingerprint, "bad").stream(HERE, "GET " + path); } catch (Link.Rejected e) { refused = true; }
            check("wrong key can't see the screen", refused);
        }
        String other = (p.fingerprint.charAt(0) == '0' ? "1" : "0") + p.fingerprint.substring(1);
        check("other certificate refused", new Link(other, p.key).hello(HERE) == null);
        refused = false;
        try { new Link(p.fingerprint, "bad").folder(HERE, "", false); } catch (Link.Rejected e) { refused = true; }
        check("wrong key can't look into folders", refused);
        refused = false;
        try { new Link(p.fingerprint, "bad").download(HERE, Link.Task.fetch("a/b", "b", 1, 1), 0, new ByteArrayOutputStream(), null); }
        catch (Link.Rejected e) { refused = true; }
        check("nor fetch from them", refused);
        link = new Link(p.fingerprint, p.key);
        Link.version = "3.0";
        key = p.key;

        Map<String, String> hello = null;
        for (int i = 0; i < 20; i++) { // the relay connection needs a moment
            hello = link.hello(HERE);
            if (call("Status").contains("\"relay\": \"connected\"")) break;
            Thread.sleep(300);
        }
        check("laptop tells its relay and room", a[2].equals(hello.get("relay")) && hello.get("room").length() == 40);
        check("laptop says it keeps to the waiting time", hello.get("wait") != null && hello.get("bluetooth") != null);
        Tunnel relay = new Tunnel.Relay(hello.get("relay"), hello.get("room"));
        Socket serial = new Socket("127.0.0.1", Integer.parseInt(a[3]));
        Tunnel blue = new Tunnel.Mux(serial, serial.getInputStream(), serial.getOutputStream());

        String[] part = a[4].split("-"); // "wifi" and "wifi-more" run next to each other, because it is faster
        Link.Route r = part[0].equals("wifi") ? HERE
                : part[0].equals("relay") ? new Link.Route(Link.Route.FAR, "Internet", relay.address(), Link.Net.DEFAULT)
                : part[0].equals("bluetooth") ? new Link.Route(Link.Route.BLUETOOTH, "Bluetooth", blue.address(), Link.Net.DEFAULT) : null;
        if (r != null && part.length == 1) everything(r);
        if (r != null && part.length == 2) {
            System.out.println("--- " + r.name + ", folders and ringing");
            folders(r, r.name + ": ", random(3_000_001));
            ringing(r, r.name + ": ");
        }

        check("pairing over bluetooth reaches the laptop",
                Link.pair(new Link.Route(Link.Route.BLUETOOTH, "Bluetooth", blue.address(), Link.Net.DEFAULT), "WRONG") == null);
        if (a[4].equals("vanished")) vanished();
        if (a[4].equals("knock")) {
            knocks();
            forgotten();
        }
        if (a[4].equals("link")) lifecycle((Tunnel.Mux) blue, Integer.parseInt(a[3]));
        Tunnel nobody = new Tunnel.Relay(hello.get("relay"), "0".repeat(40));
        check("relay: unknown room leads nowhere",
                link.hello(new Link.Route(Link.Route.FAR, "Internet", nobody.address(), Link.Net.DEFAULT)) == null);
        System.out.println(failed == 0 ? "ALL PASSED" : failed + " FAILED");
        System.exit(failed);
    }

    /** Passes everything on to the laptop until it is told to go silent, like a laptop that has left the Wi-Fi. */
    static final class Wire {
        final java.net.ServerSocket door = new java.net.ServerSocket(0, 20, java.net.InetAddress.getByName("127.0.0.1"));
        volatile boolean silent;
        Wire() throws IOException {
            threads.submit(() -> {
                while (true) {
                    Socket a = door.accept(), b = new Socket("127.0.0.1", Link.PORT);
                    threads.submit(() -> pass(a, b));
                    threads.submit(() -> pass(b, a));
                }
            });
        }
        void pass(Socket from, Socket to) {
            byte[] buffer = new byte[8192];
            try {
                for (int n; (n = from.getInputStream().read(buffer)) > 0; ) if (!silent) to.getOutputStream().write(buffer, 0, n);
                if (!silent) to.close();
            } catch (IOException e) { Tunnel.shut(to); }
        }
        Link.Route route() { return Link.Route.to("127.0.0.1:" + door.getLocalPort()); }
    }

    static long ms(long since) { return (System.nanoTime() - since) / 1_000_000; }

    /** The laptop is suddenly gone, without saying goodbye. */
    static void vanished() throws Exception {
        long t = System.nanoTime();
        check("waiting ends after the time asked for", link.next(HERE, Long.MAX_VALUE, Long.MAX_VALUE, 1) == null && ms(t) < 1900);
        Wire wire = new Wire();
        check("through the wire", link.hello(wire.route()) != null);
        Future<Link.Shot> f = threads.submit(() -> link.next(wire.route(), Long.MAX_VALUE, Long.MAX_VALUE, 2));
        Thread.sleep(400);
        wire.silent = true;
        t = System.nanoTime();
        boolean noticed = false;
        try { f.get(9, TimeUnit.SECONDS); } catch (ExecutionException e) { noticed = e.getCause() instanceof IOException; }
        check("a silent laptop is noticed (" + ms(t) + " ms)", noticed && ms(t) < 7500);
        t = System.nanoTime();
        check("and doesn't answer a hello (" + ms(t) + " ms)", link.hello(wire.route(), 1000) == null && ms(t) < 3500);

        wire.silent = false;
        Link.Route r = wire.route();
        Future<Link.Shot> g = threads.submit(() -> link.next(r, Long.MAX_VALUE, Long.MAX_VALUE, 20));
        Thread.sleep(700);
        link.stopWaiting(r);
        Thread.sleep(200);
        check("the route in use isn't interrupted", !g.isDone());
        t = System.nanoTime();
        link.stopWaiting(HERE);
        noticed = false;
        try { g.get(3, TimeUnit.SECONDS); } catch (ExecutionException e) { noticed = true; }
        check("changing the route ends waiting at once (" + ms(t) + " ms)", noticed && ms(t) < 1000);
        link.stopWaiting(null); // nothing is waiting: must not matter
        check("works afterwards", link.next(HERE, Long.MAX_VALUE, Long.MAX_VALUE, 1) == null);

    }

    /** Forgotten on the laptop: the phone gets to know at once, not when it is used the next time. */
    static void forgotten() throws Exception {
        Future<Link.Shot> last = threads.submit(() -> link.next(HERE, Long.MAX_VALUE, Long.MAX_VALUE, 20));
        Thread.sleep(400);
        long t = System.nanoTime();
        call("Forget");
        boolean ended = false, rejected = false;
        try { ended = last.get(3, TimeUnit.SECONDS) == null; } catch (ExecutionException e) { ended = true; }
        try { link.next(HERE, Long.MAX_VALUE, Long.MAX_VALUE, 5); } catch (Link.Rejected e) { rejected = true; }
        check("forgotten: the phone notices (" + ms(t) + " ms)", ended && rejected && ms(t) < 2500);
    }

    static byte[] packet(long number, String key) throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(key.getBytes("UTF-8"), "HmacSHA256"));
        StringBuilder s = new StringBuilder("CLIPSHOT1! " + number + " ");
        for (byte b : mac.doFinal(("knock:" + number).getBytes("UTF-8"))) s.append(String.format("%02x", b));
        return s.toString().getBytes("UTF-8");
    }

    static void knock(byte[] data) throws Exception {
        try (java.net.DatagramSocket s = new java.net.DatagramSocket()) {
            s.send(new java.net.DatagramPacket(data, data.length, java.net.InetAddress.getByName("127.0.0.1"), KNOCKS));
        }
    }
    static final int KNOCKS = Link.PORT + 3; // see run.sh

    /** The laptop knocks at a phone that it wants something from and that has no request running. */
    static void knocks() throws Exception {
        Semaphore heard = new Semaphore(0);
        try (Knock door = new Knock(KNOCKS, key, heard::release)) {
            long t = System.nanoTime();
            call("Ask", "ring", "0");
            check("the laptop knocks (" + ms(t) + " ms)", heard.tryAcquire(4, TimeUnit.SECONDS));
            check("and goes on as long as it wants to ring", heard.tryAcquire(6, TimeUnit.SECONDS));
            call("Ask", "hush", "0");
            Thread.sleep(500);
            link.next(HERE, Long.MAX_VALUE, Long.MAX_VALUE, 1); // now the phone is there
            Thread.sleep(2200);
            heard.drainPermits();
            long number = System.currentTimeMillis() + 60_000;
            byte[] right = packet(number, key);
            knock("CLIPSHOT1?".getBytes());
            knock(new byte[0]);
            knock(new byte[1000]);
            knock(packet(number, "somebody else's key"));
            knock(("CLIPSHOT1! 99999999999999999999 " + "0".repeat(64)).getBytes());
            check("nobody else can wake the phone", !heard.tryAcquire(400, TimeUnit.MILLISECONDS));
            knock(right);
            check("the right key can", heard.tryAcquire(1, TimeUnit.SECONDS));
            Thread.sleep(2200);
            knock(right);
            check("but not a recording of it", !heard.tryAcquire(400, TimeUnit.MILLISECONDS));
        }
    }

    /** The Bluetooth link: shared by many, closed when not needed, and clear about being broken. */
    static void lifecycle(Tunnel.Mux mux, int port) throws Exception {
        Link.Route r = new Link.Route(Link.Route.BLUETOOTH, "Bluetooth", mux.address(), Link.Net.DEFAULT);
        List<Future<Boolean>> many = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            byte[] data = random(150_000 + i);
            String id = "many" + i;
            many.add(threads.submit(() -> upload(r, id, "file", id, data, 0).equals("saved")
                    && Arrays.equals(data, read(dir.resolve("files/" + id)))));
        }
        boolean all = true;
        for (Future<Boolean> f : many) all &= f.get(30, TimeUnit.SECONDS);
        check("twelve files at the same time", all);

        // More connections than the laptop takes: refused at once instead of leaving them hanging.
        List<Socket> idle = new ArrayList<>();
        String[] at = mux.address().split(":");
        for (int i = 0; i < 30; i++) idle.add(new Socket(at[0], Integer.parseInt(at[1])));
        int closed = 0;
        for (Socket s : idle) {
            s.setSoTimeout(60);
            try { if (s.getInputStream().read() < 0) closed++; } catch (java.net.SocketTimeoutException e) { /* open */ }
        }
        for (Socket s : idle) s.close();
        check("too many connections are refused (" + closed + ")", closed >= 5 && closed < 30);
        Thread.sleep(300);
        check("and it still works", link.hello(r) != null);

        Tunnel.Mux.idleMs = 1200;
        mux.retire();
        check("taken back in time", mux.reuse());
        Thread.sleep(1700);
        check("and stays open", mux.alive);
        mux.retire();
        boolean good = true;
        for (int i = 0; i < 8; i++) {
            good &= link.hello(r) != null;
            Thread.sleep(300);
        }
        check("not closed while something uses it", good && mux.alive);
        long t = System.nanoTime();
        while (mux.alive && ms(t) < 5000) Thread.sleep(50);
        check("closed when nobody does (" + ms(t) + " ms)", !mux.alive && !mux.reuse() && ms(t) < 2500);
        t = System.nanoTime();
        check("a closed link fails at once (" + ms(t) + " ms)", link.hello(r) == null && ms(t) < 500);

        // The other side goes away in the middle of waiting.
        Socket s = new Socket("127.0.0.1", port);
        Tunnel.Mux second = new Tunnel.Mux(s, s.getInputStream(), s.getOutputStream());
        Link.Route r2 = new Link.Route(Link.Route.BLUETOOTH, "Bluetooth", second.address(), Link.Net.DEFAULT);
        check("the next link works", link.hello(r2) != null);
        Future<Link.Shot> f = threads.submit(() -> link.next(r2, Long.MAX_VALUE, Long.MAX_VALUE, 20));
        Thread.sleep(500);
        t = System.nanoTime();
        s.close();
        boolean noticed = false;
        try { f.get(5, TimeUnit.SECONDS); } catch (ExecutionException e) { noticed = true; }
        check("a broken link is noticed (" + ms(t) + " ms)", noticed && !second.alive && ms(t) < 1000);
    }

    static String names(List<Link.Entry> all) {
        StringJoiner s = new StringJoiner(",");
        for (Link.Entry e : all) s.add((e.folder ? "/" : "") + e.name);
        return s.toString();
    }

    /** The laptop's folders, as far as they were chosen. */
    static void folders(Link.Route r, String n, byte[] data) throws Exception {
        check(n + "no folder is shown until one is chosen", link.folder(r, "", false).isEmpty());
        Path shared = Files.createDirectories(dir.resolve("My stuff ü"));
        Files.createDirectories(shared.resolve("Uni/week 1"));
        Path big = shared.resolve("Uni/week 1/Assignment\t#1 & 50%.pdf");
        Files.write(big, data);
        Files.write(shared.resolve(".secret"), data);
        Files.write(shared.resolve("empty"), new byte[0]);
        Files.createSymbolicLink(shared.resolve("way out"), dir.resolve("config"));
        call("ShareFolder", shared.toString(), "true");
        List<Link.Entry> top = link.folder(r, "", false);
        check(n + "the chosen folder", names(top).equals("/My stuff ü") && !top.get(0).at.contains("stuff"));
        String root = top.get(0).at;
        List<Link.Entry> in = link.folder(r, root, false);
        check(n + "what is in it, without hidden things and ways out", names(in).equals("/Uni,empty"));
        Link.Entry pdf = link.folder(r, link.folder(r, in.get(0).at, true).get(0).at, false).get(0);
        check(n + "two folders down", pdf.name.equals("Assignment\t#1 & 50%.pdf") && pdf.size == data.length);
        List<Link.Entry> found = link.find(r, "ASSIGN 50%");
        check(n + "found by its name", found.size() == 1 && found.get(0).at.equals(pdf.at) && found.get(0).where.equals("My stuff ü/Uni/week 1"));

        Link.Task task = Link.Task.fetch(pdf.at, pdf.name, pdf.size, pdf.time);
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        link.download(r, task, 0, got, null);
        check(n + "file fetched", Arrays.equals(data, got.toByteArray()));
        got.reset();
        got.write(data, 0, 2_000_000);
        link.download(r, task, 2_000_000, got, null);
        check(n + "interrupted fetching continues", Arrays.equals(data, got.toByteArray()));
        got.reset();
        Link.Entry empty = in.get(1);
        link.download(r, Link.Task.fetch(empty.at, empty.name, 0, empty.time), 0, got, null);
        check(n + "empty file fetched", got.size() == 0);

        int refused = 0;
        String[] bad = {root + "/.secret", root + "/../config/device.key", root + "/way out/device.key", root + "/Uni/../.secret",
                root + "//etc/passwd", "/etc/passwd", dir + "/config/device.key", root + "/Uni", "", root + "/gone"};
        for (String at : bad) {
            try {
                link.download(r, Link.Task.fetch(at, "x", 1, 1), 0, new ByteArrayOutputStream(), null);
                System.out.println("     got " + at);
            } catch (Link.Refused e) { refused++; }
        }
        check(n + "nothing else can be fetched", refused == bad.length);
        refused = 0;
        for (String at : new String[] {root + "/..", root + "/way out", "/", root + "/empty"}) {
            try { link.folder(r, at, false); System.out.println("     listed " + at); } catch (Link.Refused e) { refused++; }
        }
        check(n + "nor looked into", refused == 4);

        Files.write(big, new byte[100]); // another version of it, halfway through fetching
        boolean noticed = false;
        try { link.download(r, task, 50, new ByteArrayOutputStream(), null); } catch (Link.Refused e) { noticed = true; }
        check(n + "two versions of a file are never mixed", noticed);
        call("ShareFolder", shared.toString(), "false");
        noticed = false;
        try { link.folder(r, root, false); } catch (Link.Refused e) { noticed = true; }
        check(n + "no longer chosen, no longer open", noticed && link.folder(r, "", false).isEmpty());
    }

    /** A phone with its screen off waits only to be rung. */
    static void ringing(Link.Route r, String n) throws Exception {
        link.report(r, "battery=57\nplugged=usb\ncharging=1\nfull=0\nleft=80\nsound=silent\nringing=0\nfree=1000000000\ntotal=64000000000");
        String status = call("Status");
        check(n + "battery and charging", status.contains("57%, charging, full in about 1 h 20 min")
                && status.contains("battery-level-50-charging-symbolic"));
        check(n + "for the top bar", call("Phone").contains("\"battery\": 57"));
        boolean refused = false;
        try { link.report(r, "nonsense"); } catch (IOException e) { refused = true; }
        check(n + "a report without a battery isn't one", refused);

        long seen = System.currentTimeMillis();
        Future<Link.Shot> nap = threads.submit(() -> link.nap(r, seen, 60));
        Thread.sleep(600);
        check(n + "laptop knows the screen is off", call("Status").contains("\"asleep\": true"));
        call("TextCopied", "not now " + r.name);
        Path file = dir.resolve("later.txt");
        Files.write(file, new byte[3]);
        call("Send", "['" + file + "']");
        Thread.sleep(2600); // also longer than the laptop takes to look whether the phone is still there
        check(n + "neither text nor file wakes it", !nap.isDone());
        long t = System.nanoTime();
        call("Ask", "ring", "0");
        Link.Shot s = nap.get(5, TimeUnit.SECONDS);
        check(n + "but ringing does (" + ms(t) + " ms)", s != null && s.todo() && ms(t) < 1500);
        Link.Task ring = null;
        for (Link.Task task : link.todo(r)) if (task.kind.equals("ring")) ring = task; else link.done(r, task, true);
        check(n + "it is on the list", ring != null);
        link.done(r, ring, true);
        check(n + "the laptop knows that it rings", call("Status").contains("\"state\": \"ringing\""));

        // The phone lies in a pocket and rings. It must be possible to stop that from the laptop.
        long rang = Long.parseLong(ring.id);
        nap = threads.submit(() -> link.nap(r, rang, 60));
        Thread.sleep(400);
        t = System.nanoTime();
        call("Ask", "hush", "0");
        s = nap.get(5, TimeUnit.SECONDS);
        List<Link.Task> left = link.todo(r);
        check(n + "stopping it from the laptop arrives (" + ms(t) + " ms)", s != null && ms(t) < 1500
                && left.size() == 1 && left.get(0).kind.equals("hush"));
        check(n + "the laptop says that it is stopping", call("Status").contains("\"state\": \"stopping\""));
        link.done(r, left.get(0), true);
        check(n + "and then that it is quiet", call("Status").contains("\"ring\": {}"));

        call("Ask", "ring", "0");
        ring = link.todo(r).get(0);
        link.done(r, ring, true);
        link.report(r, "battery=57\nringing=1\nmodel=Tést phone\nfindable=1");
        link.report(r, "battery=57\nringing=0\nmodel=Tést phone\nfindable=1");
        status = call("Status");
        check(n + "found and stopped on the phone: the laptop knows", status.contains("\"ring\": {}") && status.contains("model"));

        link.report(r, "battery=57\nringing=0\npaused=1");
        status = call("Status");
        check(n + "paused on the phone: the laptop knows", status.contains("\"phone\": false, \"paused\": true"));
        call("Ask", "ring", "0"); // refused
        check(n + "and doesn't ask it to ring", call("Status").contains("\"ring\": {}") && link.todo(r).isEmpty());
        link.nap(r, Long.MAX_VALUE, 1);
        check(n + "until it is back", call("Status").contains("\"paused\": false"));

        call("Ask", "ring", "0");
        call("Ask", "hush", "0");
        check(n + "stopped before the phone knew: nothing left to do", link.todo(r).isEmpty() && call("Status").contains("\"ring\": {}"));
        call("Ask", "ring", "0");
        link.done(r, link.todo(r).get(0), false);
        check(n + "a phone that may not ring says so", call("Status").contains("\"ring\": {}"));

        Future<Link.Shot> gone = threads.submit(() -> link.nap(r, Long.MAX_VALUE, 60));
        Thread.sleep(600);
        boolean before = call("Status").contains("\"asleep\": true");
        link.stopWaiting(null);
        try { gone.get(3, TimeUnit.SECONDS); } catch (ExecutionException e) { /* expected */ }
        Thread.sleep(2800);
        check(n + "laptop notices when it no longer waits", before && call("Status").contains("\"asleep\": false"));
        link.next(r, link.latest(r), Long.MAX_VALUE, 1);
    }

    static void everything(Link.Route r) throws Exception {
        String n = r.name + ": ";
        System.out.println("--- " + r.name);
        check(n + "answers", link.hello(r) != null);
        long last = link.latest(r);
        check(n + "laptop knows the route", call("Status").contains("\"route\": \"" + r.name + "\""));

        String text = "héllo 🌍 " + r.name + "\nline 2";
        Future<Link.Shot> waiting = threads.submit(() -> link.next(r, last, Long.MAX_VALUE, 20));
        Thread.sleep(500);
        long t = System.nanoTime();
        call("TextCopied", text);
        Link.Shot s = waiting.get(5, TimeUnit.SECONDS);
        check(n + "text to phone", s != null && text.equals(s.text));
        System.out.println("     took " + (System.nanoTime() - t) / 1_000_000 + " ms");
        clipboard();
        check(n + "text to laptop", link.send(r, text) && ("T" + text).equals(clipboard()));

        byte[] shot = Files.readAllBytes(dir.resolve("phone.jpg"));
        String id = "shot-" + r.name;
        check(n + "new screenshot goes to the clipboard", upload(r, id, "shot", "s.jpg", shot, 2).equals("copied") && clipboard().startsWith("I"));
        check(n + "same screenshot not taken twice", upload(r, id, "shot", "s.jpg", shot, 2).equals("have"));
        check(n + "old screenshot leaves the clipboard alone",
                upload(r, id + "old", "shot", "s.jpg", shot, 90_000).equals("saved") && clipboard().equals("nothing"));

        byte[] file = random(3_000_001);
        t = System.nanoTime();
        check(n + "file to laptop", upload(r, "f1" + r.name, "file", "../../évil " + r.name + ".bin", file, 0).equals("saved"));
        System.out.printf("     3 MB took %d ms%n", (System.nanoTime() - t) / 1_000_000);
        check(n + "file is complete and in its folder", Arrays.equals(file, read(dir.resolve("files/évil " + r.name + ".bin"))));
        check(n + "empty file", upload(r, "f0" + r.name, "file", "empty.txt", new byte[0], 0).equals("saved"));

        // The connection breaks half-way; the second attempt must only send the rest.
        int[] sent = {0};
        try {
            link.upload(r, "f2" + r.name, "file", "cut.bin", file.length, 0, new ByteArrayInputStream(file), (done, total) -> {
                if (done > 1_500_000) throw new IOException("cut");
            });
        } catch (IOException e) { /* expected */ }
        Thread.sleep(700);
        long[] first = {-1};
        link.upload(r, "f2" + r.name, "file", "cut " + r.name + ".bin", file.length, 0, new ByteArrayInputStream(file), (done, total) -> {
            if (first[0] < 0) first[0] = done;
        });
        check(n + "interrupted upload continues (from " + first[0] + ")", first[0] > 200_000
                && Arrays.equals(file, read(dir.resolve("files/cut " + r.name + ".bin"))));

        Path out = dir.resolve("to phone ü " + r.name + ".bin");
        Files.write(out, file);
        waiting = threads.submit(() -> link.next(r, Long.MAX_VALUE, 0, 20));
        call("Send", "['" + out + "']");
        s = waiting.get(5, TimeUnit.SECONDS);
        check(n + "phone is told about a file", s != null && s.todo());
        List<Link.Task> tasks = link.todo(r);
        Link.Task task = tasks.get(0);
        check(n + "file is listed", tasks.size() == 1 && task.kind.equals("file")
                && task.size == file.length && task.name.equals(out.getFileName().toString()));
        ByteArrayOutputStream got = new ByteArrayOutputStream();
        link.download(r, task, 0, got, null);
        check(n + "file to phone", Arrays.equals(file, got.toByteArray()));
        got.reset();
        got.write(file, 0, 1_000_000);
        link.download(r, task, 1_000_000, got, null);
        check(n + "interrupted download continues", Arrays.equals(file, got.toByteArray()));
        link.done(r, task, true);
        check(n + "file is off the list", link.todo(r).isEmpty());

        // Cancelled on the laptop, in the middle of it. A small file would be on its way completely before that.
        Path large = dir.resolve("large " + r.name + ".bin");
        try (RandomAccessFile f = new RandomAccessFile(large.toFile(), "rw")) { f.setLength(40_000_000); }
        call("Send", "['" + large + "']");
        Link.Task again = null;
        for (int i = 0; i < 40 && again == null; i++) {
            for (Link.Task x : link.todo(r)) again = x;
            Thread.sleep(50);
        }
        Link.Task unwanted = again;
        boolean[] asked = {false};
        got.reset();
        boolean cut = false;
        try {
            link.download(r, unwanted, 0, got, (done, total) -> {
                if (asked[0] || done < 300_000) return;
                asked[0] = true;
                try { call("Cancel", unwanted.id); } catch (Exception e) { throw new IOException(e); }
            });
        } catch (Link.Refused e) {
            System.out.println("     refused instead of cut off");
        } catch (IOException e) { cut = true; }
        boolean gone = false;
        try { link.download(r, unwanted, got.size(), got, null); } catch (Link.Refused e) { gone = true; }
        check(n + "cancelled on the laptop in the middle (after " + got.size() / 1000 + " KB)", cut && gone && link.todo(r).isEmpty());

        // Cancelled on the phone, both ways.
        boolean stopped = false;
        call("Send", "['" + out + "']");
        for (int i = 0; i < 40 && link.todo(r).isEmpty(); i++) Thread.sleep(50);
        Link.Task mine = link.todo(r).get(0);
        try { link.download(r, mine, 0, new ByteArrayOutputStream(), (done, total) -> { throw new Link.Cancelled(); }); }
        catch (Link.Cancelled e) { stopped = true; }
        link.done(r, mine, false);
        check(n + "cancelled on the phone while receiving", stopped && link.todo(r).isEmpty());
        stopped = false;
        try {
            link.upload(r, "f3" + r.name, "file", "no.bin", file.length, 0, new ByteArrayInputStream(file),
                    (done, total) -> { throw new Link.Cancelled(); });
        } catch (Link.Cancelled e) { stopped = true; }
        check(n + "cancelled on the phone while sending", stopped && link.hello(r) != null && !Files.exists(dir.resolve("files/no.bin")));

        // Paused on the laptop, in the middle of a file: nothing goes across, nothing is lost, and the phone is told both times.
        link.todo(r);
        check(n + "not paused at first", !link.paused);
        long seenAll = Long.MAX_VALUE;
        Future<Link.Shot> news = threads.submit(() -> link.next(r, seenAll, seenAll, 20));
        call("Send", "['" + large + "']");
        for (int i = 0; i < 40 && link.todo(r).isEmpty(); i++) Thread.sleep(50);
        Link.Task held = link.todo(r).get(0);
        got.reset();
        asked[0] = cut = false;
        try {
            link.download(r, held, 0, got, (done, total) -> {
                if (asked[0] || done < 300_000) return;
                asked[0] = true;
                try { call("Set", "sharing", "false"); } catch (Exception e) { throw new IOException(e); }
            });
        } catch (IOException e) { cut = true; }
        t = System.nanoTime();
        check(n + "paused there: the file stops (after " + got.size() / 1000 + " KB), and the phone hears why", cut
                && news.get(5, TimeUnit.SECONDS) == null && link.paused);
        check(n + "the list is empty until that is over", link.todo(r).isEmpty() && link.paused);
        gone = false;
        try { link.download(r, held, got.size(), got, null); } catch (Link.Refused e) { gone = true; } catch (IOException e) { /* right */ }
        check(n + "but the file isn't given up", !gone);
        check(n + "nor is it news", link.next(r, seenAll, 0, 1) == null);
        call("Ask", "ring", "0");
        check(n + "ringing still works", link.todo(r).size() == 1 && link.todo(r).get(0).kind.equals("ring"));
        call("Ask", "hush", "0");
        for (Link.Task x : link.todo(r)) link.done(r, x, true);
        call("Ask", "shots", "1"); // refused
        news = threads.submit(() -> link.next(r, seenAll, seenAll, 20));
        Thread.sleep(300);
        t = System.nanoTime();
        call("Set", "sharing", "true");
        check(n + "resumed: the phone hears it at once", news.get(5, TimeUnit.SECONDS) == null && !link.paused && ms(t) < 2000);
        List<Link.Task> back = link.todo(r);
        check(n + "and the file is there again, alone", back.size() == 1 && back.get(0).id.equals(held.id));
        link.download(r, held, got.size(), got, null);
        check(n + "and goes on where it stopped", got.size() == 40_000_000);
        link.done(r, held, true);

        call("Set", "sharing", "false");
        boolean refused = false;
        try { link.folder(r, "", false); } catch (Link.Refused e) { refused = true; }
        check(n + "paused: no look into folders", refused);
        refused = false;
        try { upload(r, "p" + r.name, "file", "x", file, 0); } catch (Link.NotNow e) { refused = e.told; }
        check(n + "paused: nothing is taken, for now", refused);
        call("Set", "sharing", "true");
        check(n + "and afterwards it is", upload(r, "p" + r.name, "file", "x", file, 0).equals("saved"));
        refused = false;
        try { link.upload(r, "huge" + r.name, "file", "huge.bin", 1L << 50, 0, new ByteArrayInputStream(file), null); }
        catch (Link.NotNow e) { refused = !e.told; }
        check(n + "a disk without room for it is mentioned before anything is sent", refused);

        // Laptop's screen: enough frames, the first one complete, and a clean stop.
        try (Socket screen = link.stream(r, "GET /screen?size=640&kbps=800")) {
            DataInputStream in = new DataInputStream(screen.getInputStream());
            DataOutputStream answer = new DataOutputStream(screen.getOutputStream());
            int frames = 0, bytes = 0;
            boolean key = false;
            t = System.nanoTime();
            while (frames < 40) {
                int kind = in.readUnsignedByte(), number = in.readInt();
                byte[] data = new byte[in.readInt()];
                in.readFully(data);
                if (kind == 0) continue;
                if (kind == 3) {
                    // Asked for less, as apps before 2.2 did, the laptop still sends all of its 1280x720.
                    check(n + "size comes first, and is the full one", frames == 0 && new String(data).equals("1280x720"));
                    continue;
                }
                if (frames++ == 0) key = kind == 2 && (data[4] & 31) == 7 || kind == 2 && (data[4] & 31) == 9 || kind == 2 && (data[3] & 31) == 7;
                bytes += data.length;
                answer.writeByte(1);
                answer.writeInt(number);
            }
            check(n + "laptop screen arrives", key && bytes > 1000);
            System.out.printf("     40 frames in %d ms, %d KB%n", (System.nanoTime() - t) / 1_000_000, bytes / 1000);
            answer.writeByte(3);
            answer.writeInt(0);
        }

        // Stopped on the laptop: the phone is told, and doesn't get back in with the same viewing, but with a new one.
        try (Socket screen = link.stream(r, "GET /screen?size=640&kbps=800&id=stopme" + r.name)) {
            DataInputStream in = new DataInputStream(screen.getInputStream());
            int kind = -1;
            boolean told = false;
            t = System.nanoTime();
            for (int i = 0; ms(t) < 8000 && kind != 4; i++) {
                kind = in.readUnsignedByte();
                in.readInt();
                in.readFully(new byte[in.readInt()]);
                if (kind == 2 && !told) { told = true; t = System.nanoTime(); call("StopScreen", "watch"); }
            }
            check(n + "stopped on the laptop: the phone is told (" + ms(t) + " ms)", kind == 4);
        }
        refused = false;
        try { link.stream(r, "GET /screen?size=640&kbps=800&id=stopme" + r.name).close(); } catch (Link.Refused e) { refused = true; }
        check(n + "that viewing is over", refused);
        try (Socket screen = link.stream(r, "GET /screen?size=640&kbps=800&id=new" + r.name)) {
            check(n + "a new one works", screen.getInputStream().read() >= 0);
        }

        // A viewer that confirms nothing still hears from the laptop, and a new connection of the same viewer ends it.
        try (Socket stuck = link.stream(r, "GET /screen?size=640&kbps=800&id=v" + r.name.length())) {
            DataInputStream in = new DataInputStream(stuck.getInputStream());
            long began = System.nanoTime(), before = began, gap = 0;
            while (System.nanoTime() - began < 3_000_000_000L) {
                in.readUnsignedByte();
                in.readInt();
                in.readFully(new byte[in.readInt()]);
                gap = Math.max(gap, System.nanoTime() - before);
                before = System.nanoTime();
            }
            check(n + "never silent for long", gap < 2_000_000_000L);
            try (Socket other = link.stream(r, "GET /screen?size=640&kbps=800&id=other");
                 Socket next = link.stream(r, "GET /screen?size=640&kbps=800&id=v" + r.name.length())) {
                stuck.setSoTimeout(4000);
                boolean ended = false;
                try {
                    while (in.read() >= 0) { }
                    ended = true;
                } catch (java.net.SocketTimeoutException e) {
                    // still open and silent
                } catch (IOException e) {
                    ended = true;
                }
                check(n + "old stream ends when its viewer is back", ended);
                check(n + "other viewers go on", other.getInputStream().read() >= 0 && next.getInputStream().read() >= 0);
            }
        }
    }
}
