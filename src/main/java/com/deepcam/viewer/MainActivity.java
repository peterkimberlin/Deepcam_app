package com.deepcam.viewer;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * DeepCAM Viewer — ESP32-CAM UDP backend.
 *
 * Protocol (from Boyyt357/Esp32-cam-simple-opencv-vtx):
 *   ESP32-CAM sends JPEG frames via UDP to this device on port 2222.
 *   Each frame is preceded by a 4-byte little-endian length header.
 *   JPEG data follows in ~1KB chunks.
 *   The phone listens passively — no control commands needed.
 *
 * The ESP32-CAM TX code must have this phone's IP as dest_ip.
 */
public class MainActivity extends Activity {

    // ESP32-CAM UDP protocol constants
    private static final int LISTEN_PORT = 2222;       // must match dest_port in ESP32 TX code
    private static final int CHUNK_SIZE = 2048;         // max UDP packet size from ESP32

    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private final Handler handler = new Handler(Looper.getMainLooper());

    // UI (identical to WiFi Look version)
    private ImageView viewfinder;
    private TextView statusText;
    private TextView fpsText;
    private View captureBtn;
    private View recordBtn;
    private View recordDot;
    private TextView recordTimer;

    // State
    private volatile boolean running = false;
    private volatile boolean recording = false;
    private volatile Network wifiNetwork = null;
    private volatile DatagramSocket videoSocket = null;
    private volatile byte[] latestFrame = null;
    private final AtomicInteger frameCount = new AtomicInteger(0);
    private volatile long firstFrameTime = 0;
    private volatile long recordStartTime = 0;
    private volatile int recordedFrames = 0;
    private File recordDir = null;

    // Auto-connect
    private final Runnable autoConnectCheck = new Runnable() {
        @Override public void run() {
            if (!running) tryAutoConnect();
            handler.postDelayed(this, 3000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        hideSystemUI();
        buildCameraUI();
        requestPerms();
        bindWifi();
        handler.postDelayed(autoConnectCheck, 1500);
    }

    // ── Immersive fullscreen ──

    private void hideSystemUI() {
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f) hideSystemUI();
    }

    // ── Camera-style UI (same as WiFi Look version) ──

    private void buildCameraUI() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // Viewfinder
        viewfinder = new ImageView(this);
        viewfinder.setScaleType(ImageView.ScaleType.FIT_CENTER);
        viewfinder.setBackgroundColor(Color.BLACK);
        root.addView(viewfinder, new FrameLayout.LayoutParams(-1, -1));

        // Top bar
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(16), dp(8), dp(16), dp(8));
        topBar.setBackgroundColor(0x88000000);

