package com.riasatbb.livecricketscore;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.OutputStream;

/**
 * Native MediaStore downloader for CricCast (Viewer v1.4).
 *
 * Why this exists: the @capacitor/filesystem plugin cannot write into the
 * shared Downloads collection at all on the owner's phone (LG V60,
 * Android 11/12) — mkdir, recursive writeFile and even a test write
 * directly into the Downloads root all fail with OS-PLUG-FILE-0011
 * "Missing parent directory", while stat shows the root is reachable
 * and the Files permission is granted. The plugin's File-based
 * mkdir/writeFile path is blocked by scoped storage for this device.
 *
 * This plugin instead writes through MediaStore, the Android-sanctioned
 * way for an app to place its own file in shared storage: a
 * ContentResolver insert into MediaStore.Downloads with RELATIVE_PATH
 * "Download/CricCast/" makes the system create the subfolder implicitly.
 * No extra permission is needed on Android 10+ for the app's own files
 * (no MANAGE_EXTERNAL_STORAGE, no WRITE_EXTERNAL_STORAGE prompt).
 *
 * Exposed to the web page as window.Capacitor.Plugins.CricCastDownloader.
 * Real downloads still target Download/CricCast only — the RELATIVE_PATH
 * below is the only destination this plugin can write to.
 */
@CapacitorPlugin(name = "CricCastDownloader")
public class CricCastDownloaderPlugin extends Plugin {

    private static final String RELATIVE_PATH =
        Environment.DIRECTORY_DOWNLOADS + "/CricCast";

    @PluginMethod
    public void saveFile(PluginCall call) {
        String fileName = call.getString("fileName");
        String base64 = call.getString("base64");
        String mimeType = call.getString("mimeType", "application/octet-stream");
        if (mimeType == null || mimeType.isEmpty()) {
            mimeType = "application/octet-stream";
        }

        if (fileName == null || fileName.trim().isEmpty()) {
            call.reject("fileName is required", "INVALID_INPUT");
            return;
        }
        // Basename only: no directory parts, no parent traversal.
        fileName = fileName.replace('\\', '/');
        int slash = fileName.lastIndexOf('/');
        if (slash >= 0) {
            fileName = fileName.substring(slash + 1);
        }
        fileName = fileName.trim();
        if (fileName.isEmpty() || fileName.equals(".") || fileName.equals("..")) {
            call.reject("invalid fileName", "INVALID_INPUT");
            return;
        }

        if (base64 == null || base64.isEmpty()) {
            call.reject("base64 is required", "INVALID_INPUT");
            return;
        }
        // Tolerate a data-URL prefix if the caller passes one.
        int comma = base64.indexOf(',');
        if (base64.startsWith("data:") && comma >= 0) {
            base64 = base64.substring(comma + 1);
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            call.reject(
                "MediaStore download requires Android 10 or newer",
                "UNSUPPORTED_ANDROID"
            );
            return;
        }

        byte[] bytes;
        try {
            bytes = Base64.decode(base64, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            call.reject("base64 could not be decoded", "INVALID_BASE64");
            return;
        }

        ContentResolver resolver = getContext().getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
        values.put(MediaStore.Downloads.MIME_TYPE, mimeType);
        values.put(MediaStore.Downloads.RELATIVE_PATH, RELATIVE_PATH);
        values.put(MediaStore.Downloads.IS_PENDING, 1);

        Uri uri = resolver.insert(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
        );
        if (uri == null) {
            call.reject("MediaStore insert returned no Uri", "SAVE_FAILED");
            return;
        }

        try {
            try (OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) {
                    throw new IllegalStateException("Could not open output stream");
                }
                out.write(bytes);
            }
            values.clear();
            values.put(MediaStore.Downloads.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
        } catch (Exception e) {
            // Best effort: remove the half-written entry so no orphan
            // zero-byte file is left behind in the user's Downloads.
            try {
                resolver.delete(uri, null, null);
            } catch (Exception ignored) {
            }
            call.reject("Save failed: " + e.getMessage(), "SAVE_FAILED");
            return;
        }

        // MediaStore may suffix the name when a file with the same name
        // already exists (e.g. "name (1).pdf") — report the actual name.
        String actualName = fileName;
        try (Cursor c = resolver.query(
            uri,
            new String[] { MediaStore.Downloads.DISPLAY_NAME },
            null, null, null
        )) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(MediaStore.Downloads.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && !n.isEmpty()) {
                        actualName = n;
                    }
                }
            }
        } catch (Exception ignored) {
        }

        JSObject ret = new JSObject();
        ret.put("uri", uri.toString());
        ret.put("fileName", actualName);
        ret.put("folder", "Download/CricCast");
        ret.put("path", "Download/CricCast/" + actualName);
        call.resolve(ret);
    }
}
