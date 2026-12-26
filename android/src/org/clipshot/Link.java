package org.clipshot;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** The connection to the laptop. Plain Java, so it can be tested without a phone. */
final class Link {
    static final int PORT = Integer.getInteger("clipshot.port", 8747); // the property is for tests
    static final int MAX_IMAGE = 40 * 1024 * 1024;
    static final int MAX_TEXT = 200_000; // characters; more doesn't fit on Android's clipboard

    /** Which of the phone's networks to go through. A Wi-Fi without internet is not the one Android picks itself. */
    interface Net {
        HttpURLConnection open(URL url) throws IOException;
        Socket socket() throws IOException;
        Net DEFAULT = new Net() {
            public HttpURLConnection open(URL url) throws IOException { return (HttpURLConnection) url.openConnection(); }
            public Socket socket() { return new Socket(); }
        };
    }

    /** One way to reach the laptop. */
    static final class Route {
        static final int NEAR = 0, FAR = 1, BLUETOOTH = 2;
        final int kind;
        final String name, address;
        final Net net;
        Route(int kind, String name, String address, Net net) {
            this.kind = kind; this.name = name; this.net = net;
            this.address = address.indexOf(':') < 0 ? address + ":" + PORT : address;
        }
        static Route to(String address) { return new Route(NEAR, "Wi-Fi", address, Net.DEFAULT); }
        String host() { return address.substring(0, address.lastIndexOf(':')); }
        int port() { return Integer.parseInt(address.substring(address.lastIndexOf(':') + 1)); }
        @Override public String toString() { return name + " " + address; }
    }

    /** Something copied on the laptop: either text or a picture. Neither: there is something to do, see {@link #todo}. */
    static final class Shot {
        final long id;
        final String text;
        final byte[] png;
        Shot(long id, String text, byte[] png) { this.id = id; this.text = text; this.png = png; }
        boolean todo() { return text == null && png == null; }
    }

    /** What the laptop wants from this phone: "file" to fetch, "shots" to send, "cast" or "watch" a screen, "ring", "hush". */
    static final class Task {
        final String kind, id, name, path;
        final long size;
        final int days;
        Task(String kind, String id, long size, String name, int days) { this(kind, id, size, name, days, "/file/" + id); }
        private Task(String kind, String id, long size, String name, int days, String path) {
            this.kind = kind; this.id = id; this.size = size; this.name = name; this.days = days; this.path = path;
        }

        /** A file chosen on this phone. Another version of it gets another id, so that the two are never mixed. */
        static Task fetch(String at, String name, long size, long time) {
            String stamp = size + "-" + time;
            return new Task("fetch", "laptop-" + java.util.UUID.nameUUIDFromBytes(utf8(at + "\n" + stamp)), size, name, 0,
                    "/get?at=" + encode(at) + "&stamp=" + stamp);
        }
    }

    /** A file or folder on the laptop. {@code at} is what the laptop calls it, {@code where} says it for people. */
    static final class Entry {
        final boolean folder;
        final long size, time;
        final String name, at, where;
        Entry(boolean folder, long size, long time, String name, String at, String where) {
            this.folder = folder; this.size = size; this.time = time; this.name = name; this.at = at; this.where = where;
        }
    }

    interface Progress { void at(long done, long total) throws IOException; }

    static final class Paired {
        final String fingerprint, key, addresses;
        Paired(String fingerprint, String key, String addresses) {
            this.fingerprint = fingerprint; this.key = key; this.addresses = addresses;
        }
    }

    /** The laptop no longer accepts this phone's key. */
    static final class Rejected extends IOException {
        Rejected() { super("not paired"); }
    }

    /** No way leads to the laptop at the moment. */
    static final class Unreachable extends IOException {
        Unreachable() { super("Laptop not reachable"); }
    }

    /** The laptop is reachable but won't take this; trying again is pointless. */
    static class Refused extends IOException {
        Refused(String why) { super(why); }
    }

    /** Only for now: sharing is paused on the laptop, or its disk is full. What was meant for it is worth keeping. */
    static final class NotNow extends Refused {
        /** The laptop will say when that is over; see {@link #paused}. */
        final boolean told;
        NotNow(String why, boolean told) { super(why); this.told = told; }
    }
    private NotNow pausedThere() { return new NotNow("Sharing is paused on the laptop", tellsPause); }

    /** Whether sharing was paused on the laptop when it last answered a question for news or for its list. */
    volatile boolean paused;
    private volatile boolean tellsPause; // since 3.0
    private void noticePause(HttpURLConnection c) {
        String said = c.getHeaderField("X-Paused");
        tellsPause = said != null;
        paused = "1".equals(said);
    }

