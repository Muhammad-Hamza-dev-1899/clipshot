package org.clipshot;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.webkit.MimeTypeMap;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Stores files from the laptop in Download/ClipShot, where every file app finds them. */
final class Inbox {
    /** How much must stay free on the phone. */
    private static final long SPARE = 20L * 1024 * 1024;

    static String type(String name) {
        int dot = name.lastIndexOf('.');
        String type = dot < 0 ? null : MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        return type == null ? "application/octet-stream" : type;
    }

    private static String numbered(String name, int n) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) + " (" + n + ")" + name.substring(dot) : name + " (" + n + ")";
    }

    /**
     * Android's list of files may still have one of this name that is long deleted. The new file would then be stored
     * but refused by the list, and fetched all over again. Looking at these names makes Android correct its list.
     */
    private static void refresh(Context c, String name) {
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ClipShot");
        String[] paths = new String[6];
        for (int n = 0; n < paths.length; n++) paths[n] = new File(dir, n == 0 ? name : numbered(name, n)).getPath();
        CountDownLatch left = new CountDownLatch(paths.length);
        MediaScannerConnection.scanFile(c, paths, null, (path, uri) -> left.countDown());
        try {
            left.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String name(Context c, Uri uri) {
        try (Cursor found = c.getContentResolver().query(uri, new String[] {OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (found != null && found.moveToFirst() && found.getString(0) != null) return found.getString(0);
        }
        return "File";
    }

    /** Where files are before Android 10. Without asking for one more permission, it only allows the app's own folder. */
    static File ownFolder(Context c) { return c.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS); }

    /** Forgets the half of a file that nobody waits for any more. */
    static void drop(Context c, Store store, String task) {
        if (Build.VERSION.SDK_INT < 29) {
            new File(ownFolder(c), "." + task + ".part").delete();
            return;
        }
        String known = store.partial(task);
        if (known == null) return;
        try {
            c.getContentResolver().delete(Uri.parse(known), null, null);
        } catch (RuntimeException e) {
            // deleted already
        }
        store.partial(task, null);
    }

    /** The same for all that the laptop wanted to send, except for what is still on its list. */
    static void dropOthers(Context c, Store store, Set<String> wanted) {
        for (String task : store.partials()) if (task.matches("\\d+") && !wanted.contains(task)) drop(c, store, task);
    }

    /** Said at once. Otherwise it would come until the phone is full, and then again from the start with the next connection. */
    private static void needRoom(Context c, Link.Task task, long have) throws Link.Refused {
        if (task.size - have > c.getFilesDir().getUsableSpace() - SPARE) {
            throw new Link.Refused("Not enough room on this phone for “" + task.name + "”");
        }
    }

    /** Fetches the file, continuing an earlier attempt. Returns its address for opening and pasting. */
    static Uri fetch(Context c, Store store, Link link, Link.Route route, Link.Task task, Link.Progress progress)
            throws IOException {
        if (Build.VERSION.SDK_INT < 29) {
            File dir = ownFolder(c);
            File part = new File(dir, "." + task.id + ".part");
            try (OutputStream out = new FileOutputStream(part, true)) {
                needRoom(c, task, part.length());
                link.download(route, task, part.length(), out, progress);
            } catch (Link.NotNow e) {
                throw e; // later it goes on from here
            } catch (Link.Refused | Link.Cancelled e) {
                part.delete();
                throw e;
            }
            File file = new File(dir, task.name);
            for (int n = 1; file.exists(); n++) file = new File(dir, numbered(task.name, n));
            if (!part.renameTo(file)) throw new IOException("could not store " + task.name);
            return ImageProvider.address(file);
        }
        ContentResolver files = c.getContentResolver();
        Uri uri = null;
        long have = 0;
        String known = store.partial(task.id);
        if (known != null) {
            try (ParcelFileDescriptor f = files.openFileDescriptor(Uri.parse(known), "r")) {
                have = f.getStatSize();
                uri = Uri.parse(known);
            } catch (IOException | RuntimeException e) {
                // deleted meanwhile: start again
            }
        }
        if (uri == null) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Downloads.DISPLAY_NAME, task.name);
            v.put(MediaStore.Downloads.MIME_TYPE, type(task.name));
            v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ClipShot");
            v.put(MediaStore.Downloads.IS_PENDING, 1);
            uri = files.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) throw new IOException("could not create " + task.name);
            store.partial(task.id, uri.toString());
        }
        try (OutputStream out = files.openOutputStream(uri, "wa")) {
            needRoom(c, task, have);
            link.download(route, task, have, out, progress);
        } catch (Link.NotNow e) {
            throw e; // later it goes on from here
        } catch (Link.Refused | Link.Cancelled e) {
            drop(c, store, task.id);
            throw e;
        }
        refresh(c, task.name);
        ContentValues v = new ContentValues();
        v.put(MediaStore.Downloads.IS_PENDING, 0);
        files.update(uri, v, null, null);
        store.partial(task.id, null);
        return uri;
    }
}
