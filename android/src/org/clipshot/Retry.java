package org.clipshot;

/**
 * How long to wait before looking for the laptop again: soon at first, then less and less often, because each search
 * costs battery and can disturb Bluetooth headphones. Something that may really help (another network, Bluetooth switched
 * on, the app opened, a new screenshot) starts it from the beginning.
 */
final class Retry {
    private static final int SOON = 8, SLOW = 12;
    private int tries;

    /** {@code waiting}: there is something to deliver, so keep trying quickly for longer. */
    synchronized long next(boolean waiting) {
        long ms = 1000L << Math.min(tries, 9);
        long most = tries < (waiting ? 20 : SOON) ? 15_000 : tries < 40 ? 60_000 : 300_000;
        tries++;
        return Math.min(ms, most);
    }

    /** Tried for several minutes in vain: with the screen off, wait for something to change instead. */
    synchronized boolean tired() { return tries > 20; }

    synchronized void reset() { tries = 0; }

    /**
     * The screen went on. People do that a hundred times a day, mostly far from the laptop: when it has been away for long,
     * that is worth one search, but not a whole series of them.
     */
    synchronized void nudge() { tries = tries <= SOON ? 0 : Math.min(tries, SLOW); }
}
