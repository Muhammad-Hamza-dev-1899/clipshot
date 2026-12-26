package org.clipshot;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Ways to the laptop that aren't an ordinary network: the relay server and Bluetooth. Each one is a port on this
 * phone (127.0.0.1) that leads to the laptop's service, so the rest of the app doesn't notice the difference.
 * What goes through is the encrypted connection to the laptop; another app that found the port could do nothing
 * with it without this phone's key. Plain Java, so it can be tested without a phone.
 */
abstract class Tunnel implements Closeable {
    private final ServerSocket door;

    Tunnel() throws IOException { door = new ServerSocket(0, 20, InetAddress.getByName("127.0.0.1")); }

    final void start() {
        thread(() -> {
            while (!door.isClosed()) {
                try {
                    Socket app = door.accept();
                    app.setTcpNoDelay(true);
                    thread(() -> {
                        try {
                            carry(app);
                        } catch (IOException | RuntimeException e) {
                            // the caller sees its connection close and tries again
                        } finally {
                            shut(app);
                        }
                    });
                } catch (IOException e) {
                    // closed
                }
            }
        });
    }

    final String address() { return "127.0.0.1:" + door.getLocalPort(); }

    /** Carries one connection until it ends. */
    abstract void carry(Socket app) throws IOException;

    @Override public void close() { shut(door); }

    static void shut(Closeable c) {
        try {
            c.close();
        } catch (IOException ignored) {
            // nothing left to do
        }
    }

