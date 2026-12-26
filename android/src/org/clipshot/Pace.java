package org.clipshot;

import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;

/**
 * Decides when the next picture may go out, and how much data a second to aim for, from how quickly the laptop
 * confirms them. A slow connection gets fewer pictures, each of the screen as it is at that moment.
 * The same rules as Pace in the laptop's screen.py. Times are in seconds.
 */
final class Pace {
    static final double STUCK = 0.9; // without an answer for this long, nothing more is sent
    private final double lowest, highest, burst, ahead;
    private final TreeMap<Integer, double[]> flying = new TreeMap<>(); // number -> time sent, kilobits
    private double answered; // when the last answer came; 0 before the first one
    private double kbps;

    /** burst: seconds of data in a big picture. ahead: seconds of data that may be under way. */
    Pace(double start, double lowest, double highest, double burst, double ahead) {
        kbps = start;
        this.lowest = lowest;
        this.highest = highest;
        this.burst = burst;
        this.ahead = ahead;
    }

    synchronized double kbps() { return kbps; }

    synchronized void sent(int number, int bytes, double now) {
        flying.put(number, new double[] {now, bytes * 8 / 1000.0});
    }

    synchronized void confirmed(int number, double now) {
        for (Iterator<Map.Entry<Integer, double[]>> i = flying.headMap(number, true).entrySet().iterator(); i.hasNext(); ) {
            Map.Entry<Integer, double[]> e = i.next();
            i.remove();
            if (e.getKey() == number) learn(e.getValue()[1], now - Math.max(e.getValue()[0], answered));
        }
        answered = now;
        notifyAll();
    }

    /** The connection has just carried this much. That it was little says something only about a big picture. */
    private void learn(double kilobits, double seconds) {
        double measured = kilobits / Math.max(seconds, 0.001);
        if (measured > kbps) kbps = Math.min(highest, Math.min(measured, kbps * 1.5));
        else if (measured < kbps * 0.8 && kilobits > kbps * burst / 2) kbps = Math.max(lowest, Math.max(measured, kbps * 0.7));
    }

    synchronized boolean free(double now) {
        if (flying.isEmpty()) return true;
        double under = 0;
        for (double[] f : flying.values()) under += f[1];
        return now - flying.firstEntry().getValue()[0] < STUCK && under < kbps * ahead;
    }

    /** Waits until there is room for a picture; false if there is still none after that time. */
    synchronized boolean room(long ms) {
        long end = System.nanoTime() + ms * 1_000_000;
        while (!free(System.nanoTime() / 1e9)) {
            long left = (end - System.nanoTime()) / 1_000_000;
            if (left <= 0) return false;
            try {
                wait(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /** For how long the laptop has owed an answer. Before its first one it may still be opening the window. */
    synchronized double overdue(double now) {
        return answered != 0 && !flying.isEmpty() ? now - flying.firstEntry().getValue()[0] : 0;
    }

    /**
     * A screen that stands still is sent again, a little sharper each time, until nothing is left to improve.
     * At least 3 times, because some decoders show a picture only when another one follows.
     */
    static final class Still {
        private static final int LEAST = 3, MOST = 60, NOTHING_NEW = 1500;
        private int repeats = MOST;

        void changed() { repeats = 0; }

        void sent(int bytes) {
            if (++repeats > LEAST && bytes < NOTHING_NEW) repeats = MOST;
        }

        boolean more() { return repeats < MOST; }
    }
}
