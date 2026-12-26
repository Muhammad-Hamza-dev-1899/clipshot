package org.clipshot;

import java.io.File;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** What there is to decide about files, without anything from Android, so that it can be tested on its own. */
final class TempFiles {
    /** The file of that name in {@code dir}. Null for anything outside of it, and for files still being received. */
    static File inside(File dir, String name) {
        File file = new File(dir, name);
        return name.isEmpty() || file.getName().startsWith(".") || !dir.equals(file.getParentFile()) ? null : file;
    }

    /**
     * What to announce on the clipboard for files of these types (null: unknown). As soon as one of several files is
     * text, Chrome pastes the first of them as text, even a picture. So text is only announced when it is alone.
     */
    static String[] announced(List<String> types) {
        Set<String> all = new LinkedHashSet<>();
        for (String t : types) all.add(t == null || types.size() > 1 && t.startsWith("text/") ? "application/octet-stream" : t);
        return all.toArray(new String[0]);
    }

    /** Deletes the files in {@code dir} last changed before {@code before}, except the one named {@code keep}. */
    static void prune(File dir, String keep, long before) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (!f.getName().equals(keep) && f.lastModified() < before) f.delete();
        }
    }
}
