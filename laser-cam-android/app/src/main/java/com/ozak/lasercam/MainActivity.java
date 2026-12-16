package com.ozak.lasercam;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.SurfaceTexture;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Locale;

/**
 * OZAK laser-station photo source (test app). No laser control and no EIS link: it only takes still photos on request.
 * Runs the HTTP server only while this screen is in the foreground; the screen is kept on, also over the lock screen.
 * Brightness is left to the phone's own setting, which is kept at the minimum to save battery.
 */
public final class MainActivity extends Activity implements CameraController.Listener, PhotoServer.Source {
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private SharedPreferences prefs; private CameraController camera; private PhotoServer server;
    private TextureView preview; private TextView state, address, focus, log; private EditText diopters;
    private Button tokenMode, newToken;
    private boolean resumed; private int photos;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs = getSharedPreferences("lasercam", MODE_PRIVATE);
        if (prefs.getString("token", null) == null) newToken();
        camera = new CameraController(this, this);
        if (prefs.contains("diopters")) camera.setLockedDiopters(prefs.getFloat("diopters", 0f));

        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL); int p = dp(12); root.setPadding(p, p, p, p);
        TextView title = text("OZAK Laser Photo — test", 20); root.addView(title);
        address = text("", 17); root.addView(address);
        state = text("Starting…", 14); root.addView(state);
        preview = new TextureView(this); root.addView(preview, new LinearLayout.LayoutParams(-1, dp(260)));
        focus = text("", 16); root.addView(focus);
        Button lock = button("Focus on the table and lock"); lock.setOnClickListener(v -> focusAndLock()); root.addView(lock);
        LinearLayout row = new LinearLayout(this);
        diopters = new EditText(this); diopters.setHint("diopters, e.g. 3.0"); diopters.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        row.addView(diopters, new LinearLayout.LayoutParams(0, -2, 1));
        Button set = button("Set focus"); set.setOnClickListener(v -> setManual()); row.addView(set);
        root.addView(row);
        Button unlock = button("Unlock focus (autofocus preview)"); unlock.setOnClickListener(v -> { prefs.edit().remove("diopters").apply(); camera.setLockedDiopters(null); refresh(); }); root.addView(unlock);
        tokenMode = button(""); tokenMode.setOnClickListener(v -> { prefs.edit().putBoolean("require_token", !tokenRequired()).apply(); restartServer(); refresh(); }); root.addView(tokenMode);
        newToken = button("New access token"); newToken.setOnClickListener(v -> { newToken(); restartServer(); refresh(); }); root.addView(newToken);
        log = text("", 13); root.addView(log);
        ScrollView scroll = new ScrollView(this); scroll.addView(root); setContentView(scroll);
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }
    private TextView text(String s, float size) { TextView t = new TextView(this); t.setText(s); t.setTextSize(size); t.setPadding(0, dp(4), 0, dp(4)); t.setTextIsSelectable(false); return t; }
    private Button button(String s) { Button b = new Button(this); b.setText(s); b.setAllCaps(false); return b; }

    /** Off by default in the test phase (owner decision 2026-12-16): the server is then open to the local network. */
    private boolean tokenRequired() { return prefs.getBoolean("require_token", false); }

    private void newToken() {
        SecureRandom r = new SecureRandom(); StringBuilder s = new StringBuilder();
        for (int i = 0; i < 16; i++) { if (i > 0 && i % 4 == 0) s.append('-'); s.append(ALPHABET.charAt(r.nextInt(ALPHABET.length()))); }
        prefs.edit().putString("token", s.toString()).apply();
    }

    @Override protected void onResume() {
        super.onResume(); resumed = true;
        getSystemService(NotificationManager.class).cancel(BootReceiver.NOTE);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) { requestPermissions(new String[]{Manifest.permission.CAMERA}, 1); state.setText("Camera permission needed."); return; }
        startCamera(); restartServer(); refresh();
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED && resumed) { startCamera(); restartServer(); refresh(); }
        else state.setText("Camera permission denied.");
    }

    @Override protected void onPause() {
        resumed = false;
        if (server != null) { server.stop(); server = null; }
        camera.close();
        super.onPause();
    }

    private void startCamera() {
        if (preview.isAvailable()) { camera.open(preview.getSurfaceTexture()); return; }
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(SurfaceTexture t, int w, int h) { if (resumed) camera.open(t); }
            @Override public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) { }
            @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture t) { return true; }
            @Override public void onSurfaceTextureUpdated(SurfaceTexture t) { }
        });
    }

    private void restartServer() {
        if (server != null) server.stop();
        server = new PhotoServer(this, tokenRequired() ? prefs.getString("token", "") : null);
        try { server.start(); } catch (Exception e) { server = null; state.setText("Server could not start: " + e.getClass().getSimpleName()); }
    }

    private void focusAndLock() {
        if (!camera.ready()) { focus.setText("Camera not ready."); return; }
        focus.setText("Focusing on the table…");
        camera.focusOnceAndLock(d -> runOnUiThread(() -> {
            if (d == null) { focus.setText("Autofocus did not lock. Check the view and try again."); return; }
            prefs.edit().putFloat("diopters", d).apply(); refresh();
        }));
    }

    private void setManual() {
        try { float d = Float.parseFloat(diopters.getText().toString().trim()); if (d < 0 || d > 10) throw new NumberFormatException();
            prefs.edit().putFloat("diopters", d).apply(); camera.setLockedDiopters(d); refresh();
        } catch (NumberFormatException e) { diopters.setError("0 – 10"); }
    }

    private void refresh() {
        String ip = wifiAddress();
        address.setText((ip == null ? "No Wi-Fi address" : "http://" + ip + ":" + PhotoServer.PORT) + (tokenRequired() ? "\nToken: " + prefs.getString("token", "") : "\nAccess: open on this network (no token)") + (server == null ? "\nServer: stopped" : "\nServer: running while this screen is open"));
        tokenMode.setText(tokenRequired() ? "Turn the access token off" : "Turn the access token on"); newToken.setVisibility(tokenRequired() ? View.VISIBLE : View.GONE);
        Float l = camera.lockedDiopters(), r = camera.lastResultDiopters();
        focus.setText(l == null ? "Focus: NOT locked — photos are refused until it is locked." : String.format(Locale.US, "Focus locked: %.3f D (≈ %.0f mm)%s", l, l > 0 ? 1000f / l : 0f, r == null ? "" : String.format(Locale.US, " · camera reports %.3f D", r)));
    }

    private static String wifiAddress() {
        try { for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) { if (!n.isUp() || n.isLoopback()) continue;
            for (InetAddress a : Collections.list(n.getInetAddresses())) if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress(); } } catch (Exception ignored) { }
        return null;
    }

    // ---- CameraController.Listener ----
    @Override public void onState(String text) { runOnUiThread(() -> state.setText(text)); }

    // ---- PhotoServer.Source ----
    @Override public CameraController.Photo photo() throws Exception {
        CameraController.Photo p = camera.takePhoto(); photos++;
        runOnUiThread(this::refresh); return p;
    }

    @Override public void onRequest(String line) { runOnUiThread(() -> { log.setText(new java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(new java.util.Date()) + "  " + line + "\nPhotos served: " + photos); state.setText(camera.ready() ? "Camera ready (main lens, id " + CameraController.CAMERA_ID + ")" : "Camera not ready"); }); }

    /** From the battery broadcast: BatteryManager.isCharging() reports false on the A21s while it is charging. */
    private boolean charging() {
        Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED)); if (i == null) return false;
        int s = i.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        return s == BatteryManager.BATTERY_STATUS_CHARGING || s == BatteryManager.BATTERY_STATUS_FULL;
    }

    @Override public String statusJson() {
        Float l = camera.lockedDiopters(), r = camera.lastResultDiopters();
        BatteryManager bm = (BatteryManager) getSystemService(BATTERY_SERVICE); int battery = bm == null ? -1 : bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
        String version; try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception e) { version = "?"; }
        return "{\"model\":\"" + Build.MODEL + "\",\"lens_id\":\"" + CameraController.CAMERA_ID + "\",\"resolution\":[" + CameraController.WIDTH + "," + CameraController.HEIGHT + "]"
            + ",\"pixel_orientation\":\"sensor\",\"sensor_orientation_deg\":" + camera.sensorOrientation() + ",\"hardware_level\":\"" + camera.hardwareLevel() + "\""
            + ",\"camera_ready\":" + camera.ready() + ",\"focus_locked\":" + (l != null) + ",\"focus_locked_diopters\":" + (l == null ? "null" : String.format(Locale.US, "%.4f", l))
            + ",\"focus_reported_diopters\":" + (r == null ? "null" : String.format(Locale.US, "%.4f", r)) + ",\"ois\":\"off\",\"jpeg_quality\":95"
            + ",\"battery_percent\":" + battery + ",\"charging\":" + charging() + ",\"app_version\":\"" + version + "\"}";
    }
}
