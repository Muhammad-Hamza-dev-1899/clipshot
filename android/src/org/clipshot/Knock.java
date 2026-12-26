package org.clipshot;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Listens for the laptop, which knocks when it is back in this network. So this phone can sleep instead of looking for it
 * again and again: a packet that arrives wakes it. The laptop's side is Doorbell in clipshot.py. Plain Java.
 */
final class Knock implements AutoCloseable {
    private static final long AGAIN_MS = 2000; // it knocks several times, but one search at a time is enough

    private final DatagramSocket door;
    private final String key;
    private final Runnable heard;
    private long latest, when;

    /** {@code heard} runs in the listening thread. */
    Knock(int port, String key, Runnable heard) throws IOException {
        this.key = key;
        this.heard = heard;
        door = new DatagramSocket(port);
        Tunnel.thread(this::listen);
    }

    private void listen() {
        byte[] buffer = new byte[200];
        while (!door.isClosed()) {
            DatagramPacket p = new DatagramPacket(buffer, buffer.length);
            try {
                door.receive(p);
            } catch (IOException e) {
                if (door.isClosed()) return;
                try {
                    Thread.sleep(1000); // whatever it is, it must not keep the phone busy
                } catch (InterruptedException stop) {
                    return;
                }
                continue;
            }
            if (!genuine(new String(buffer, 0, p.getLength(), StandardCharsets.US_ASCII))) continue;
            long now = System.nanoTime() / 1_000_000;
            if (when != 0 && now - when < AGAIN_MS) continue;
            when = now;
            heard.run();
        }
    }

    /** From the paired laptop, and not a recording of an earlier one: others must not be able to keep this phone awake. */
    private boolean genuine(String said) {
        String[] part = said.split(" ");
        if (part.length != 3 || !part[0].equals("CLIPSHOT1!") || !part[1].matches("\\d{1,18}")) return false;
        long number = Long.parseLong(part[1]);
        if (number <= latest) return false;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(ascii(key), "HmacSHA256"));
            StringBuilder right = new StringBuilder();
            for (byte b : mac.doFinal(ascii("knock:" + part[1]))) right.append(String.format("%02x", b));
            if (!MessageDigest.isEqual(ascii(right.toString()), ascii(part[2]))) return false;
        } catch (GeneralSecurityException e) {
            throw new AssertionError(e); // every phone has this
        }
        latest = number;
        return true;
    }

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    @Override public void close() { door.close(); }
}
