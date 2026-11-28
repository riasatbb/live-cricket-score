package com.riasatbb.livecricketscore;

import android.graphics.Color;
import android.os.Bundle;
import androidx.core.view.WindowCompat;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // Native MediaStore downloader (Viewer v1.4): registered before the
        // bridge is created so the web page sees
        // window.Capacitor.Plugins.CricCastDownloader.
        registerPlugin(CricCastDownloaderPlugin.class);
        // Native in-app updater (Viewer v1.5): downloads the APK inside
        // the app and opens the system installer, so the web page sees
        // window.Capacitor.Plugins.CricCastUpdater.
        registerPlugin(CricCastUpdaterPlugin.class);
        super.onCreate(savedInstanceState);
        // StatusBar overlay OFF: opt the window out of edge-to-edge (Android 15
        // enforces edge-to-edge for targetSdk 35) so the WebView is laid out
        // below the status bar and no web content can slide under it.
        WindowCompat.setDecorFitsSystemWindows(getWindow(), true);
        // Opaque black status bar to match the app's dark UI.
        getWindow().setStatusBarColor(Color.BLACK);
    }
}
