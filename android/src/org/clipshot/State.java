package org.clipshot;

/** What the notification and the main screen say about the connection. Plain Java, so the wording can be tested. */
final class State {
    enum Kind { OFF, PAUSED, SEARCHING, CONNECTED, LOST, FORGOTTEN }

    final Kind kind;
    final int route;
    final String title, detail;
    final Advice advice;
    /** Connected, but nothing goes across. */
    final boolean pausedThere;

    private State(Kind kind, int route, String title, String detail, Advice advice) {
        this(kind, route, title, detail, advice, false);
    }

    private State(Kind kind, int route, String title, String detail, Advice advice, boolean pausedThere) {
        this.kind = kind; this.route = route; this.title = title; this.detail = detail; this.advice = advice;
        this.pausedThere = pausedThere;
    }

    static State off() { return new State(Kind.OFF, -1, "ClipShot isn't running", "Open the app to start it.", null); }
    static State paused() { return new State(Kind.PAUSED, -1, "Paused", "Nothing is sent or received.", null); }

    static State searching() {
        return new State(Kind.SEARCHING, -1, "Looking for your laptop", "On Wi-Fi first, then over Bluetooth.", null);
    }

    static State connected(String laptop, Link.Route r, boolean pausedThere) {
        if (pausedThere) {
            return new State(Kind.CONNECTED, r.kind, "Paused on the laptop",
                    "What you send waits until you resume it there.", null, true);
        }
        String how = r.kind == Link.Route.FAR ? "over the internet" : "over " + r.name;
        return new State(Kind.CONNECTED, r.kind, "Connected", laptop + ", " + how
                + (r.kind == Link.Route.BLUETOOTH ? ". Large files take a while." : ""), null);
    }

    static State lost(Advice advice) {
        return new State(Kind.LOST, -1, "Can't reach your laptop", advice.detail, advice);
    }

    static State forgotten() {
        return new State(Kind.FORGOTTEN, -1, "No longer paired",
                "Your laptop has forgotten this phone. Pair again with a new code.", null);
    }

    /** "2 screenshots and 1 file are waiting", or null. */
    static String waiting(int shots, int files) {
        if (shots + files <= 0) return null;
        String s = shots <= 0 ? "" : shots + (shots == 1 ? " screenshot" : " screenshots");
        String f = files <= 0 ? "" : files + (files == 1 ? " file" : " files");
        return s + (s.isEmpty() || f.isEmpty() ? "" : " and ") + f + (shots + files == 1 ? " is waiting" : " are waiting");
    }
}