    /** Someone changed their mind about it. */
    static final class Cancelled extends IOException {
        Cancelled() { super("cancelled"); }
    }

    /** Accepts exactly one certificate, or (while pairing) records which one it saw. */
    private static final class Pin implements X509TrustManager {
        final String expected;
        volatile String seen;
        Pin(String expected) { this.expected = expected; }
        public void checkClientTrusted(X509Certificate[] c, String t) throws CertificateException {
            throw new CertificateException("not a server");
        }
        public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
            try {
                seen = hex(MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded()));
            } catch (Exception e) {
                throw new CertificateException(e);
            }
            if (expected != null && !expected.equals(seen)) throw new CertificateException("not the paired laptop");
        }
        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    private final SSLSocketFactory tls;
    /** Of this app, for the laptop's status. */
    static volatile String version = "";
    private final String key;
    private volatile Route waitingOn;
    private volatile HttpsURLConnection waiting;

    Link(String fingerprint, String key) throws Exception {
        this.tls = factory(new Pin(fingerprint));
        this.key = key;
    }

    private static SSLSocketFactory factory(Pin pin) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {pin}, null);
        return context.getSocketFactory();
    }

    private static HttpsURLConnection open(SSLSocketFactory tls, Route to, String path, int connectMs, int readMs)
            throws IOException {
        HttpsURLConnection c = (HttpsURLConnection) to.net.open(new URL("https", to.host(), to.port(), path));
        if (to.kind != Route.NEAR) connectMs *= 4;
        c.setSSLSocketFactory(tls);
        c.setHostnameVerifier((h, s) -> true); // identity comes from the pinned certificate, not the address
        c.setConnectTimeout(connectMs);
        c.setReadTimeout(readMs);
        c.setInstanceFollowRedirects(false);
        c.setUseCaches(false);
        return c;
    }

    private HttpsURLConnection open(Route to, String path, int connectMs, int readMs) throws IOException {
        HttpsURLConnection c = open(tls, to, path, connectMs, readMs);
        c.setRequestProperty("Authorization", "Bearer " + key);
        c.setRequestProperty("X-Route", encode(to.name));
        c.setRequestProperty("X-App", encode(version));
        return c;
    }

    private static int check(HttpURLConnection c) throws IOException {
        int status = c.getResponseCode();
        if (status == 401) throw new Rejected();
        return status;
    }

    // ------------------------------------------------------------ pairing

    static Paired pair(Route host, String typedCode) throws Exception {
        String code = Codes.plain(typedCode);
        Pin pin = new Pin(null);
        SSLSocketFactory tls = factory(pin);
        // The first request only learns the certificate, which the proof is then tied to.
        HttpsURLConnection hello = open(tls, host, "/ping", 4000, 8000);
        hello.getResponseCode();
        hello.disconnect();
        String fingerprint = pin.seen;
        byte[] secret = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(
                code.toCharArray(), utf8("clipshot-pair:" + fingerprint), 200_000, 256)).getEncoded();

        HttpsURLConnection c = open(factory(new Pin(fingerprint)), host, "/pair", 4000, 15000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.getOutputStream().write(utf8(proof(secret, "phone")));
        if (c.getResponseCode() != 200) return null; // wrong or expired code
        Map<String, String> reply = lines(new String(readAll(c.getInputStream(), 10_000), StandardCharsets.UTF_8));
        String theirs = String.valueOf(reply.get("proof"));
        if (!MessageDigest.isEqual(utf8(proof(secret, "laptop")), utf8(theirs))) return null;
        return new Paired(fingerprint, reply.get("key"), reply.get("addresses"));
    }

    private static String proof(byte[] secret, String who) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return hex(mac.doFinal(utf8(who)));
    }

    // ------------------------------------------------------------ requests

    /** How long to wait for an answer that takes the laptop no time. Longer means it is gone. */
    private static int quick(Route to) { return to.kind == Route.NEAR ? 4000 : 15_000; }

    /** Null when this route doesn't lead to the laptop; otherwise what the laptop says about itself. */
    Map<String, String> hello(Route to) throws Rejected { return hello(to, to.kind == Route.NEAR ? 3000 : 15_000); }

    Map<String, String> hello(Route to, int readMs) throws Rejected {
        try {
            HttpsURLConnection c = open(to, "/hello", 2000, readMs);
            int status = check(c);
            // Laptop versions before 2.0 don't know this question; any answer still proves who they are.
            return status == 200 ? lines(new String(readAll(c.getInputStream(), 10_000), StandardCharsets.UTF_8))
                    : status == 404 ? new HashMap<>() : null;
        } catch (Rejected e) {
            throw e;
        } catch (IOException e) {
            return null;
        }
    }

    /** Returns true when it reached the laptop's clipboard, false when it was only saved. */
    boolean send(Route to, byte[] image) throws IOException { return post(to, "/shot", image); }

    boolean send(Route to, String text) throws IOException { return post(to, "/text", utf8(text)); }

    private boolean post(Route to, String path, byte[] body) throws IOException {
        // A connection left over from before may lead to a laptop that is gone, and then nothing answers for long.
        if (hello(to) == null) throw new IOException("no answer");
        HttpsURLConnection c = open(to, path, 3000, 30000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(body.length);
        c.getOutputStream().write(body);
        return "copied".equals(result(c));
    }

    private String result(HttpsURLConnection c) throws IOException {
        int status = check(c);
        if (status == 423) throw pausedThere();
        if (status == 415) throw new Refused("The laptop can't open this kind of image");
        if (status == 413) throw new Refused("Too big to send");
        if (status == 507) throw new NotNow("The laptop's disk is full", false);
        if (status != 200) throw new IOException("laptop answered " + status);
        return new String(readAll(c.getInputStream(), 1000), StandardCharsets.UTF_8);
    }

    /**
     * Sends a file, continuing where an earlier attempt stopped. The id makes sure nothing arrives twice.
     * Returns "copied", "saved", or "have" when the laptop already had it.
     */
    String upload(Route to, String id, String kind, String name, long total, long ageSeconds,
                  InputStream in, Progress progress) throws IOException {
        try (InputStream input = in) {
            String path = "/upload/" + encode(id);
            String have = result(open(to, path + "?total=" + total, 2000, quick(to)));
            if (have.equals("have")) return have;
            long offset = Long.parseLong(have);
            for (long left = offset; left > 0; ) {
                long n = input.skip(left);
                if (n <= 0) {
                    if (input.read() < 0) throw new Refused("The file changed while it was being sent");
                    n = 1;
                }
                left -= n;
            }
            HttpsURLConnection c = open(to, path + "?kind=" + kind + "&name=" + encode(name) + "&offset=" + offset
                    + "&total=" + total + "&age=" + ageSeconds, 3000, 60000);
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(total - offset);
            try (OutputStream out = c.getOutputStream()) {
                byte[] buffer = new byte[65536];
                for (long done = offset; done < total; ) {
                    int n = input.read(buffer, 0, (int) Math.min(buffer.length, total - done));
                    if (n < 0) throw new Refused("The file changed while it was being sent");
                    out.write(buffer, 0, n);
                    done += n;
                    if (progress != null) progress.at(done, total);
                }
            }
            return result(c);
        }
    }

    /** Appends the rest of a file from the laptop to {@code out}, which already holds {@code offset} bytes. */
    void download(Route to, Task task, long offset, OutputStream out, Progress progress) throws IOException {
        HttpsURLConnection c = open(to, task.path, 3000, 60000);
        if (offset > 0) c.setRequestProperty("Range", "bytes=" + offset + "-");
        int status = check(c);
        if (status == 410) throw new Refused("“" + task.name + "” is no longer on the laptop");
        if (status == 423) throw pausedThere();
        if (status != 200 && status != 206) throw new IOException("laptop answered " + status);
        if (c.getHeaderFieldLong("X-Offset", 0) != offset) throw new Refused("The file changed on the laptop");
        long total = offset + c.getContentLengthLong();
        try (InputStream in = c.getInputStream()) {
            byte[] buffer = new byte[65536];
            long done = offset;
            for (int n; (n = in.read(buffer)) > 0; ) {
                out.write(buffer, 0, n);
                done += n;
                if (progress != null) progress.at(done, total);
            }
            if (done != total) throw new IOException("connection lost");
        }
    }

    /** What is in one of the laptop's folders; "" for the ones chosen there for this phone. */
    List<Entry> folder(Route to, String at, boolean newest) throws IOException {
        return entries(to, "/folder?at=" + encode(at) + (newest ? "&by=time" : ""), at);
    }

    /** Files and folders with all these words in their name. */
    List<Entry> find(Route to, String words) throws IOException { return entries(to, "/folder?find=" + encode(words), ""); }

    private List<Entry> entries(Route to, String path, String inside) throws IOException {
        HttpsURLConnection c = open(to, path, 3000, to.kind == Route.NEAR ? 15_000 : 40_000); // searching takes a moment
        int status = check(c);
        if (status == 404) throw new Refused("Update ClipShot on the laptop first");
        if (status == 410) throw new Refused("That folder is no longer there, or no longer meant for this phone");
        if (status == 423) throw pausedThere();
        if (status != 200) throw new IOException("laptop answered " + status);
        List<Entry> found = new ArrayList<>();
        for (String line : new String(readAll(c.getInputStream(), 4_000_000), StandardCharsets.UTF_8).split("\n")) {
            String[] f = line.split("\t", -1);
            if (f.length != 6) continue;
            String name = decode(f[3]), at = decode(f[4]);
            found.add(new Entry(f[0].equals("folder"), Long.parseLong(f[1]), Long.parseLong(f[2]), name,
                    at.isEmpty() ? inside + "/" + name : at, decode(f[5])));
        }
        return found;
    }

    /** Tells the laptop how this phone is doing. */
    void report(Route to, String about) throws IOException {
        HttpsURLConnection c = open(to, "/phone", 3000, quick(to));
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        byte[] body = utf8(about);
        c.setFixedLengthStreamingMode(body.length);
        c.getOutputStream().write(body);
        if (check(c) == 404) throw new Refused("Update ClipShot on the laptop first");
        result(c);
    }

    List<Task> todo(Route to) throws IOException {
        List<Task> tasks = new ArrayList<>();
        HttpsURLConnection c = open(to, "/todo", 2000, quick(to));
        if (check(c) == 404) return tasks; // laptop version before 2.0
        noticePause(c);
        for (String line : new String(readAll(c.getInputStream(), 1_000_000), StandardCharsets.UTF_8).split("\n")) {
            String[] f = line.split("\t");
            if (f.length == 5 && f[1].matches("\\d+")) {
                tasks.add(new Task(f[0], f[1], Long.parseLong(f[2]), decode(f[3]), Integer.parseInt(f[4])));
            }
        }
        return tasks;
    }

    void done(Route to, Task task, boolean ok) throws IOException {
        HttpsURLConnection c = open(to, "/done/" + task.id + (ok ? "" : "?failed"), 3000, 15000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(0);
        c.getOutputStream().close();
        result(c);
    }

    /** The number of the last thing copied on the laptop, to skip everything up to it. */
    long latest(Route to) throws IOException {
        HttpsURLConnection c = open(to, "/next?v=2&after=-1", 3000, 15000);
        int status = check(c);
        if (status != 204) throw new IOException("laptop answered " + status);
        return c.getHeaderFieldLong("X-Last-Id", 0);
    }

    /**
     * Waits up to {@code seconds} for news from the laptop; null if there was none. A laptop that has left the network
     * says nothing at all, so this is also how long it takes to notice.
     */
    Shot next(Route to, long after, long todoAfter, int seconds) throws IOException {
        return next(to, "/next?v=2&after=" + after + "&todo=" + todoAfter + "&wait=" + seconds, seconds);
    }

    /** With the screen off: waits only for the laptop to ring this phone. */
    Shot nap(Route to, long todoAfter, int seconds) throws IOException {
        return next(to, "/next?v=2&asleep=1&after=0&todo=" + todoAfter + "&wait=" + seconds, seconds);
    }

    private Shot next(Route to, String path, int seconds) throws IOException {
        HttpsURLConnection c = open(to, path, 3000, seconds * 1000 + quick(to));
        waitingOn = to;
        waiting = c;
        try {
            return next(c);
        } finally {
            waiting = null;
        }
    }

    /** Ends a running {@link #next} with an exception, unless it already uses the given route. */
    void stopWaiting(Route except) {
        HttpsURLConnection c = waiting;
        Route on = waitingOn;
        if (c != null && (except == null || !on.address.equals(except.address))) c.disconnect();
    }

    private Shot next(HttpsURLConnection c) throws IOException {
        int status = check(c);
        noticePause(c);
        if (status == 204) return null;
        if (status != 200) throw new IOException("laptop answered " + status);
        if (c.getHeaderField("X-Todo") != null) {
            readAll(c.getInputStream(), 10);
            return new Shot(c.getHeaderFieldLong("X-Todo", 0), null, null);
        }
        long id = Long.parseLong(c.getHeaderField("X-Shot-Id"));
        byte[] data = readAll(c.getInputStream(), MAX_IMAGE, c.getContentLengthLong());
        return String.valueOf(c.getContentType()).startsWith("text/")
                ? new Shot(id, new String(data, StandardCharsets.UTF_8), null) : new Shot(id, null, data);
    }

    /** Opens a two-way stream for screen sharing: "POST /screen" shows this phone, "GET /screen?…" the laptop. */
    Socket stream(Route to, String request) throws IOException {
        Socket raw = to.net.socket();
        try {
            raw.connect(new InetSocketAddress(to.host(), to.port()), 8000);
            raw.setTcpNoDelay(true);
            raw.setSoTimeout(100_000); // someone may first have to allow it on the laptop
            SSLSocket s = (SSLSocket) tls.createSocket(raw, to.host(), to.port(), true);
            s.startHandshake(); // checks the certificate
            s.getOutputStream().write(utf8(request + " HTTP/1.1\r\nHost: laptop\r\nAuthorization: Bearer " + key
                    + "\r\nX-Route: " + encode(to.name) + "\r\n\r\n"));
            InputStream in = s.getInputStream();
            StringBuilder head = new StringBuilder();
            while (head.indexOf("\r\n\r\n") < 0) {
                int b = in.read();
                if (b < 0 || head.length() > 4000) throw new IOException("no answer");
                head.append((char) b);
            }
            String status = head.substring(9, 12);
            if (status.equals("401")) throw new Rejected();
            if (status.equals("423")) throw pausedThere();
            if (status.equals("403")) throw new Refused("Not allowed on the laptop");
            if (status.equals("404")) throw new Refused("Update ClipShot on the laptop first");
            if (!status.equals("200")) throw new IOException("laptop answered " + status);
            s.setSoTimeout(20_000);
            return s;
        } catch (IOException | RuntimeException e) {
            raw.close();
            throw e;
        }
    }

    // ------------------------------------------------------------ finding the laptop

    /** Asks every network this phone is on, its own hotspot included. A null fingerprint matches any laptop. */
    static String discover(String fingerprint, int waitMs) {
        try {
            return discover(new DatagramSocket(), fingerprint, waitMs);
        } catch (IOException e) {
            return null;
        }
    }

    static String discover(DatagramSocket open, String fingerprint, int waitMs) {
        try (DatagramSocket socket = open) {
            socket.setBroadcast(true);
            byte[] question = utf8("CLIPSHOT1?");
            for (NetworkInterface net : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                try {
                    if (!net.isUp()) continue;
                    for (InterfaceAddress a : net.getInterfaceAddresses()) {
                        InetAddress to = net.isLoopback() ? null : a.getBroadcast();
                        if (to != null) socket.send(new DatagramPacket(question, question.length, to, PORT));
                    }
                } catch (IOException ignored) {
                    // this network can't broadcast; try the others
                }
            }
            long end = System.nanoTime() + waitMs * 1_000_000L;
            byte[] buffer = new byte[200];
            while (true) {
                int left = (int) ((end - System.nanoTime()) / 1_000_000L);
                if (left <= 0) return null;
                socket.setSoTimeout(left);
                DatagramPacket p = new DatagramPacket(buffer, buffer.length);
                socket.receive(p);
                String[] answer = new String(buffer, 0, p.getLength(), StandardCharsets.UTF_8).split(" ");
                if (answer.length == 2 && answer[0].equals("CLIPSHOT1")
                        && (fingerprint == null || fingerprint.equals(answer[1]))) {
                    return p.getAddress().getHostAddress();
                }
            }
        } catch (SocketTimeoutException e) {
            return null;
        } catch (IOException e) {
            return null;
        }
    }

    // ------------------------------------------------------------ helpers

    /** {@code size}: how much is to come. Knowing it saves holding a big picture in memory twice. */
    private static byte[] readAll(InputStream in, int limit, long size) throws IOException {
        if (size < 0) return readAll(in, limit);
        if (size > limit) throw new IOException("too large");
        byte[] all = new byte[(int) size];
        try (InputStream input = in) {
            new java.io.DataInputStream(input).readFully(all);
        }
        return all;
    }

    static byte[] readAll(InputStream in, int limit) throws IOException {
        try (InputStream input = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[65536];
            for (int n; (n = input.read(buffer)) > 0; ) {
                if (out.size() + n > limit) throw new IOException("too large");
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        }
    }

    private static Map<String, String> lines(String text) {
        Map<String, String> found = new HashMap<>();
        for (String line : text.split("\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) found.put(line.substring(0, eq), line.substring(eq + 1));
        }
        return found;
    }

    static String encode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s.replace("+", "%2B"), "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            throw new AssertionError(e);
        }
    }

    private static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    private static String hex(byte[] bytes) {
        StringBuilder s = new StringBuilder();
        for (byte b : bytes) s.append(String.format("%02x", b));
        return s.toString();
    }
}
