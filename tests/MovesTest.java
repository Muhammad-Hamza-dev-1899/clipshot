package org.clipshot;

import java.util.List;

/** The list of what is on its way, as the phone's main screen shows it. */
public final class MovesTest {
    static int failed, told;

    static void check(String what, boolean ok) {
        if (!ok) { failed++; System.out.println("FAIL " + what); }
    }

    static String all(Moves m) {
        StringBuilder s = new StringBuilder();
        for (Moves.Move x : m.list()) s.append(x.id).append(x.out ? ">" : "<").append(x.name).append(' ').append(x.percent()).append("; ");
        return s.toString();
    }

    public static void main(String[] a) throws Exception {
        Moves m = new Moves(() -> told++);
        m.add("1", "File", true);
        m.add("2", "b.pdf", false);
        check("both wait, in order", all(m).equals("1>File -1; 2<b.pdf -1; "));
        m.at("2", 50, 200);
        m.add("2", "b.pdf", false);
        m.add("1", "a.jpg", true);
        check("a name comes later, progress stays " + all(m), all(m).equals("1>a.jpg -1; 2<b.pdf 25; "));
        int before = told;
        m.at("2", 50, 200);
        m.add("1", "a.jpg", true);
        m.end("nobody");
        check("nothing new, nobody told", told == before);
        m.at("2", -1, 200);
        check("interrupted: waits again", m.list().get(1).percent() == -1);
        m.end("2");
        m.at("2", 100, 200);
        check("what was cancelled doesn't come back", all(m).equals("1>a.jpg -1; "));
        m.at("1", 0, 0);
        check("an empty file is through at once", m.list().get(0).percent() == 100);
        m.at("1", 5_000_000_000L, 6_000_000_000L);
        check("large files", m.list().get(0).percent() == 83);
        List<Moves.Move> copy = m.list();
        m.clear();
        check("cleared, and a list in use isn't touched", m.list().isEmpty() && copy.size() == 1);

        Thread[] many = new Thread[8];
        for (int t = 0; t < many.length; t++) {
            String id = "t" + t;
            (many[t] = new Thread(() -> {
                for (int i = 0; i < 2000; i++) { m.add(id, "n", true); m.at(id, i, 2000); m.list(); m.end(id); }
            })).start();
        }
        for (Thread t : many) t.join();
        check("many at the same time", m.list().isEmpty());
        System.out.println(failed == 0 ? "PASS list of what is on its way" : failed + " FAILED");
        System.exit(failed == 0 ? 0 : 1);
    }
}