        // DeepCAM logo
        ImageView logo = new ImageView(this);
        int logoId = getResources().getIdentifier("logo_deepcam", "drawable", getPackageName());
        if (logoId != 0) logo.setImageResource(logoId);
        logo.setAdjustViewBounds(true);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(120), dp(36));
        logoLp.setMarginEnd(dp(8));
        logo.setOnClickListener(v -> openWifiSettings());
        topBar.addView(logo, logoLp);

        statusText = new TextView(this);
        statusText.setText("⏳ Connect to DeepCAM WiFi");
        statusText.setTextColor(0xFFFFCC00);
        statusText.setTextSize(11);
        statusText.setOnClickListener(v -> openWifiSettings());
        topBar.addView(statusText, new LinearLayout.LayoutParams(0, -2, 1));

        fpsText = new TextView(this);
        fpsText.setText("");
        fpsText.setTextColor(0xCCFFFFFF);
        fpsText.setTextSize(11);
        fpsText.setGravity(Gravity.END);
        topBar.addView(fpsText, new LinearLayout.LayoutParams(-2, -2));

        // Bezel/Full toggle
        Switch scaleSwitch = new Switch(this);
        scaleSwitch.setText("Fit");
        scaleSwitch.setTextColor(0xCCFFFFFF);
        scaleSwitch.setTextSize(10);
        scaleSwitch.setChecked(false);
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(-2, -2);
        swLp.setMarginStart(dp(12));
        scaleSwitch.setOnCheckedChangeListener((btn, checked) -> {
            viewfinder.setScaleType(checked ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
            scaleSwitch.setText(checked ? "Full" : "Fit");
        });
        topBar.addView(scaleSwitch, swLp);

        // Rotate button
        TextView rotateBtn = new TextView(this);
        rotateBtn.setText("↻");
        rotateBtn.setTextColor(0xCCFFFFFF);
        rotateBtn.setTextSize(18);
        rotateBtn.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rotLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        rotLp.setMarginStart(dp(8));
        rotLp.gravity = Gravity.CENTER_VERTICAL;
        rotateBtn.setOnClickListener(v -> viewfinder.setRotation((viewfinder.getRotation() + 90) % 360));
        topBar.addView(rotateBtn, rotLp);

        root.addView(topBar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        // Bottom bar
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL | Gravity.CENTER_HORIZONTAL);
        bottomBar.setPadding(dp(24), dp(16), dp(24), dp(32));
        bottomBar.setBackgroundColor(0x88000000);

        // Gallery button
        FrameLayout galleryWrap = new FrameLayout(this);
        galleryWrap.addView(makeCircleButton(dp(48), 0xFF333333), new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER));
        TextView galleryIcon = new TextView(this);
        galleryIcon.setText("🖼");
        galleryIcon.setTextSize(20);
        galleryIcon.setGravity(Gravity.CENTER);
        galleryWrap.addView(galleryIcon, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER));
        galleryWrap.setOnClickListener(v -> {
            try {
                Intent gallery = new Intent(Intent.ACTION_VIEW);
                gallery.setType("image/*");
                gallery.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(gallery);
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI));
                } catch (Exception e2) { toast("No gallery app found"); }
            }
        });
        bottomBar.addView(galleryWrap, circleLP(dp(48)));

        bottomBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));

        // Capture button
        FrameLayout captureWrap = new FrameLayout(this);
        View outerRing = makeCircleButton(dp(72), Color.TRANSPARENT);
        GradientDrawable ringBg = new GradientDrawable();
        ringBg.setShape(GradientDrawable.OVAL);
        ringBg.setStroke(dp(4), Color.WHITE);
        outerRing.setBackground(ringBg);
        captureWrap.addView(outerRing, new FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER));
        captureBtn = makeCircleButton(dp(60), Color.WHITE);
        captureBtn.setOnClickListener(v -> capturePhoto());
        captureWrap.addView(captureBtn, new FrameLayout.LayoutParams(dp(60), dp(60), Gravity.CENTER));
        bottomBar.addView(captureWrap, circleLP(dp(72)));

        bottomBar.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));

        // Record button
        FrameLayout recWrap = new FrameLayout(this);
        recordBtn = makeCircleButton(dp(48), 0xFF333333);
        recWrap.addView(recordBtn, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER));
        recordDot = makeCircleButton(dp(20), 0xFFFF3333);
        recWrap.addView(recordDot, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        recordBtn.setOnClickListener(v -> toggleRecording());
        recordDot.setOnClickListener(v -> toggleRecording());
        bottomBar.addView(recWrap, circleLP(dp(48)));

        root.addView(bottomBar, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        // Record timer overlay
        recordTimer = new TextView(this);
        recordTimer.setText("● REC 00:00");
        recordTimer.setTextColor(0xFFFF3333);
        recordTimer.setTextSize(14);
        recordTimer.setBackgroundColor(0x66000000);
        recordTimer.setPadding(dp(12), dp(4), dp(12), dp(4));
        recordTimer.setVisibility(View.GONE);
        FrameLayout.LayoutParams recTimerLp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        recTimerLp.topMargin = dp(56);
        root.addView(recordTimer, recTimerLp);

        setContentView(root);
    }

    private View makeCircleButton(int sizePx, int color) {
        View v = new View(this);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(color);
        v.setBackground(bg);
        return v;
    }

    private LinearLayout.LayoutParams circleLP(int size) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
        lp.gravity = Gravity.CENTER_VERTICAL;
        return lp;
    }

    private int dp(int dp) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, getResources().getDisplayMetrics());
    }

    // ── Permissions ──

    private void requestPerms() {
        List<String> p = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            p.add(Manifest.permission.ACCESS_FINE_LOCATION);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED)
            p.add(Manifest.permission.NEARBY_WIFI_DEVICES);
        if (Build.VERSION.SDK_INT <= 28 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            p.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        if (!p.isEmpty()) requestPermissions(p.toArray(new String[0]), 10);
    }

    // ── WiFi binding ──

    private void bindWifi() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build();
            cm.requestNetwork(req, new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network net) {
                    wifiNetwork = net;
                    try { cm.bindProcessToNetwork(net); } catch (Exception ignored) {}
                    handler.postDelayed(() -> tryAutoConnect(), 500);
                }
                @Override public void onLost(Network net) {
                    if (net.equals(wifiNetwork)) {
                        wifiNetwork = null;
                        try { cm.bindProcessToNetwork(null); } catch (Exception ignored) {}
                        handler.post(() -> { setStatus("⚠ WiFi lost", 0xFFFF6600); stopStream(); });
                    }
                }
            });
        } catch (Exception e) {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                NetworkRequest req = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build();
                cm.registerNetworkCallback(req, new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network net) {
                        wifiNetwork = net;
                        try { cm.bindProcessToNetwork(net); } catch (Exception ignored) {}
                    }
                    @Override public void onLost(Network net) {
                        if (net.equals(wifiNetwork)) wifiNetwork = null;
                    }
                });
            } catch (Exception ignored) {}
        }
    }

    // ── Auto-connect (ESP32-CAM AP mode) ──

    private void tryAutoConnect() {
        if (running) return;

        // Check if connected to DeepCAM AP
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            WifiInfo info = wm.getConnectionInfo();
            if (info != null) {
                String ssid = info.getSSID();
                if (ssid != null) {
                    ssid = ssid.replace("\"", "");
                    if (ssid.startsWith("DeepCAM") || ssid.startsWith("WiFiLook")) {
                        setStatus("📶 " + ssid + " — listening...", 0xFF00CC66);
                        startStream();
                        return;
                    }
                }
            }
        } catch (Exception ignored) {}

        // Not on DeepCAM WiFi yet — start listening anyway
        setStatus("⏳ Connect to DeepCAM WiFi", 0xFFFFCC00);
        startStream();
    }

    // ── Stream control ──

    private void startStream() {
        if (running) return;
        running = true;
        frameCount.set(0);
        firstFrameTime = 0;
        io.execute(this::reconnectLoop);
    }

    private void stopStream() {
        running = false;
        if (recording) toggleRecording();
        DatagramSocket s = videoSocket;
        videoSocket = null;
        try { if (s != null && !s.isClosed()) s.close(); } catch (Exception ignored) {}
    }

    private void reconnectLoop() {
        int attempt = 0;
        while (running && attempt < 999) {
            attempt++;
            final int att = attempt;
            if (attempt > 1) {
                handler.post(() -> setStatus("🔄 Reconnecting #" + att, 0xFFFFCC00));
                try { Thread.sleep(1500); } catch (InterruptedException e) { break; }
            }
            streamLoop();
            if (!running) break;
        }
        handler.post(() -> setStatus("⏹ Disconnected", 0xFFFF6600));
    }

    // ══════════════════════════════════════════════════════════════════════
    // ── ESP32-CAM UDP Protocol ──
    //
    // 1. ESP32 sends 4-byte header (little-endian uint32 = JPEG frame size)
    // 2. ESP32 sends JPEG data in ~1KB chunks
    // 3. Once we receive frame_len bytes → decode JPEG → display
    //
    // No control commands needed — ESP32 streams autonomously.
    // ══════════════════════════════════════════════════════════════════════

    private void streamLoop() {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket(null);
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(LISTEN_PORT));
            sock.setSoTimeout(5000);

            Network net = wifiNetwork;
            if (net != null) net.bindSocket(sock);
            videoSocket = sock;

            handler.post(() -> setStatus("📡 Listening UDP:" + LISTEN_PORT, 0xFF00CC66));

            byte[] buf = new byte[CHUNK_SIZE];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);

            ByteArrayOutputStream frameBuf = new ByteArrayOutputStream(64 * 1024);
            int frameLen = 0;
            int timeoutCount = 0;
            boolean gotFirstFrame = false;

            while (running && !sock.isClosed()) {
                try {
                    sock.receive(pkt);
                    timeoutCount = 0;
                    int len = pkt.getLength();

                    if (!gotFirstFrame) {
                        gotFirstFrame = true;
                        final String src = pkt.getAddress().getHostAddress();
                        handler.post(() -> setStatus("● Live — ESP32 " + src, 0xFF00FF66));
                    }

                    // 4-byte packet = new frame header (frame length, little-endian)
                    if (len == 4) {
                        // Deliver previous frame if buffered
                        if (frameLen > 0 && frameBuf.size() >= frameLen) {
                            deliverFrame(frameBuf.toByteArray());
                        }

                        frameLen = ByteBuffer.wrap(buf, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                        frameBuf.reset();
                        continue;
                    }

                    // Data chunk — accumulate
                    if (frameLen > 0) {
                        frameBuf.write(buf, 0, len);

                        if (frameBuf.size() >= frameLen) {
                            byte[] jpg = frameBuf.toByteArray();
                            // Trim to exact frame length
                            if (jpg.length > frameLen) {
                                byte[] trimmed = new byte[frameLen];
                                System.arraycopy(jpg, 0, trimmed, 0, frameLen);
                                jpg = trimmed;
                            }
                            deliverFrame(jpg);
                            frameBuf.reset();
                            frameLen = 0;
                        }
                    }

                } catch (java.net.SocketTimeoutException e) {
                    if (++timeoutCount > 6) break; // 30s no data → reconnect
                    if (!gotFirstFrame) {
                        handler.post(() -> setStatus("⏳ Waiting for ESP32-CAM on UDP:" + LISTEN_PORT + "...", 0xFFFFCC00));
                    }
                }
            }
        } catch (Exception e) {
            if (running) {
                final String msg = e.getMessage();
                handler.post(() -> setStatus("⚠ " + msg, 0xFFFF6600));
            }
        } finally {
            DatagramSocket s = videoSocket;
            videoSocket = null;
            try { if (s != null && !s.isClosed()) s.close(); } catch (Exception ignored) {}
        }
    }

    // ── Frame delivery (identical to WiFi Look version) ──

    private volatile boolean framePending = false;
    private Bitmap currentBitmap = null;
    private long lastFpsUpdate = 0;

    private void deliverFrame(byte[] jpg) {
        int fc = frameCount.incrementAndGet();
        if (firstFrameTime == 0) firstFrameTime = System.currentTimeMillis();

        if (framePending) return;

        Bitmap bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
        if (bmp == null) return;

        latestFrame = jpg;

        if (recording && recordDir != null) {
            recordedFrames++;
            try {
                File f = new File(recordDir, String.format("frame_%06d.jpg", recordedFrames));
                FileOutputStream fos = new FileOutputStream(f);
                fos.write(jpg);
                fos.close();
            } catch (Exception ignored) {}
        }

        framePending = true;
        final Bitmap newBmp = bmp;
        final int fcount = fc;
        handler.post(() -> {
            Bitmap old = currentBitmap;
            currentBitmap = newBmp;
            viewfinder.setImageBitmap(newBmp);
            if (old != null && old != newBmp) old.recycle();
            framePending = false;

            long now = System.currentTimeMillis();
            if (now - lastFpsUpdate > 500) {
                lastFpsUpdate = now;
                long elapsed = now - firstFrameTime;
                float fps = elapsed > 0 ? (fcount * 1000f / elapsed) : 0;
                fpsText.setText(String.format(Locale.US, "%.0f FPS  %dx%d", fps, newBmp.getWidth(), newBmp.getHeight()));
            }
        });
    }

    // ── Photo capture ──

    private void capturePhoto() {
        byte[] frame = latestFrame;
        if (frame == null) { toast("No frame available"); return; }

        viewfinder.setColorFilter(0x88FFFFFF);
        handler.postDelayed(() -> viewfinder.clearColorFilter(), 150);

        io.execute(() -> {
            try {
                String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                String name = "DCAM_" + ts + ".jpg";

                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                    cv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                    cv.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/DeepCAM");
                    Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
                    if (uri != null) {
                        OutputStream os = getContentResolver().openOutputStream(uri);
                        if (os != null) { os.write(frame); os.close(); }
                    }
                } else {
                    File dir = new File(Environment.getExternalStoragePublicDirectory(
                            Environment.DIRECTORY_DCIM), "DeepCAM");
                    dir.mkdirs();
                    FileOutputStream fos = new FileOutputStream(new File(dir, name));
                    fos.write(frame);
                    fos.close();
                }
                handler.post(() -> toast("📸 Photo saved"));
            } catch (Exception e) {
                handler.post(() -> toast("Save failed: " + e.getMessage()));
            }
        });
    }

    // ── Video recording (JPEG sequence) ──

    private void toggleRecording() {
        if (!recording) {
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            recordDir = new File(getExternalFilesDir(null), "VID_" + ts);
            recordDir.mkdirs();
            recordedFrames = 0;
            recordStartTime = System.currentTimeMillis();
            recording = true;

            recordTimer.setVisibility(View.VISIBLE);
            GradientDrawable red = new GradientDrawable();
            red.setShape(GradientDrawable.OVAL);
            red.setColor(0xFFFF3333);
            captureBtn.setBackground(red);
            handler.post(recordTimerUpdate);
            toast("⏺ Recording started");
        } else {
            recording = false;
            recordTimer.setVisibility(View.GONE);
            GradientDrawable white = new GradientDrawable();
            white.setShape(GradientDrawable.OVAL);
            white.setColor(Color.WHITE);
            captureBtn.setBackground(white);
            toast("⏹ Recorded " + recordedFrames + " frames → " + (recordDir != null ? recordDir.getName() : ""));
        }
    }

    private final Runnable recordTimerUpdate = new Runnable() {
        @Override public void run() {
            if (!recording) return;
            long elapsed = (System.currentTimeMillis() - recordStartTime) / 1000;
            recordTimer.setText(String.format(Locale.US, "● REC %02d:%02d", elapsed / 60, elapsed % 60));
            handler.postDelayed(this, 500);
        }
    };

    // ── BT Shutter ──

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_CAMERA) {
            if (event.getRepeatCount() == 0) capturePhoto();
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.getRepeatCount() == 0) toggleRecording();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ── Helpers ──

    private void setStatus(String text, int color) {
        if (statusText != null) { statusText.setText(text); statusText.setTextColor(color); }
    }

    private void toast(String msg) { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show(); }

    private void openWifiSettings() {
        try { startActivity(new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)); }
        catch (Exception e) {
            try { startActivity(new Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS)); }
            catch (Exception ignored) { toast("Cannot open WiFi settings"); }
        }
    }

    @Override protected void onResume() {
        super.onResume();
        hideSystemUI();
        if (!running) handler.postDelayed(autoConnectCheck, 1000);
    }

    @Override protected void onPause() {
        super.onPause();
        handler.removeCallbacks(autoConnectCheck);
    }

    @Override
    protected void onDestroy() {
        running = false;
        recording = false;
        handler.removeCallbacksAndMessages(null);
        DatagramSocket s = videoSocket;
        videoSocket = null;
        try { if (s != null && !s.isClosed()) s.close(); } catch (Exception ignored) {}
        io.shutdownNow();
        super.onDestroy();
    }
}
