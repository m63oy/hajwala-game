package com.hajwala.game;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

public class MainActivity extends Activity {
    private WebView web;
    private GameServer server;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock cpuLock;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        web = new WebView(this);
        web.setBackgroundColor(0xFF120A1C);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowUniversalAccessFromFileURLs(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new Bridge(), "Android");
        setContentView(web);
        hideBars();
        web.loadUrl("file:///android_asset/index.html");
    }

    private void hideBars() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideBars();
    }

    /** Keeps the Wi-Fi radio awake and fast while playing (Android otherwise puts it in power-save = lag spikes). */
    private void acquireWifi() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return;
            if (wifiLock == null) {
                int mode = Build.VERSION.SDK_INT >= 29 ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                wifiLock = wm.createWifiLock(mode, "hajwala:wifi");
                wifiLock.setReferenceCounted(false);
            }
            if (!wifiLock.isHeld()) wifiLock.acquire();
        } catch (Exception e) { }
    }

    private void releaseWifi() {
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception e) { }
    }

    private void acquireCpu() {
        try {
            if (cpuLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                cpuLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hajwala:cpu");
                cpuLock.setReferenceCounted(false);
            }
            if (!cpuLock.isHeld()) cpuLock.acquire();
        } catch (Exception e) { }
    }

    private void releaseCpu() {
        try { if (cpuLock != null && cpuLock.isHeld()) cpuLock.release(); } catch (Exception e) { }
    }

    @Override
    protected void onResume() {
        super.onResume();
        web.onResume();
        web.resumeTimers();
        acquireWifi();
        web.evaluateJavascript("window.hjAudio&&window.hjAudio(true)", null);
    }

    @Override
    protected void onPause() {
        web.evaluateJavascript("window.hjAudio&&window.hjAudio(false)", null);
        web.evaluateJavascript("Store&&Store.flush()", null);
        web.onPause();
        web.pauseTimers();
        releaseWifi();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (server != null) { server.stop(); server = null; }
        releaseCpu();
        releaseWifi();
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.hjBack&&window.hjBack()", null);
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("hajwala", Context.MODE_PRIVATE);
    }

    public class Bridge {
        @JavascriptInterface
        public void startServer() {
            if (server == null) server = new GameServer();
            server.start();
            acquireCpu();
        }

        @JavascriptInterface
        public void stopServer() {
            if (server != null) { server.stop(); server = null; }
            releaseCpu();
        }

        @JavascriptInterface
        public String serverIps() {
            StringBuilder sb = new StringBuilder();
            try {
                Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
                while (en.hasMoreElements()) {
                    NetworkInterface ni = en.nextElement();
                    if (!ni.isUp()) continue;
                    Enumeration<InetAddress> ad = ni.getInetAddresses();
                    while (ad.hasMoreElements()) {
                        InetAddress a = ad.nextElement();
                        if (a.isLoopbackAddress() || !(a instanceof Inet4Address)) continue;
                        if (sb.length() > 0) sb.append(" / ");
                        sb.append(a.getHostAddress());
                    }
                }
            } catch (Exception e) { }
            return sb.toString();
        }

        @JavascriptInterface
        public String gateway() {
            try {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                DhcpInfo di = wm.getDhcpInfo();
                int g = di.gateway;
                return (g & 0xff) + "." + ((g >> 8) & 0xff) + "." + ((g >> 16) & 0xff) + "." + ((g >> 24) & 0xff);
            } catch (Exception e) {
                return "";
            }
        }

        @JavascriptInterface
        public void exit() {
            runOnUiThread(new Runnable() { public void run() { finish(); } });
        }

        @JavascriptInterface
        public void saveData(String s) {
            prefs().edit().putString("profile", s).apply();
        }

        @JavascriptInterface
        public String loadData() {
            return prefs().getString("profile", "");
        }
    }
}
