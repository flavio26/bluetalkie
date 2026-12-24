package com.flavio26.bluetalkie;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** BlueTalkie: interfaz HTML (WebView) + puente JS "Native" hacia la radio Bluetooth. */
public class MainActivity extends Activity {
    private WebView web;
    private Radio radio;
    private Updater upd;
    private AudioManager am;
    private static final int REQ_PERMS = 11, REQ_BT = 12;
    private boolean receiverOn;

    private final BroadcastReceiver btState = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            int s = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
            if (s == BluetoothAdapter.STATE_ON) radio.onBluetoothState(true);
            else if (s == BluetoothAdapter.STATE_OFF) radio.onBluetoothState(false);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        am = (AudioManager) getSystemService(AUDIO_SERVICE);
        radio = Radio.get(this);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportZoom(false);
        s.setTextZoom(100);
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient());
        web.setBackgroundColor(0xFF101418);
        web.setHapticFeedbackEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Native");
        setContentView(web);
        immersive();
        web.loadUrl("file:///android_asset/www/index.html");

        radio.setUi(new Radio.Ui() {
            public void emit(final String type, final JSONObject data) {
                final String js = "window.BT&&BT.onNative(" + JSONObject.quote(type) + "," + data.toString() + ")";
                web.post(new Runnable() { public void run() { web.evaluateJavascript(js, null); } });
            }
        });
        upd = Updater.get(this);
        upd.attach(this);
        upd.setListener(new Updater.Listener() {
            public void onUpdate(JSONObject info) { js("update", info.toString()); }
        });
        upd.watchNetwork();
        upd.check(false);
        registerReceiver(btState, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
        receiverOn = true;
        if (missingPermissions().isEmpty()) bootRadio();
    }

    private String[] wanted() {
        List<String> w = new ArrayList<String>();
        w.add("android.permission.RECORD_AUDIO");
        if (Build.VERSION.SDK_INT >= 31) {
            w.add("android.permission.BLUETOOTH_SCAN");
            w.add("android.permission.BLUETOOTH_CONNECT");
            w.add("android.permission.BLUETOOTH_ADVERTISE");
        } else {
            w.add("android.permission.ACCESS_FINE_LOCATION");
        }
        if (Build.VERSION.SDK_INT >= 33) w.add("android.permission.POST_NOTIFICATIONS");
        return w.toArray(new String[0]);
    }

    private List<String> missingPermissions() {
        List<String> need = new ArrayList<String>();
        for (String p : wanted()) if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        return need;
    }

    /** Los imprescindibles (sin notificaciones, que son opcionales). */
    private boolean essentialGranted() {
        for (String p : missingPermissions()) if (!p.endsWith("POST_NOTIFICATIONS")) return false;
        return true;
    }

    private void bootRadio() {
        if (!essentialGranted()) return;
        try {
            Intent svc = new Intent(this, RadioService.class);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc); else startService(svc);
        } catch (Throwable ignored) { /* sin servicio: la radio funciona con la app abierta */ }
        radio.start();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == REQ_PERMS) { bootRadio(); pushPerms(); }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_BT) radio.onBluetoothState(radio.bt.enabled());
    }

    private void js(String type, String json) {
        final String code = "window.BT&&BT.onNative(" + JSONObject.quote(type) + "," + json + ")";
        web.post(new Runnable() { public void run() { web.evaluateJavascript(code, null); } });
    }

    private void pushPerms() {
        final String js = "window.BT&&BT.onNative('perms'," + permsJson() + ")";
        web.post(new Runnable() { public void run() { web.evaluateJavascript(js, null); } });
    }

    private String permsJson() {
        boolean mic = checkSelfPermission("android.permission.RECORD_AUDIO") == PackageManager.PERMISSION_GRANTED;
        return "{\"ok\":" + essentialGranted() + ",\"mic\":" + mic + ",\"missing\":" + missingPermissions().size() + "}";
    }

    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
        getWindow().setStatusBarColor(0x00000000);
        getWindow().setNavigationBarColor(0xFF101418);
    }

    @Override protected void onResume() { super.onResume(); web.onResume(); immersive(); radio.emitAll(); pushVolume(); upd.attach(this); upd.resumed(); upd.check(false); }
    @Override protected void onPause() { super.onPause(); web.onPause(); radio.ptt(false); upd.paused(); }

    @Override
    protected void onDestroy() {
        if (receiverOn) { try { unregisterReceiver(btState); } catch (Throwable ignored) {} }
        radio.setUi(null);
        upd.detach(this);
        upd.setListener(null);
        super.onDestroy();
    }

    /** Teclas de volumen: además de cambiar el volumen, actualizan la rueda de la interfaz. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        boolean r = super.dispatchKeyEvent(e);
        int k = e.getKeyCode();
        if (k == KeyEvent.KEYCODE_VOLUME_UP || k == KeyEvent.KEYCODE_VOLUME_DOWN) web.postDelayed(new Runnable() { public void run() { pushVolume(); } }, 60);
        return r;
    }

    private void pushVolume() {
        int v = am.getStreamVolume(AudioManager.STREAM_MUSIC), max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        final String js = "window.BT&&BT.onNative('volume',{\"v\":" + v + ",\"max\":" + max + "})";
        web.post(new Runnable() { public void run() { web.evaluateJavascript(js, null); } });
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        web.evaluateJavascript("(window.BT&&BT.back&&BT.back())?1:0", new android.webkit.ValueCallback<String>() {
            public void onReceiveValue(String v) { if (!"1".equals(v)) moveTaskToBack(true); }
        });
    }

    /** API que ve la interfaz como window.Native. Se llama desde un hilo del WebView. */
    final class Bridge {
        @JavascriptInterface public String perms() { return permsJson(); }

        @JavascriptInterface public void requestPerms() {
            runOnUiThread(new Runnable() { public void run() {
                List<String> m = missingPermissions();
                if (m.isEmpty()) { bootRadio(); pushPerms(); }
                else requestPermissions(m.toArray(new String[0]), REQ_PERMS);
            } });
        }

        @JavascriptInterface public void openAppSettings() {
            runOnUiThread(new Runnable() { public void run() {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())));
            } });
        }

        @JavascriptInterface public void enableBluetooth() {
            runOnUiThread(new Runnable() { public void run() {
                try { startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT); }
                catch (Throwable e) { startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); }
            } });
        }

        @JavascriptInterface public void openBluetoothSettings() {
            runOnUiThread(new Runnable() { public void run() { startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); } });
        }

        @JavascriptInterface public void hello() { radio.emitAll(); pushVolume(); pushPerms(); js("update", upd.info().toString()); }
        @JavascriptInterface public String updateInfo() { return upd.info().toString(); }
        @JavascriptInterface public void checkUpdate() { upd.check(true); }
        @JavascriptInterface public void startUpdate() { runOnUiThread(new Runnable() { public void run() { upd.start(); } }); }
        @JavascriptInterface public void setProfile(String name, int color, int channel) { radio.setProfile(name, color, channel); }
        @JavascriptInterface public void setOptions(boolean fx, boolean roger, boolean auto, boolean vib) { radio.setOptions(fx, roger, auto, vib); }
        @JavascriptInterface public void scan(boolean fast) { radio.scan(fast); }
        @JavascriptInterface public void connect(String key) { radio.connect(key); }
        @JavascriptInterface public int connectAll() { return radio.connectAll(); }
        @JavascriptInterface public void disconnect(String hexId) {
            try { radio.disconnect((int) Long.parseLong(hexId, 16)); } catch (Throwable ignored) {}
        }
        @JavascriptInterface public void ptt(boolean down) { radio.ptt(down); }
        @JavascriptInterface public void call() { radio.call(); }

        @JavascriptInterface public void setVolume(int v) {
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, Math.min(max, v)), 0);
            pushVolume();
        }

        @JavascriptInterface public void haptic() {
            web.post(new Runnable() { public void run() { web.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); } });
        }

        @JavascriptInterface public void powerOff() {
            runOnUiThread(new Runnable() { public void run() {
                radio.shutdown();
                stopService(new Intent(MainActivity.this, RadioService.class));
                finishAndRemoveTask();
            } });
        }
    }
}
