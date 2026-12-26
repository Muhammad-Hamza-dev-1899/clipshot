package org.clipshot;

import java.io.File;
import java.nio.file.*;
import java.util.*;

public final class TempFilesTest {
    static void expect(File d, String... names) {
        String[] have = d.list(); Arrays.sort(have);
        if (!Arrays.equals(have, names)) { System.out.println("FAIL " + Arrays.toString(have)); System.exit(1); }
    }
    static void fail(String what) { System.out.println("FAIL " + what); System.exit(1); }
    static void announced(String want, String... types) {
        String have = String.join(" ", TempFiles.announced(Arrays.asList(types)));
        if (!have.equals(want)) fail(have + " instead of " + want);
    }
    public static void main(String[] a) throws Exception {
        File d = Files.createTempDirectory(Paths.get(a[0]), "t").toFile();
        for (String n : new String[] {"1", "2", "3"}) Files.write(new File(d, n).toPath(), new byte[1]);
        long now = System.currentTimeMillis(), hour = 3_600_000;
        TempFiles.prune(d, null, now - hour); expect(d, "1", "2", "3");       // fresh files stay
        TempFiles.prune(d, "3", Long.MAX_VALUE); expect(d, "3");              // new one replaces the rest
        new File(d, "3").setLastModified(now - hour - 1000);
        TempFiles.prune(d, null, now - hour); expect(d);                      // gone after an hour
        TempFiles.prune(new File(d, "missing"), null, now);                   // no folder yet
        File own = new File("/data/own");
        for (String good : new String[] {"a.pdf", "My homework (1) \u00fc.pdf", "a..b", "x.part"})
            if (!new File(own, good).equals(TempFiles.inside(own, good))) fail(good);
        for (String bad : new String[] {"", ".", "..", ".17.part", "../a", "a/../../b", "a/b", "../own/a"})
            if (TempFiles.inside(own, bad) != null) fail(bad);
        announced("application/pdf", "application/pdf");
        announced("text/plain", "text/plain");                                // one text file can be pasted as text
        announced("application/octet-stream", (String) null);
        announced("image/png application/octet-stream", "image/png", "text/plain", null, "text/html");
        announced("image/png", "image/png", "image/png");
        System.out.println("PASS temp files");
    }
}
