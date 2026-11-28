package com.riasatbb.livecricketscore;

import android.app.Activity;
import android.app.DownloadManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import androidx.core.content.FileProvider;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import java.io.File;

/**
 * Native in-app updater for CricCast (Viewer v1.5).
 *
 * Why this exists: the update popup the web page shows to users on old
 * app versions (v1.3 and earlier) could only hand the APK link to the
 * external browser — the installed app had no way to fetch the APK
 * itself and open the system installer. This plugin does the
 * Sportzfy-style flow the owner asked for: download the APK inside
 * the app, then open the system installer ("Update this app?").
 *
 * How it works:
 *  - updateApp({ apkUrl }) enqueues the URL with Android DownloadManager,
 *    writing into the app's own external files directory
 *    (getExternalFilesDir(DIRECTORY_DOWNLOADS)) — no storage permission
 *    is needed for the app's own directory, and the system download
 *    notification keeps the user informed.
 *  - A background thread polls the download (every 500 ms) and emits
 *    "downloadProgress" events (downloadedBytes / totalBytes / percent)
 *    so the web page can show real progress instead of a spinner.
 *  - When the download succeeds, the plugin fires an ACTION_VIEW
 *    install Intent for the APK through FileProvider
 *    (authority "<applicationId>.fileprovider", see res/xml/file_paths.xml)
 *    with FLAG_GRANT_READ_URI_PERMISSION, and resolves the promise.
 *    The promise resolving means the installer opened — whether the
 *    user then taps Update or Cancel, and whether the install itself
 *    succeeds, is not observable from here (the app can be replaced
 *    mid-install).
 *  - The first time this runs, Android itself shows "Permission
 *    required" and offers Settings -> "Install unknown apps" for this
 *    app; that is the system flow (REQUEST_INSTALL_PACKAGES is declared
 *    in the manifest so the toggle exists). No custom permission screen
 *    is built here.
 *
 * Exposed to the web page as window.Capacitor.Plugins.CricCastUpdater.
 * The APK URL is a parameter on purpose: the same method updates to any
 * future version, not just v1.5.
 */
@CapacitorPlugin(name = "CricCastUpdater")
public class CricCastUpdaterPlugin extends Plugin {

    private static final long POLL_INTERVAL_MS = 500;
    private static final long DOWNLOAD_TIMEOUT_MS = 15 * 60 * 1000; // 15 minutes

    private volatile boolean downloadRunning = false;

    @PluginMethod
    public void updateApp(PluginCall call) {
        String apkUrl = call.getString("apkUrl");
        if (apkUrl == null || apkUrl.trim().isEmpty()) {
            call.reject("apkUrl is required", "INVALID_URL");
            return;
        }
        apkUrl = apkUrl.trim();
        if (!apkUrl.startsWith("http://") && !apkUrl.startsWith("https://")) {
            call.reject("apkUrl must be an http(s) URL", "INVALID_URL");
            return;
        }

        synchronized (this) {
            if (downloadRunning) {
                call.reject("an update download is already running", "DOWNLOAD_IN_PROGRESS");
                return;
            }
            downloadRunning = true;
        }

        final String url = apkUrl;
        final PluginCall pendingCall = call;
        new Thread(() -> runUpdate(pendingCall, url)).start();
    }

