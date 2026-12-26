package org.clipshot;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;

/** Lets the app you paste into read what came from the laptop: a screenshot, or before Android 10 a file. */
public final class ImageProvider extends ContentProvider {
    /** How long a laptop screenshot can still be pasted before it is deleted from the phone. */
    static final long LIFETIME_MS = 60 * 60_000;

    // The cache is private to this app: never in the gallery, and Android may empty it too.
    private static File folder(Context c) { return new File(c.getCacheDir(), "laptop"); }

    static void clean(Context c) {
        TempFiles.prune(folder(c), null, System.currentTimeMillis() - LIFETIME_MS);
        TempFiles.prune(new File(c.getFilesDir(), "laptop"), null, Long.MAX_VALUE); // left by version 1.0
    }

    static Uri save(Context c, Link.Shot shot) throws IOException {
        File dir = folder(c);
        dir.mkdirs();
        String name = "laptop-" + shot.id + ".png";
        try (FileOutputStream out = new FileOutputStream(new File(dir, name))) {
            out.write(shot.png);
        }
        TempFiles.prune(dir, name, Long.MAX_VALUE); // only the one on the clipboard is needed
        return Uri.parse("content://org.clipshot.images/" + name);
    }

    static Uri address(File file) {
        return new Uri.Builder().scheme("content").authority("org.clipshot.images").appendPath("file")
                .appendPath(file.getName()).build();
    }

    private File file(Uri uri) throws FileNotFoundException {
        List<String> path = uri.getPathSegments();
        if (path.size() == 2 && path.get(0).equals("file")) {
            File file = TempFiles.inside(Inbox.ownFolder(getContext()), path.get(1));
            if (file == null) throw new FileNotFoundException();
            return file;
        }
        String name = uri.getLastPathSegment();
        if (name == null || !name.matches("laptop-\\d+\\.png")) throw new FileNotFoundException();
        return new File(folder(getContext()), name);
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return Inbox.type(String.valueOf(uri.getLastPathSegment())); }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException("read only");
        return ParcelFileDescriptor.open(file(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) {
        if (columns == null) columns = new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(columns);
        try {
            File f = file(uri);
            Object[] row = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) row[i] = f.getName();
                else if (OpenableColumns.SIZE.equals(columns[i])) row[i] = f.length();
                else if ("mime_type".equals(columns[i])) row[i] = getType(uri);
            }
            cursor.addRow(row);
        } catch (FileNotFoundException ignored) {
            // empty result
        }
        return cursor;
    }

    @Override public Uri insert(Uri uri, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String w, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String w, String[] a) { throw new UnsupportedOperationException(); }
}
