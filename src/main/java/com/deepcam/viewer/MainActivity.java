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

public class MainActivity extends Activity {

    private static final String CAM_IP = "192.168.10.123";
    private static final int CONTROL_PORT = 50000;
    private static final int VIDEO_PORT = 8030;

    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private final Handler handler = new Handler(Looper.getMainLooper());

    // UI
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
    private volatile DatagramSocket controlSocket = null;
    private volatile byte[] latestFrame = null;
    private final AtomicInteger frameCount = new AtomicInteger(0);
    private volatile long firstFrameTime = 0;
    private volatile long recordStartTime = 0;
    private volatile int recordedFrames = 0;
    private File recordDir = null;
    private volatile int cmdId = 0x04D3;
    private volatile boolean keepAliveRunning = false;
    private static final int MAX_RECONNECT = 999;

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

    // ── Camera-style UI ──

    private void buildCameraUI() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // Viewfinder — FIT_CENTER shows ALL pixels, black bezel for ratio mismatch (medical: no distortion)
        viewfinder = new ImageView(this);
        viewfinder.setScaleType(ImageView.ScaleType.FIT_CENTER);
        viewfinder.setBackgroundColor(Color.BLACK);
        root.addView(viewfinder, new FrameLayout.LayoutParams(-1, -1));