    private void runUpdate(PluginCall call, String apkUrl) {
        Context context = getContext();
        DownloadManager dm =
            (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
        if (dm == null) {
            finishWithError(call, "DownloadManager is not available", "DOWNLOAD_FAILED");
            return;
        }

        String fileName = fileNameFromUrl(apkUrl);
        File destDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (destDir == null) {
            finishWithError(call, "app download directory is not available", "DOWNLOAD_FAILED");
            return;
        }
        if (!destDir.exists() && !destDir.mkdirs()) {
            finishWithError(call, "app download directory could not be created", "DOWNLOAD_FAILED");
            return;
        }
        File destFile = new File(destDir, fileName);
        // Drop a stale APK of the same name so the download never trips
        // over a file left behind by an earlier attempt.
        if (destFile.exists()) {
            destFile.delete();
        }

        DownloadManager.Request request;
        try {
            request = new DownloadManager.Request(Uri.parse(apkUrl));
        } catch (Exception e) {
            finishWithError(call, "invalid apkUrl: " + e.getMessage(), "INVALID_URL");
            return;
        }
        request.setTitle("CricCast update");
        request.setDescription("Downloading the latest CricCast app");
        request.setMimeType("application/vnd.android.package-archive");
        request.setNotificationVisibility(
            DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
        );
        request.setDestinationInExternalFilesDir(
            context, Environment.DIRECTORY_DOWNLOADS, fileName
        );

        final long downloadId;
        try {
            downloadId = dm.enqueue(request);
        } catch (Exception e) {
            finishWithError(call, "download could not start: " + e.getMessage(), "DOWNLOAD_FAILED");
            return;
        }

        emitProgress(downloadId, 0, -1);

        long startedAt = System.currentTimeMillis();
        try {
            while (true) {
                DownloadManager.Query query = new DownloadManager.Query();
                query.setFilterById(downloadId);
                Cursor cursor = null;
                try {
                    cursor = dm.query(query);
                    if (cursor == null || !cursor.moveToFirst()) {
                        dm.remove(downloadId);
                        finishWithError(call, "download disappeared", "DOWNLOAD_FAILED");
                        return;
                    }
                    int status = cursor.getInt(
                        cursor.getColumnIndex(DownloadManager.COLUMN_STATUS)
                    );
                    long downloaded = cursor.getLong(cursor.getColumnIndex(
                        DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR
                    ));
                    long total = cursor.getLong(cursor.getColumnIndex(
                        DownloadManager.COLUMN_TOTAL_SIZE_BYTES
                    ));
                    if (status == DownloadManager.STATUS_SUCCESSFUL) {
                        emitProgress(downloadId, downloaded, total);
                        openInstaller(call, destFile, fileName, downloadId);
                        return;
                    }
                    if (status == DownloadManager.STATUS_FAILED) {
                        int reason = cursor.getInt(cursor.getColumnIndex(
                            DownloadManager.COLUMN_REASON
                        ));
                        dm.remove(downloadId);
                        finishWithError(
                            call,
                            "download failed (reason " + reason + ")",
                            "DOWNLOAD_FAILED"
                        );
                        return;
                    }
                    // STATUS_PENDING / STATUS_RUNNING / STATUS_PAUSED:
                    // keep waiting, but report progress.
                    emitProgress(downloadId, downloaded, total);
                } finally {
                    if (cursor != null) {
                        cursor.close();
                    }
                }
                if (System.currentTimeMillis() - startedAt > DOWNLOAD_TIMEOUT_MS) {
                    dm.remove(downloadId);
                    finishWithError(call, "download timed out", "DOWNLOAD_TIMEOUT");
                    return;
                }
                try {
                    Thread.sleep(POLL_INTERVAL_MS);
                } catch (InterruptedException e) {
                    dm.remove(downloadId);
                    finishWithError(call, "download was interrupted", "DOWNLOAD_FAILED");
                    return;
                }
            }
        } finally {
            // Every outcome (resolve in openInstaller, reject on any
            // failure path) returns through here, so a single reset
            // covers all of them and a later update can run.
            synchronized (this) {
                downloadRunning = false;
            }
        }
    }

    private void openInstaller(PluginCall call, File apkFile, String fileName, long downloadId) {
        Context context = getContext();
        if (!apkFile.exists() || apkFile.length() <= 0) {
            call.reject("downloaded file is missing", "DOWNLOAD_FAILED");
            return;
        }
        Uri apkUri;
        try {
            apkUri = FileProvider.getUriForFile(
                context, context.getPackageName() + ".fileprovider", apkFile
            );
        } catch (Exception e) {
            call.reject("could not share the downloaded file: " + e.getMessage(), "INSTALL_FAILED");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
        intent.addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION
        );
        try {
            Activity activity = getActivity();
            if (activity != null) {
                activity.startActivity(intent);
            } else {
                context.startActivity(intent);
            }
        } catch (Exception e) {
            call.reject("installer could not open: " + e.getMessage(), "INSTALL_FAILED");
            return;
        }
        JSObject ret = new JSObject();
        ret.put("fileName", fileName);
        ret.put("uri", apkUri.toString());
        ret.put("downloadId", downloadId);
        call.resolve(ret);
    }

    private void emitProgress(long downloadId, long downloadedBytes, long totalBytes) {
        JSObject data = new JSObject();
        data.put("downloadId", downloadId);
        data.put("downloadedBytes", downloadedBytes);
        data.put("totalBytes", totalBytes);
        if (totalBytes > 0) {
            data.put("percent", (int) ((downloadedBytes * 100) / totalBytes));
        } else {
            data.put("percent", -1);
        }
        notifyListeners("downloadProgress", data);
    }

    private void finishWithError(PluginCall call, String message, String code) {
        call.reject(message, code);
    }

    /** Basename of the URL path, sanitised; falls back to CricCast.apk. */
    private String fileNameFromUrl(String apkUrl) {
        String path = apkUrl;
        int hash = path.indexOf('#');
        if (hash >= 0) {
            path = path.substring(0, hash);
        }
        int query = path.indexOf('?');
        if (query >= 0) {
            path = path.substring(0, query);
        }
        int slash = path.lastIndexOf('/');
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        name = name.trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            return "CricCast.apk";
        }
        if (!name.toLowerCase().endsWith(".apk")) {
            name = name + ".apk";
        }
        return name;
    }
}
