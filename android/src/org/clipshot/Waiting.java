package org.clipshot;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Copies of files that couldn't be sent yet. Another app's permission to read what it shared ends with a restart of the
 * phone, so only a copy survives that. Plain Java, so that it can be tested without a phone.
 */
final class Waiting {
    /** How much must stay free on the phone. */
    static final long SPARE = 500L * 1024 * 1024;

    static final class Item {
        final String id, name, kind;
        final long born;
        final File file;
        Item(String id, String name, String kind, long born, File file) {
            this.id = id; this.name = name; this.kind = kind; this.born = born; this.file = file;
        }
    }

    private final File dir;

    Waiting(File dir) { this.dir = dir; }

    private File data(String id) { return new File(dir, id + ".data"); }
    private File info(String id) { return new File(dir, id + ".info"); }

    /** Copies what {@code in} gives, and closes it. What isn't there completely afterwards isn't there at all. */
    synchronized Item keep(String id, String name, String kind, long born, long size, InputStream in) throws IOException {
        File part = new File(dir, id + ".part");
        try (InputStream input = in) {
            dir.mkdirs();
            if (dir.getUsableSpace() - Math.max(0, size) < SPARE) throw new IOException("not enough room to keep " + name);
            try (FileOutputStream out = new FileOutputStream(part)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = input.read(buffer)) > 0; ) out.write(buffer, 0, n);
                out.getFD().sync();
            }
            if (!part.renameTo(data(id))) throw new IOException("could not keep " + name);
            Properties p = new Properties();
            p.setProperty("name", name);
            p.setProperty("kind", kind);
            p.setProperty("born", Long.toString(born));
            try (FileOutputStream out = new FileOutputStream(part)) {
                p.store(out, null);
                out.getFD().sync();
            }
            if (!part.renameTo(info(id))) throw new IOException("could not keep " + name); // counts from here on
        } catch (IOException | RuntimeException e) {
            part.delete();
            drop(id);
            throw e;
        }
        return new Item(id, name, kind, born, data(id));
    }

    /** Everything kept, oldest first. Removes what a restart left half done. */
    synchronized List<Item> all() {
        List<Item> found = new ArrayList<>();
        File[] files = dir.listFiles();
        if (files == null) return found;
        for (File f : files) {
            String name = f.getName(), id = name.substring(0, Math.max(0, name.lastIndexOf('.')));
            if (!name.endsWith(".info")) {
                if (!name.endsWith(".data") || !info(id).exists()) f.delete();
                continue;
            }
            Properties p = new Properties();
            try (FileInputStream in = new FileInputStream(f)) {
                p.load(in);
                if (!data(id).exists()) throw new IOException("the file itself is missing");
                found.add(new Item(id, p.getProperty("name", "file"), p.getProperty("kind", "file"),
                        Long.parseLong(p.getProperty("born", "0")), data(id)));
            } catch (IOException | RuntimeException e) {
                drop(id);
            }
        }
        found.sort((a, b) -> Long.compare(a.born, b.born));
        return found;
    }

    synchronized void drop(String id) {
        info(id).delete(); // first, or a restart in between would leave an entry without a file
        data(id).delete();
    }

    synchronized void clear() {
        File[] files = dir.listFiles();
        if (files != null) for (File f : files) if (f.getName().endsWith(".info")) f.delete();
        if (files != null) for (File f : files) f.delete();
    }
}
