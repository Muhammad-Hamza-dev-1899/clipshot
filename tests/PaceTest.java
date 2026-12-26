package org.clipshot;

/** The same cases as test_pace_... in test_parts.py: both ends must follow the same rules. */
public final class PaceTest {
    private static void check(boolean ok, String what) {
        if (ok) return;
        System.out.println("FAIL pace: " + what);
        System.exit(1);
    }

    private static void rate(Pace p, double kbps, String what) {
        check(Math.abs(p.kbps() - kbps) < 0.01, what + ", " + p.kbps() + " instead of " + kbps);
    }

    private static void room() throws InterruptedException {
        Pace p = new Pace(1000, 100, 8000, 1, 0.3);
        check(p.free(0), "nothing is under way");
        p.sent(1, 10_000, 1);
        check(p.free(1.1), "80 of the 300 kilobits that may be under way");
        p.sent(2, 50_000, 1.1);
        check(!p.free(1.2), "480 are too many");
        p.confirmed(1, 1.2);
        check(!p.free(1.3), "still 400");
        p.confirmed(2, 1.5);
        check(p.free(1.6), "all have arrived");
        p.sent(3, 100, 2);
        check(p.free(2.5), "a tiny one");
        check(!p.free(3), "even the tiny one gets no answer");
        p.confirmed(3, 3.1);
        check(p.free(3.2), "it did in the end");
        p.confirmed(3, 3.3); // twice, or never sent: nothing happens
        p.confirmed(99, 3.4);

        // waiting for room: until the time is up, or until the answer comes
        Pace q = new Pace(1000, 100, 8000, 1, 0.3);
        check(q.room(0), "room at once");
        q.sent(1, 100_000, System.nanoTime() / 1e9);
        check(!q.room(50), "no room within 50 ms");
        Thread answer = new Thread(() -> q.confirmed(1, System.nanoTime() / 1e9));
        long began = System.nanoTime();
        answer.start();
        check(q.room(5000) && System.nanoTime() - began < 2_000_000_000L, "the answer ends the waiting");
        answer.join();
    }

    private static void learning() {
        Pace p = new Pace(1000, 700, 2000, 1, 0.3);
        p.sent(1, 1000, 1);
        p.confirmed(1, 1.4);
        rate(p, 1000, "a small picture that took long");
        p.sent(2, 100_000, 2);
        p.confirmed(2, 3);
        rate(p, 1000, "800 a second is near enough");
        p.sent(3, 100_000, 4);
        p.confirmed(3, 8);
        rate(p, 700, "200 a second");
        for (int n = 4; n < 9; n++) {
            p.sent(n, 100_000, n * 10);
            p.confirmed(n, n * 10 + 0.1);
        }
        rate(p, 2000, "fast again");
        Pace q = new Pace(1000, 100, 8000, 1, 2);
        q.sent(1, 100_000, 1);
        q.sent(2, 100_000, 1);
        q.confirmed(1, 1.8);
        q.confirmed(2, 2.6);
        rate(q, 1000, "the second had to wait for the first");
    }

    /** A laptop that has answered before and then doesn't: gone, or slow. Before that it may be opening the window. */
    private static void overdue() {
        Pace p = new Pace(1000, 150, 8000, 1, 0.3);
        p.sent(1, 1000, 1);
        check(p.overdue(9) == 0, "no answer yet at all");
        p.confirmed(1, 9);
        check(p.overdue(9) == 0, "answered");
        p.sent(2, 1000, 10);
        check(p.overdue(13) == 3, "3 seconds late");
        p.confirmed(2, 13);
        check(p.overdue(13) == 0, "answered late");
    }

    private static int repeats(Pace.Still still, int... bytes) {
        int n = 0;
        while (still.more()) still.sent(bytes[Math.min(n++, bytes.length - 1)]);
        return n;
    }

    private static void still() {
        Pace.Still still = new Pace.Still();
        check(!still.more(), "nothing to repeat before the first picture");
        still.changed();
        check(repeats(still, 100) == 4, "at least 3 times after the picture itself");
        still.changed();
        check(repeats(still, 20_000, 9000, 5000, 4000, 3000, 2000, 1000) == 7, "until nothing is left to improve");
        still.changed();
        check(repeats(still, 9000) == 60, "an end, even when the encoder finds something each time");
        still.changed();
        still.sent(20_000);
        still.changed();
        check(repeats(still, 100) == 4, "a change starts it anew");
    }

    public static void main(String[] a) throws InterruptedException {
        room();
        learning();
        overdue();
        still();
        System.out.println("PASS pace");
    }
}