        // Top bar (semi-transparent)
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(16), dp(8), dp(16), dp(8));
        topBar.setBackgroundColor(0x88000000);

        // DeepCAM logo
        ImageView logo = new ImageView(this);
        int logoId = getResources().getIdentifier("logo_deepcam", "drawable", getPackageName());
        if (logoId != 0) {
            logo.setImageResource(logoId);
        }
        logo.setAdjustViewBounds(true);
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(dp(120), dp(36));
        logoLp.setMarginEnd(dp(8));
        logo.setOnClickListener(v -> openWifiSettings());
        topBar.addView(logo, logoLp);

        statusText = new TextView(this);
        statusText.setText("⏳ Connecting...");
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

        // Bezel/Full toggle switch
        Switch scaleSwitch = new Switch(this);
        scaleSwitch.setText("Full");
        scaleSwitch.setTextColor(0xCCFFFFFF);
        scaleSwitch.setTextSize(10);
        scaleSwitch.setChecked(false); // default = bezel (FIT_CENTER)
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(-2, -2);
        swLp.setMarginStart(dp(12));
        scaleSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (checked) {
                viewfinder.setScaleType(ImageView.ScaleType.CENTER_CROP);
                scaleSwitch.setText("Full");
            } else {
                viewfinder.setScaleType(ImageView.ScaleType.FIT_CENTER);
                scaleSwitch.setText("Fit");
            }
        });
        scaleSwitch.setText("Fit");
        topBar.addView(scaleSwitch, swLp);

        // Rotate 90° button
        TextView rotateBtn = new TextView(this);
        rotateBtn.setText("↻");
        rotateBtn.setTextColor(0xCCFFFFFF);
        rotateBtn.setTextSize(18);
        rotateBtn.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams rotLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        rotLp.setMarginStart(dp(8));
        rotLp.gravity = Gravity.CENTER_VERTICAL;
        rotateBtn.setOnClickListener(v -> {
            float r = (viewfinder.getRotation() + 90) % 360;
            viewfinder.setRotation(r);
        });
        topBar.addView(rotateBtn, rotLp);

        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(-1, -2, Gravity.TOP);
        root.addView(topBar, topLp);

        // Bottom bar
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL | Gravity.CENTER_HORIZONTAL);
        bottomBar.setPadding(dp(24), dp(16), dp(24), dp(32));
        bottomBar.setBackgroundColor(0x88000000);

        // Gallery button (left) - opens device gallery
        FrameLayout galleryWrap = new FrameLayout(this);
        View galleryBg = makeCircleButton(dp(48), 0xFF333333);
        galleryWrap.addView(galleryBg, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER));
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
                    Intent pick = new Intent(Intent.ACTION_PICK,
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
                    startActivity(pick);
                } catch (Exception e2) {
                    toast("No gallery app found");
                }
            }
        });
        bottomBar.addView(galleryWrap, circleLP(dp(48)));

        // Spacer
        View sp1 = new View(this);
        bottomBar.addView(sp1, new LinearLayout.LayoutParams(0, 1, 1));

        // Capture button (center, large white ring)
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

        // Spacer
        View sp2 = new View(this);
        bottomBar.addView(sp2, new LinearLayout.LayoutParams(0, 1, 1));

        // Record button (right, red dot)
        FrameLayout recWrap = new FrameLayout(this);
        recordBtn = makeCircleButton(dp(48), 0xFF333333);
        recWrap.addView(recordBtn, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER));

        recordDot = makeCircleButton(dp(20), 0xFFFF3333);
        recWrap.addView(recordDot, new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER));
        recordBtn.setOnClickListener(v -> toggleRecording());
        recordDot.setOnClickListener(v -> toggleRecording());

        bottomBar.addView(recWrap, circleLP(dp(48)));

        FrameLayout.LayoutParams botLp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(bottomBar, botLp);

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
                    // Auto-connect as soon as WiFi is available
                    handler.postDelayed(() -> tryAutoConnect(), 500);
                }
                @Override public void onLost(Network net) {
                    if (net.equals(wifiNetwork)) {
                        wifiNetwork = null;
                        try { cm.bindProcessToNetwork(null); } catch (Exception ignored) {}
                        handler.post(() -> {
                            setStatus("⚠ WiFi lost", 0xFFFF6600);
                            stopStream();
                        });
                    }
                }
            });
        } catch (Exception e) {
            // Fallback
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

    // ── Auto-connect ──

    private void tryAutoConnect() {
        if (running) return;
        setStatus("⏳ Searching camera...", 0xFFFFCC00);

        // Quick check: is WiFi SSID "WiFiLook*"?
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            WifiInfo info = wm.getConnectionInfo();
            if (info != null) {
                String ssid = info.getSSID();
                if (ssid != null) {
                    ssid = ssid.replace("\"", "");
                    if (ssid.startsWith("WiFiLook")) {
                        setStatus("📶 " + ssid, 0xFF00CC66);
                        startStream();
                        return;
                    }
                }
            }
        } catch (Exception ignored) {}

        // Fallback: UDP probe
        io.execute(() -> {
            try {
                DatagramSocket probe = new DatagramSocket();
                probe.setSoTimeout(1500);
                Network net = wifiNetwork;
                if (net != null) net.bindSocket(probe);

                byte[] cmd = new byte[14];
                System.arraycopy("SETCMD".getBytes(), 0, cmd, 0, 6);
                cmd[6] = (byte)0x01; cmd[7] = 0x00;
                cmd[10] = 0x09;
                InetAddress cam = InetAddress.getByName(CAM_IP);
                probe.send(new DatagramPacket(cmd, cmd.length, cam, CONTROL_PORT));

                byte[] buf = new byte[256];
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                probe.receive(resp);
                probe.close();

                handler.post(() -> {
                    setStatus("📶 Camera found", 0xFF00CC66);
                    startStream();
                });
            } catch (Exception e) {
                handler.post(() -> setStatus("⏳ No camera — retrying...", 0xFFFFCC00));
            }
        });
    }

    // ── Stream control (V3: auto-reconnect) ──

    private void startStream() {
        if (running) return;
        running = true;
        frameCount.set(0);
        firstFrameTime = 0;
        setStatus("● Live", 0xFF00FF66);
        io.execute(this::reconnectLoop);
    }

    private void stopStream() {
        running = false;
        keepAliveRunning = false;
        if (recording) toggleRecording();
        DatagramSocket s = controlSocket;
        controlSocket = null;
        try { if (s != null && !s.isClosed()) s.close(); } catch (Exception ignored) {}
    }

    /** V3: Auto-reconnect wrapper — restarts stream on drop */
    private void reconnectLoop() {
        int attempt = 0;
        while (running && attempt < MAX_RECONNECT) {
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

    // ── Protocol (SETCMD + heartbeat) ──

    private byte[] mkConfig(int id) {
        byte[] p = new byte[18];
        System.arraycopy("SETCMD".getBytes(), 0, p, 0, 6);
        p[6] = (byte)(id & 0xFF); p[7] = (byte)((id >> 8) & 0xFF);
        p[10] = (byte)0x90; p[12] = 0x04;
        return p;
    }

    private byte[] mkQuery(int id) {
        byte[] p = new byte[14];
        System.arraycopy("SETCMD".getBytes(), 0, p, 0, 6);
        p[6] = (byte)(id & 0xFF); p[7] = (byte)((id >> 8) & 0xFF);
        p[10] = 0x09;
        return p;
    }

    private byte[] mkHeartbeat() {
        byte[] p = new byte[24];
        p[0] = (byte)0x99; p[1] = (byte)0x99; p[2] = 0x01;
        return p;
    }

    private byte[] mkVideoStart(int id) {
        byte[] p = new byte[24];
        p[0] = (byte)0x99; p[1] = (byte)0x99; p[2] = 0x02; p[3] = 0x10;
        p[4] = (byte)(id & 0xFF); p[5] = (byte)((id >> 8) & 0xFF);
        return p;
    }

    private void streamLoop() {
        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket();
            Network net = wifiNetwork;
            if (net != null) net.bindSocket(sock);
            controlSocket = sock;
            InetAddress cam = InetAddress.getByName(CAM_IP);

            // Init sequence
            cmdId = 0x04D3;
            byte[] hb = mkHeartbeat();
            byte[][] init = {
                mkConfig(cmdId), mkQuery(cmdId+1), mkQuery(cmdId+1), mkQuery(cmdId+1),
                mkConfig(cmdId+2), mkQuery(cmdId+3), mkQuery(cmdId+3), mkQuery(cmdId+3),
                mkConfig(cmdId+4), mkQuery(cmdId+5), mkConfig(cmdId+6),
            };
            for (byte[] c : init) {
                if (!running) return;
                sock.send(new DatagramPacket(c, c.length, cam, CONTROL_PORT));
                sock.send(new DatagramPacket(hb, hb.length, cam, VIDEO_PORT));
                Thread.sleep(50);
            }
            cmdId += 7;

            // Video start
            sock.send(new DatagramPacket(mkVideoStart(cmdId++), 24, cam, CONTROL_PORT));
            sock.send(new DatagramPacket(mkQuery(cmdId++), 14, cam, CONTROL_PORT));
            sock.send(new DatagramPacket(mkVideoStart(cmdId++), 24, cam, CONTROL_PORT));

            // V3: Start SEPARATE keep-alive thread
            final DatagramSocket ksock = sock;
            final InetAddress kcam = cam;
            keepAliveRunning = true;
            io.execute(() -> keepAliveLoop(ksock, kcam));

            // Receive-only loop (no send — keep-alive is in its own thread)
            sock.setSoTimeout(3000);
            byte[] buf = new byte[65535];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);
            ByteArrayOutputStream frameBuf = new ByteArrayOutputStream(128 * 1024);
            int timeoutCount = 0;

            while (running && !sock.isClosed()) {
                try {
                    sock.receive(pkt);
                    timeoutCount = 0;
                    int len = pkt.getLength(), off = pkt.getOffset();
                    if (len < 24) continue;

                    if ((buf[off] & 0xFF) == 0x66) {
                        int type = buf[off + 1] & 0xFF;
                        if (type == 0x01) {
                            if (frameBuf.size() > 100) {
                                byte[] jpg = frameBuf.toByteArray();
                                // V3: Validate JPEG SOI (FF D8) + EOI (FF D9)
                                int jl = jpg.length;
                                if (jl > 4
                                    && (jpg[0] & 0xFF) == 0xFF && (jpg[1] & 0xFF) == 0xD8
                                    && (jpg[jl-2] & 0xFF) == 0xFF && (jpg[jl-1] & 0xFF) == 0xD9) {
                                    deliverFrame(jpg);
                                }
                            }
                            frameBuf.reset();
                            frameBuf.write(buf, off + 24, len - 24);
                        } else if (type == 0x03) {
                            frameBuf.write(buf, off + 24, len - 24);
                        }
                    }
                } catch (java.net.SocketTimeoutException e) {
                    if (++timeoutCount > 5) break; // 5 x 3s = 15s no data
                }
            }
        } catch (Exception e) {
            if (running) {
                final String msg = e.getMessage();
                handler.post(() -> setStatus("⚠ " + msg, 0xFFFF6600));
            }
        } finally {
            keepAliveRunning = false;
            DatagramSocket s = controlSocket;
            controlSocket = null;
            try { if (s != null && !s.isClosed()) s.close(); } catch (Exception ignored) {}
            // Don't set running=false here — reconnectLoop handles that
        }
    }

    /** V3: Dedicated keep-alive thread — never blocked by receive() */
    private void keepAliveLoop(DatagramSocket sock, InetAddress cam) {
        byte[] hb = mkHeartbeat();
        long lastHb = 0;
        try {
            while (keepAliveRunning && running && !sock.isClosed()) {
                long now = System.currentTimeMillis();
                // SETCMD config every 200ms
                try {
                    sock.send(new DatagramPacket(mkConfig(cmdId++), 18, cam, CONTROL_PORT));
                } catch (Exception ignored) { break; }
                // Heartbeat every 1s
                if (now - lastHb > 1000) {
                    try {
                        sock.send(new DatagramPacket(hb, 24, cam, VIDEO_PORT));
                    } catch (Exception ignored) { break; }
                    lastHb = now;
                }
                Thread.sleep(200);
            }
        } catch (InterruptedException ignored) {}
    }

    // ── Frame delivery ──

    private volatile boolean framePending = false;
    private Bitmap currentBitmap = null;
    private long lastFpsUpdate = 0;

    private void deliverFrame(byte[] jpg) {
        int fc = frameCount.incrementAndGet();
        if (firstFrameTime == 0) firstFrameTime = System.currentTimeMillis();

        // Skip if previous frame hasn't been displayed yet (prevent queue pile-up)
        if (framePending) return;

        Bitmap bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
        if (bmp == null) return;

        latestFrame = jpg;

        // Save frame if recording
        if (recording && recordDir != null) {
            recordedFrames++;
            try {
                File f = new File(recordDir, String.format("frame_%06d.jpg", recordedFrames));
                FileOutputStream fos = new FileOutputStream(f);
                fos.write(jpg);
                fos.close();
            } catch (Exception ignored) {}
        }

        // Update UI — swap bitmap atomically, recycle old one
        framePending = true;
        final Bitmap newBmp = bmp;
        final int fcount = fc;
        handler.post(() -> {
            Bitmap old = currentBitmap;
            currentBitmap = newBmp;
            viewfinder.setImageBitmap(newBmp);
            if (old != null && old != newBmp) old.recycle();
            framePending = false;

            // Throttle FPS text updates to every 500ms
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

        // Flash animation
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
            // Start recording
            String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            recordDir = new File(getExternalFilesDir(null), "VID_" + ts);
            recordDir.mkdirs();
            recordedFrames = 0;
            recordStartTime = System.currentTimeMillis();
            recording = true;

            recordTimer.setVisibility(View.VISIBLE);
            // Change capture button to red
            GradientDrawable red = new GradientDrawable();
            red.setShape(GradientDrawable.OVAL);
            red.setColor(0xFFFF3333);
            captureBtn.setBackground(red);

            // Animate record dot
            handler.post(recordTimerUpdate);
            toast("⏺ Recording started");
        } else {
            // Stop recording
            recording = false;
            recordTimer.setVisibility(View.GONE);

            GradientDrawable white = new GradientDrawable();
            white.setShape(GradientDrawable.OVAL);
            white.setColor(Color.WHITE);
            captureBtn.setBackground(white);

            final int frames = recordedFrames;
            final File dir = recordDir;
            toast("⏹ Recorded " + frames + " frames → " + (dir != null ? dir.getName() : ""));
        }
    }

    private final Runnable recordTimerUpdate = new Runnable() {
        @Override public void run() {
            if (!recording) return;
            long elapsed = (System.currentTimeMillis() - recordStartTime) / 1000;
            long min = elapsed / 60, sec = elapsed % 60;
            recordTimer.setText(String.format(Locale.US, "● REC %02d:%02d", min, sec));
            handler.postDelayed(this, 500);
        }
    };

    // ── BT Shutter (KeyEvent) ──

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_CAMERA) {
            if (event.getRepeatCount() == 0) {
                capturePhoto();
            }
            return true;
        }
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.getRepeatCount() == 0) {
                toggleRecording();
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    // ── Helpers ──

    private void setStatus(String text, int color) {
        if (statusText != null) {
            statusText.setText(text);
            statusText.setTextColor(color);
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private void openWifiSettings() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_WIFI_SETTINGS));
        } catch (Exception e) {
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_WIRELESS_SETTINGS));
            } catch (Exception ignored) {
                toast("Cannot open WiFi settings");
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUI();
        if (!running) handler.postDelayed(autoConnectCheck, 1000);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(autoConnectCheck);
    }

    @Override
    protected void onDestroy() {
        running = false;
        recording = false;
        handler.removeCallbacksAndMessages(null);
        DatagramSocket s = controlSocket;
        controlSocket = null;
        try { if (s != null && !s.isClosed()) s.close(); } catch (Exception ignored) {}
        io.shutdownNow();
        super.onDestroy();
    }
}
