package org.clipshot;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Decides which way to the laptop to use: a shared network, else the internet, else Bluetooth. A shared network gets
 * a head start because it is the fastest; if it doesn't answer in that time, the others are tried at once instead of
 * waiting for it to fail. Plain Java, so that every case can be tested without a phone.
 */
final class Chooser {
    interface Ways {
        /** One attempt for each direct way; each returns null or throws when it leads nowhere. */
        List<Callable<Link.Route>> near();
        Link.Route far() throws IOException;
        Link.Route bluetooth() throws IOException;
        /** Another route is in use from now on. Must not wait for anything. */
        void changed(Link.Route from, Link.Route to);
        /** This route isn't needed (any more). It may be the same link as the one in use. */
        void discard(Link.Route route);
    }

    private final Ways ways;
    private final long headStart, limit;
    private volatile Link.Route current;
    private volatile int era; // counts the laptops

    Chooser(Ways ways, long headStartMs, long limitMs) {
        this.ways = ways;
        this.headStart = headStartMs;
        this.limit = limitMs;
    }

    /** The route in use; it may have stopped working since. */
    Link.Route current() { return current; }

    /**
     * Finds a route. {@code failed} is the one that has just stopped working, or null. Several parts of the app notice
     * a lost connection at the same time: the first one searches, the others get what it found.
     */
    synchronized Link.Route find(Link.Route failed) throws Link.Rejected {
        Link.Route old = current;
        if (old != null && old != failed) return old;
        Race race = new Race();
        Link.Route found = null;
        try {
            for (Callable<Link.Route> way : ways.near()) race.start(way);
            found = race.winner(headStart);
            if (found == null) {
                race.start(ways::far);
                race.start(ways::bluetooth);
                found = race.winner(limit);
            }
        } finally {
            use(found);
            race.end();
        }
        return found;
    }

    /** Moves to a faster way when there is one now. Doesn't hold up {@link #find}. */
    Link.Route improve() throws Link.Rejected {
        Link.Route old = current;
        if (old == null || old.kind == Link.Route.NEAR) return old;
        Race race = new Race();
        try {
            for (Callable<Link.Route> way : ways.near()) race.start(way);
            Link.Route found = race.winner(limit);
            if (found == null && old.kind == Link.Route.BLUETOOTH) {
                race.start(ways::far);
                found = race.winner(limit);
            }
            if (found != null) offer(found, race.from);
        } finally {
            race.end();
        }
        return current;
    }

    /** Another laptop from now on. What was found for the old one is of no use. */
    synchronized void forget() {
        era++;
        use(null);
    }

    private synchronized void use(Link.Route found) {
        Link.Route old = current;
        current = found;
        if (same(old, found)) return;
        ways.changed(old, found);
        if (old != null) ways.discard(old);
    }

    private static boolean same(Link.Route a, Link.Route b) {
        return a == b || a != null && b != null && a.kind == b.kind && a.address.equals(b.address);
    }

    /** A route found while nobody waits for it (any more): used if it is better than what there is. */
    private synchronized void offer(Link.Route route, int from) {
        if (from != era) ways.discard(route);
        else if (current == null || route.kind < current.kind) use(route);
        else if (!same(route, current)) ways.discard(route);
    }

    /** Several attempts at once; the first success wins. */
    private final class Race {
        private final LinkedBlockingQueue<Object> results = new LinkedBlockingQueue<>();
        private final int from = era;
        private int running;
        private boolean over;

        void start(Callable<Link.Route> way) {
            running++;
            Tunnel.thread(() -> {
                Object result = "nothing";
                try {
                    Link.Route r = way.call();
                    if (r != null) result = r;
                } catch (Link.Rejected e) {
                    result = e;
                } catch (Exception e) {
                    // this way leads nowhere
                }
                boolean late;
                synchronized (results) {
                    late = over;
                    if (!late) results.add(result);
                }
                if (late && result instanceof Link.Route) offer((Link.Route) result, from);
            });
        }

        /** Null when every attempt so far has failed, or the time is up. */
        Link.Route winner(long ms) throws Link.Rejected {
            long end = System.nanoTime() + ms * 1_000_000;
            while (running > 0) {
                Object result;
                try {
                    result = results.poll(end - System.nanoTime(), TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                if (result == null) return null;
                running--;
                if (result instanceof Link.Rejected) throw (Link.Rejected) result;
                if (result instanceof Link.Route) return (Link.Route) result;
            }
            return null;
        }

        void end() {
            synchronized (results) { over = true; }
            for (Object left; (left = results.poll()) != null; ) {
                if (left instanceof Link.Route) offer((Link.Route) left, from);
            }
        }
    }
}