    static void thread(Runnable r) {
        Thread t = new Thread(r, "tunnel");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------ relay

    /** Each connection becomes one WebSocket to the relay server. Binary = data, "ack N" = N bytes taken. */
    static final class Relay extends Tunnel {
        private static final int WINDOW = 1024 * 1024, CHUNK = 64 * 1024;
        private final String url, room;

        Relay(String url, String room) throws IOException {
            this.url = url;
            this.room = room;
            start();
        }

        boolean matches(String url, String room) { return this.url.equals(url) && this.room.equals(room); }

        @Override void carry(Socket app) throws IOException {
            try (WebSocket ws = new WebSocket(url, "/v1/dial/" + room)) {
                Object lock = new Object();
                long[] flying = {0};
                boolean[] closed = {false};
                if (!"open".equals(ws.next(15_000))) return; // the laptop is there but didn't pick up
                thread(() -> {
                    byte[] buffer = new byte[CHUNK];
                    try {
                        InputStream in = app.getInputStream();
                        for (int n; (n = in.read(buffer)) > 0; ) {
                            synchronized (lock) {
                                while (flying[0] >= WINDOW && !closed[0]) lock.wait();
                                if (closed[0]) return;
                                flying[0] += n;
                            }
                            ws.send(2, buffer, n);
                        }
                    } catch (IOException | InterruptedException e) {
                        // ends below
                    }
                    shut(ws);
                });
                try {
                    OutputStream out = app.getOutputStream();
                    int taken = 0;
                    for (Object m; (m = ws.next(0)) != null; ) {
                        if (m instanceof byte[]) {
                            out.write((byte[]) m);
                            taken += ((byte[]) m).length;
                            if (taken >= WINDOW / 8) {
                                byte[] ack = ("ack " + taken).getBytes(StandardCharsets.UTF_8);
                                ws.send(1, ack, ack.length);
                                taken = 0;
                            }
                        } else if (((String) m).startsWith("ack ")) {
                            synchronized (lock) {
                                flying[0] -= Long.parseLong(((String) m).substring(4));
                                lock.notifyAll();
                            }
                        }
                    }
                } finally {
                    synchronized (lock) {
                        closed[0] = true;
                        lock.notifyAll();
                    }
                }
            }
        }
    }

    /** Just enough of RFC 6455 for the relay. */
    static final class WebSocket implements Closeable {
        private static final int MAX = 1024 * 1024;
        private final Socket socket;
        private final DataInputStream in;
        private final OutputStream out;
        private final SecureRandom random = new SecureRandom();

        WebSocket(String url, String path) throws IOException {
            URI u = URI.create(url);
            boolean tls = "wss".equals(u.getScheme());
            int port = u.getPort() > 0 ? u.getPort() : tls ? 443 : 80;
            Socket raw = new Socket();
            try {
                raw.connect(new InetSocketAddress(u.getHost(), port), 8000);
                raw.setTcpNoDelay(true);
                raw.setSoTimeout(15_000);
                if (tls) {
                    SSLSocket s = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                            .createSocket(raw, u.getHost(), port, true);
                    SSLParameters p = s.getSSLParameters();
                    p.setEndpointIdentificationAlgorithm("HTTPS"); // the certificate must be for this server's name
                    s.setSSLParameters(p);
                    s.startHandshake();
                    raw = s;
                }
                socket = raw;
                in = new DataInputStream(new java.io.BufferedInputStream(raw.getInputStream(), 65536));
                out = raw.getOutputStream();
                byte[] key = new byte[16];
                random.nextBytes(key);
                String base = u.getRawPath() == null ? "" : u.getRawPath().replaceAll("/+$", "");
                String query = u.getRawQuery() == null ? "" : "?" + u.getRawQuery();
                out.write(("GET " + base + path + query + " HTTP/1.1\r\nHost: " + u.getHost()
                        + (u.getPort() > 0 ? ":" + u.getPort() : "") + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                        + "Sec-WebSocket-Key: " + Base64.getEncoder().encodeToString(key)
                        + "\r\nSec-WebSocket-Version: 13\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                StringBuilder head = new StringBuilder();
                while (head.indexOf("\r\n\r\n") < 0) {
                    int b = in.read();
                    if (b < 0 || head.length() > 8000) throw new IOException("relay closed the connection");
                    head.append((char) b);
                }
                if (!head.toString().startsWith("HTTP/1.1 101")) {
                    throw new IOException("relay: " + head.substring(0, head.indexOf("\r\n")));
                }
            } catch (IOException | RuntimeException e) {
                shut(raw);
                throw e;
            }
        }

        synchronized void send(int type, byte[] data, int length) throws IOException {
            byte[] frame = new byte[length + 14];
            int at = 0;
            frame[at++] = (byte) (0x80 | type);
            if (length < 126) {
                frame[at++] = (byte) (0x80 | length);
            } else if (length < 65536) {
                frame[at++] = (byte) (0x80 | 126);
                frame[at++] = (byte) (length >> 8);
                frame[at++] = (byte) length;
            } else {
                frame[at++] = (byte) (0x80 | 127);
                for (int shift = 56; shift >= 0; shift -= 8) frame[at++] = (byte) ((long) length >> shift);
            }
            byte[] mask = new byte[4];
            random.nextBytes(mask);
            for (byte b : mask) frame[at++] = b;
            for (int i = 0; i < length; i++) frame[at++] = (byte) (data[i] ^ mask[i & 3]);
            out.write(frame, 0, at);
        }

        /** The next message: byte[] or String. Null when the other side has closed. */
        Object next(int timeoutMs) throws IOException {
            socket.setSoTimeout(timeoutMs);
            byte[] message = new byte[0];
            int type = 0;
            while (true) {
                int first = in.read();
                if (first < 0) return null;
                int second = in.readUnsignedByte(), op = first & 15;
                long size = second & 127;
                if (size == 126) size = in.readUnsignedShort();
                else if (size == 127) size = in.readLong();
                if (size < 0 || size + message.length > MAX || (second & 128) != 0) throw new IOException("bad frame");
                byte[] data = new byte[(int) size];
                in.readFully(data);
                if (op == 8) return null;
                if (op == 9) send(10, data, data.length);
                if (op >= 8) continue;
                if (op != 0) type = op;
                if (message.length == 0) {
                    message = data;
                } else {
                    byte[] both = java.util.Arrays.copyOf(message, message.length + data.length);
                    System.arraycopy(data, 0, both, message.length, data.length);
                    message = both;
                }
                if ((first & 128) != 0) return type == 1 ? new String(message, StandardCharsets.UTF_8) : message;
            }
        }

        @Override public void close() {
            try {
                socket.setSoTimeout(1000);
                send(8, new byte[] {3, (byte) 232}, 2); // 1000: normal end
            } catch (IOException ignored) {
                // it is gone already
            }
            shut(socket);
        }
    }

    // ------------------------------------------------------------ Bluetooth

    /** Several connections over a single serial link. See Mux in the laptop's bridges.py for the format. */
    static final class Mux extends Tunnel {
        private static final int OPEN = 1, DATA = 2, TAKEN = 3, CLOSE = 4;
        // CONFIRM must stay well below the other side's window, or it would wait for confirmations that never come.
        private static final int WINDOW = 64 * 1024, CONFIRM = 12 * 1024, CHUNK = 8 * 1024;
        static long idleMs = 5000; // tests are less patient

        private static final class Stream {
            final Socket app;
            long flying;
            int unconfirmed; // only for the receiving thread
            boolean closed;
            Stream(Socket app) { this.app = app; }
        }

        private final Closeable link;
        private final DataInputStream in;
        private final OutputStream out;
        private final Map<Integer, Stream> streams = new ConcurrentHashMap<>();
        private final LinkedBlockingQueue<byte[]> outgoing = new LinkedBlockingQueue<>();
        private int last;
        private boolean retired;
        private volatile long used = System.nanoTime(); // when data last went through
        volatile boolean alive = true;

        Mux(Closeable link, InputStream in, OutputStream out) throws IOException {
            this.link = link;
            this.in = new DataInputStream(in);
            this.out = out;
            start();
            thread(this::receive);
            thread(this::write);
        }

        private void send(int number, int kind, byte[] data, int length) {
            byte[] m = new byte[5 + length];
            m[0] = (byte) (number >> 8);
            m[1] = (byte) number;
            m[2] = (byte) kind;
            m[3] = (byte) (length >> 8);
            m[4] = (byte) length;
            System.arraycopy(data, 0, m, 5, length);
            outgoing.add(m);
        }

        /** Only one thread writes; see the laptop's Mux for why. */
        private void write() {
            try {
                while (true) {
                    out.write(outgoing.take());
                    out.flush();
                }
            } catch (IOException | InterruptedException e) {
                close();
            }
        }

        private void receive() {
            try {
                while (true) {
                    int number = in.readUnsignedShort(), kind = in.readUnsignedByte();
                    byte[] data = new byte[in.readUnsignedShort()];
                    in.readFully(data);
                    Stream s = streams.get(number);
                    if (s == null) continue;
                    used = System.nanoTime();
                    if (kind == DATA) {
                        try {
                            s.app.getOutputStream().write(data);
                        } catch (IOException e) {
                            continue; // carry() notices and closes it
                        }
                        // Not for every message: each answer takes time away from the data itself.
                        int n = s.unconfirmed += data.length;
                        if (n < CONFIRM) continue;
                        s.unconfirmed = 0;
                        send(number, TAKEN, new byte[] {(byte) (n >> 24), (byte) (n >> 16), (byte) (n >> 8), (byte) n}, 4);
                    } else if (kind == TAKEN) {
                        synchronized (s) {
                            s.flying -= java.nio.ByteBuffer.wrap(data).getInt();
                            s.notifyAll();
                        }
                    } else if (kind == CLOSE) {
                        drop(number, s);
                    }
                }
            } catch (IOException | RuntimeException e) {
                close();
            }
        }

        private void drop(int number, Stream s) {
            streams.remove(number, s);
            synchronized (s) {
                s.closed = true;
                s.notifyAll();
            }
            shut(s.app);
        }

        @Override void carry(Socket app) throws IOException {
            if (!alive) return;
            Stream s = new Stream(app);
            int number;
            synchronized (this) {
                do last = last % 65535 + 1; while (streams.containsKey(last));
                number = last;
                streams.put(number, s);
            }
            try {
                send(number, OPEN, new byte[0], 0);
                byte[] buffer = new byte[CHUNK];
                InputStream input = app.getInputStream();
                for (int n; (n = input.read(buffer)) > 0; ) {
                    synchronized (s) {
                        while (s.flying >= WINDOW && !s.closed) s.wait();
                        if (s.closed) return;
                        s.flying += n;
                    }
                    used = System.nanoTime();
                    send(number, DATA, buffer, n);
                }
            } catch (InterruptedException e) {
                // ends below
            } finally {
                boolean mine = !s.closed;
                drop(number, s);
                if (mine && alive) send(number, CLOSE, new byte[0], 0);
            }
        }

        /**
         * Not needed any more: closes once no data has gone through for a few seconds, so that transfers can finish.
         * Open connections alone don't count, because Android keeps finished ones for minutes to use them again.
         */
        synchronized void retire() {
            if (retired || !alive) return;
            retired = true;
            used = System.nanoTime();
            thread(() -> {
                while (true) {
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException e) {
                        return;
                    }
                    synchronized (this) {
                        if (!retired || !alive) return;
                        if (System.nanoTime() - used > idleMs * 1_000_000) {
                            close();
                            return;
                        }
                    }
                }
            });
        }

        /** Takes back {@link #retire}. False when it is too late or the link has broken. */
        synchronized boolean reuse() {
            retired = false;
            return alive;
        }

        @Override public void close() {
            synchronized (this) {
                if (!alive) return;
                alive = false;
            }
            super.close();
            outgoing.add(new byte[0]); // lets the writing thread notice
            shut(link);
            for (Map.Entry<Integer, Stream> e : streams.entrySet()) drop(e.getKey(), e.getValue());
        }
    }
}
