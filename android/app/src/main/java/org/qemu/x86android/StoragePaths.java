package org.qemu.x86android;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * QEMU opens disk images by path, so files chosen in the system file picker
 * (content:// URIs) are turned back into real paths. That needs "All files
 * access" on Android 11+. Without it, files can be copied into the app's
 * own storage instead.
 */
final class StoragePaths {

    private StoragePaths() {
    }

    static boolean hasAllFilesAccess(Context c) {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return c.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Intent for the "All files access" settings page (API 30+). */
    static Intent allFilesAccessIntent(Context c) {
        return new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:" + c.getPackageName()));
    }

    /** Where new disk images are created by default. */
    static File imageDir(Context c) {
        File d;
        if (hasAllFilesAccess(c)) {
            d = new File(Environment.getExternalStorageDirectory(), "QEMU");
        } else {
            d = c.getExternalFilesDir("images");
            if (d == null) {
                d = new File(c.getFilesDir(), "images");
            }
        }
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    /** Private app dir for files copied in from the picker. */
    static File importDir(Context c, String sub) {
        File d = c.getExternalFilesDir(sub);
        if (d == null) {
            d = new File(c.getFilesDir(), sub);
        }
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    /** Best-effort conversion of a picker URI to a filesystem path, or null. */
    static String resolve(Context c, Uri uri) {
        if (uri == null) {
            return null;
        }
        if ("file".equals(uri.getScheme())) {
            return uri.getPath();
        }
        try {
            if (!DocumentsContract.isDocumentUri(c, uri)) {
                return null;
            }
            String auth = uri.getAuthority();
            String id = DocumentsContract.getDocumentId(uri);
            if ("com.android.externalstorage.documents".equals(auth)) {
                String[] parts = id.split(":", 2);
                String rel = parts.length > 1 ? parts[1] : "";
                if ("primary".equalsIgnoreCase(parts[0])) {
                    return new File(Environment.getExternalStorageDirectory(), rel).getPath();
                }
                if ("home".equalsIgnoreCase(parts[0])) {
                    return new File(Environment.getExternalStorageDirectory(),
                            "Documents/" + rel).getPath();
                }
                // SD card / USB stick: /storage/XXXX-XXXX/...
                return "/storage/" + parts[0] + "/" + rel;
            }
            if ("com.android.providers.downloads.documents".equals(auth)) {
                if (id.startsWith("raw:")) {
                    return id.substring(4);
                }
                String name = displayName(c, uri);
                File f = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_DOWNLOADS), name);
                return f.exists() ? f.getPath() : null;
            }
        } catch (RuntimeException ignored) {
            // unknown provider
        }
        return null;
    }

    /** Path of a folder picked with ACTION_OPEN_DOCUMENT_TREE, or null. */
    static String resolveTree(Uri tree) {
        try {
            String id = DocumentsContract.getTreeDocumentId(tree);
            if (!"com.android.externalstorage.documents".equals(tree.getAuthority())) {
                return null;
            }
            String[] parts = id.split(":", 2);
            String rel = parts.length > 1 ? parts[1] : "";
            if ("primary".equalsIgnoreCase(parts[0])) {
                return new File(Environment.getExternalStorageDirectory(), rel).getPath();
            }
            return "/storage/" + parts[0] + (rel.isEmpty() ? "" : "/" + rel);
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String displayName(Context c, Uri uri) {
        try (Cursor cur = c.getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cur != null && cur.moveToFirst()) {
                String n = cur.getString(0);
                if (n != null) {
                    return n.replaceAll("[/\\\\:*?\"<>|]", "_");
                }
            }
        } catch (RuntimeException ignored) {
            // fall through
        }
        String p = uri.getLastPathSegment();
        return p != null ? p.replaceAll(".*[/:]", "") : "file";
    }

    /** Copies a picked file into {@code dir}. Blocks; run off the UI thread. */
    static File copyIn(Context c, Uri uri, File dir) throws IOException {
        File dest = new File(dir, displayName(c, uri));
        File tmp = new File(dest.getPath() + ".part");
        try (InputStream in = c.getContentResolver().openInputStream(uri);
             OutputStream out = new FileOutputStream(tmp)) {
            if (in == null) {
                throw new IOException("cannot open " + uri);
            }
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }
        //noinspection ResultOfMethodCallIgnored
        dest.delete();
        if (!tmp.renameTo(dest)) {
            throw new IOException("cannot create " + dest);
        }
        return dest;
    }
}
