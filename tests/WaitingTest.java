package org.clipshot;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Files that wait for the laptop: complete or not at all, whatever happens in between. */
public final class WaitingTest {
    static void check(String what, boolean ok) { if (!ok) { System.out.println("FAIL waiting: " + what); System.exit(1); } }
    static InputStream bytes(int n) { return new ByteArrayInputStream(new byte[n]); }

    public static void main(String[] a) throws Exception {
        File d = new File(Files.createTempDirectory(Paths.get(a[0]), "w").toFile(), "waiting");
        Waiting w = new Waiting(d);
        check("nothing at first", w.all().isEmpty());
        w.clear(); // no folder yet: must not matter
        w.keep("b", "später – ü=1\n.pdf", "file", 2000, 5, bytes(5));
        w.keep("a", "first.jpg", "shot", 1000, 3, bytes(3));

        List<Waiting.Item> all = new Waiting(d).all(); // as after a restart
        check("both, oldest first", all.size() == 2 && all.get(0).id.equals("a") && all.get(1).id.equals("b"));
        check("name and kind", all.get(1).name.equals("später – ü=1\n.pdf") && all.get(0).kind.equals("shot") && all.get(0).born == 1000);
        check("content", all.get(1).file.length() == 5);

        boolean failed = false;
        try {
            w.keep("c", "c", "file", 1, 9, new InputStream() {
                int n;
                @Override public int read() throws IOException { if (n++ > 70_000) throw new IOException("gone"); return 1; }
            });
        } catch (IOException e) { failed = true; }
        check("a file that breaks off isn't kept", failed && w.all().size() == 2 && d.list().length == 4);
        failed = false;
        try { w.keep("d", "d", "file", 1, Long.MAX_VALUE / 4, bytes(1)); } catch (IOException e) { failed = true; }
        check("nor one there is no room for", failed && d.list().length == 4);

        // Switched off in the middle of keeping, or of removing
        Files.write(new File(d, "x.part").toPath(), new byte[9]);
        Files.write(new File(d, "y.data").toPath(), new byte[9]);
        Files.write(new File(d, "z.info").toPath(), "name=z\nborn=5\n".getBytes());
        check("half done things are cleaned up", new Waiting(d).all().size() == 2 && d.list().length == 4);

        w.drop("a");
        check("one less", w.all().size() == 1 && d.list().length == 2);
        w.clear();
        check("all gone", w.all().isEmpty() && d.list().length == 0);
        System.out.println("PASS waiting files");
    }
}
