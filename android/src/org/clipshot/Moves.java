package org.clipshot;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What is on its way in either direction, or waits for its turn. Plain Java, so that it can be tested without a phone. */
final class Moves {
    static final class Move {
        final String id, name;
        final boolean out;
        /** {@code done} is -1 as long as nothing moves. */
        final long done, total;
        Move(String id, String name, boolean out, long done, long total) {
            this.id = id; this.name = name; this.out = out; this.done = done; this.total = total;
        }
        /** -1: waits. */
        int percent() { return done < 0 ? -1 : total <= 0 ? 100 : (int) Math.min(100, done * 100 / total); }
    }

    private final Map<String, Move> all = new LinkedHashMap<>();
    private final Runnable changed;

    Moves(Runnable changed) { this.changed = changed; }

    synchronized List<Move> list() { return new ArrayList<>(all.values()); }

    /** Puts it on the list, or gives it another name. */
    void add(String id, String name, boolean out) {
        synchronized (this) {
            Move old = all.get(id);
            if (old != null && old.name.equals(name)) return;
            all.put(id, new Move(id, name, out, old == null ? -1 : old.done, old == null ? 0 : old.total));
        }
        changed.run();
    }

    /** Ignored for what isn't on the list (any more): it was cancelled a moment ago. {@code done} -1: it waits again. */
    void at(String id, long done, long total) {
        synchronized (this) {
            Move old = all.get(id);
            if (old == null || old.done == done && old.total == total) return;
            all.put(id, new Move(id, old.name, old.out, done, total));
        }
        changed.run();
    }

    void end(String id) {
        synchronized (this) {
            if (all.remove(id) == null) return;
        }
        changed.run();
    }

    void clear() {
        synchronized (this) { all.clear(); }
        changed.run();
    }
}
