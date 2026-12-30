package com.phoneaudio.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public final class MainActivity extends Activity {
    private static final String PREFS = "phone_audio_prefs";
    private static final String KEY_HOST = "host";
    private static final String KEY_PORT = "port";
    private static final String KEY_SMOOTH = "smooth";
    private static final int DISCOVERY_PORT = 19851;
    private static final int REQ_NOTIF = 101;

    private static final int BG_DARK = Color.parseColor("#0F172A");
    private static final int BG_CARD = Color.parseColor("#1E293B");
    private static final int ACCENT = Color.parseColor("#38BDF8");
    private static final int DANGER = Color.parseColor("#EF4444");
    private static final int OK_GREEN = Color.parseColor("#22C55E");
    private static final int WARN_AMBER = Color.parseColor("#F59E0B");
    private static final int TEXT_MAIN = Color.parseColor("#F8FAFC");
    private static final int TEXT_MUTED = Color.parseColor("#94A3B8");

    private SharedPreferences prefs;
    private EditText hostInput;
    private EditText portInput;
    private RadioButton rbLow;
    private RadioButton rbSmooth;
    private Button actionBtn;
    private TextView statusBadge;
    private TextView statsText;
    private LinearLayout discoveredBox;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Map<String, String> discovered = new LinkedHashMap<String, String>();
    private volatile boolean discovering = false;
    private Thread discoveryThread;

    private static final class StatusPoller implements Runnable {
        private final MainActivity activity;

        StatusPoller(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void run() {
            activity.renderStatus();
            activity.uiHandler.postDelayed(this, 500L);
        }
    }

    private static final class ConnectButtonListener implements View.OnClickListener {
        private final MainActivity activity;

        ConnectButtonListener(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void onClick(View v) {
            AudioBridgeService.Status st = AudioBridgeService.getSnapshot();
            if (st.running) {
                activity.sendStop();
            } else {
                String host = activity.hostInput.getText().toString().trim();
                int port = activity.parsePort(activity.portInput.getText().toString().trim());
                boolean smooth = activity.rbSmooth.isChecked();
                activity.connectTo(host, port, smooth);
            }
        }
    }

    private static final class DiscoveredClickListener implements View.OnClickListener {
        private final MainActivity activity;
        private final String ip;
        private final int port;

        DiscoveredClickListener(MainActivity activity, String ip, int port) {
            this.activity = activity;
            this.ip = ip;
            this.port = port;
        }

        @Override
        public void onClick(View v) {
            activity.hostInput.setText(ip);
            activity.portInput.setText(String.valueOf(port));
            activity.connectTo(ip, port, activity.rbSmooth.isChecked());
        }
    }

    private static final class AddDiscoveredRunnable implements Runnable {
        private final MainActivity activity;
        private final String key;
        private final String name;

        AddDiscoveredRunnable(MainActivity activity, String key, String name) {
            this.activity = activity;
            this.key = key;
            this.name = name;
        }

        @Override
        public void run() {
            String prev = activity.discovered.put(key, name);
            if (!name.equals(prev)) {
                activity.rebuildDiscoveredUi();
            }
        }
    }

    private static final class BeaconListenerRunnable implements Runnable {
        private final MainActivity activity;

        BeaconListenerRunnable(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void run() {
            DatagramSocket sock = null;
            try {
                sock = new DatagramSocket(DISCOVERY_PORT);
                sock.setReuseAddress(true);
                sock.setSoTimeout(500);
                byte[] buf = new byte[256];
                DatagramPacket dp = new DatagramPacket(buf, buf.length);
                while (activity.discovering) {
                    try {
                        sock.receive(dp);
                        String msg = new String(buf, 0, dp.getLength(), StandardCharsets.UTF_8).trim();
                        if (msg.startsWith("PAB2|")) {
                            String[] fields = msg.split("\\|");
                            if (fields.length >= 3) {
                                String ip = dp.getAddress().getHostAddress();
                                String port = fields[2];
                                String name = fields[1];
                                if (ip != null) {
                                    activity.uiHandler.post(
                                            new AddDiscoveredRunnable(activity, ip + ":" + port, name));
                                }
                            }
                        }
                    } catch (SocketTimeoutException ignored) {
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (sock != null) {
                    sock.close();
                }
            }
        }
    }

    private final Runnable statusPoller = new StatusPoller(this);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            }
        }

        setContentView(buildUi());
        renderStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        startDiscovery();
        uiHandler.post(statusPoller);
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(statusPoller);
        stopDiscovery();
        super.onPause();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable rounded(int color, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(color);
        gd.setCornerRadius(dp(radiusDp));
        return gd;
    }

    private LinearLayout card() {
        LinearLayout ll = new LinearLayout(this);
        ll.setOrientation(LinearLayout.VERTICAL);
        ll.setBackground(rounded(BG_CARD, 14));
        int p = dp(16);
        ll.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(14);
        ll.setLayoutParams(lp);
        return ll;
    }

    private TextView label(String text, int sizeSp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(sizeSp);
        tv.setTextColor(color);
        if (bold) {
            tv.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return tv;
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG_DARK);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        root.setPadding(pad, dp(28), pad, pad);

        root.addView(label("Phone Audio Bridge", 24, TEXT_MAIN, true));
        TextView sub = label("Wi-Fi Opus · Low-Latency Receiver", 13, TEXT_MUTED, false);
        sub.setPadding(0, dp(2), 0, dp(18));
        root.addView(sub);

        /* Status Card */
        LinearLayout statusCard = card();
        statusBadge = label("DISCONNECTED", 13, TEXT_MUTED, true);
        statusCard.addView(statusBadge);
        statsText = label("Ready to connect", 13, TEXT_MAIN, false);
        statsText.setPadding(0, dp(8), 0, 0);
        statsText.setLineSpacing(dp(3), 1.0f);
        statusCard.addView(statsText);
        root.addView(statusCard);

        /* Discovered Laptops Card */
        LinearLayout discCard = card();
        discCard.addView(label("Discovered Laptops (LAN)", 13, TEXT_MUTED, true));
        discoveredBox = new LinearLayout(this);
        discoveredBox.setOrientation(LinearLayout.VERTICAL);
        discoveredBox.setPadding(0, dp(8), 0, 0);
        discoveredBox.addView(label("Listening on UDP 19851…", 13, TEXT_MUTED, false));
        discCard.addView(discoveredBox);
        root.addView(discCard);

        /* Connection Settings Card */
        LinearLayout connCard = card();
        connCard.addView(label("Manual Host IP", 13, TEXT_MUTED, true));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, dp(12));

        hostInput = new EditText(this);
        hostInput.setHint("192.168.1.10");
        hostInput.setHintTextColor(TEXT_MUTED);
        hostInput.setTextColor(TEXT_MAIN);
        hostInput.setBackground(rounded(BG_DARK, 10));
        hostInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        hostInput.setSingleLine(true);
        hostInput.setText(prefs.getString(KEY_HOST, ""));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 2.2f);
        hlp.rightMargin = dp(8);
        hostInput.setLayoutParams(hlp);
        row.addView(hostInput);

        portInput = new EditText(this);
        portInput.setHint("19850");
        portInput.setHintTextColor(TEXT_MUTED);
        portInput.setTextColor(TEXT_MAIN);
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        portInput.setBackground(rounded(BG_DARK, 10));
        portInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        portInput.setSingleLine(true);
        portInput.setText(String.valueOf(prefs.getInt(KEY_PORT, 19850)));
        portInput.setLayoutParams(new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f));
        row.addView(portInput);
        connCard.addView(row);

        connCard.addView(label("Buffer Profile", 13, TEXT_MUTED, true));
        RadioGroup rg = new RadioGroup(this);
        rg.setOrientation(RadioGroup.VERTICAL);
        rg.setPadding(0, dp(4), 0, dp(12));

        rbLow = new RadioButton(this);
        rbLow.setText("Low Latency (~40 ms — video & calls)");
        rbLow.setTextColor(TEXT_MAIN);
        rbLow.setId(View.generateViewId());

        rbSmooth = new RadioButton(this);
        rbSmooth.setText("Smooth (~80 ms — music & weak Wi-Fi)");
        rbSmooth.setTextColor(TEXT_MAIN);
        rbSmooth.setId(View.generateViewId());

        rg.addView(rbLow);
        rg.addView(rbSmooth);
        if (prefs.getBoolean(KEY_SMOOTH, false)) {
            rbSmooth.setChecked(true);
        } else {
            rbLow.setChecked(true);
        }
        connCard.addView(rg);

        actionBtn = new Button(this);
        actionBtn.setText("CONNECT");
        actionBtn.setTextColor(Color.WHITE);
        actionBtn.setTypeface(Typeface.DEFAULT_BOLD);
        actionBtn.setBackground(rounded(ACCENT, 12));
        actionBtn.setGravity(Gravity.CENTER);
        actionBtn.setPadding(0, dp(14), 0, dp(14));
        actionBtn.setOnClickListener(new ConnectButtonListener(this));
        connCard.addView(actionBtn);
        root.addView(connCard);

        scroll.addView(root);
        return scroll;
    }

    private int parsePort(String s) {
        try {
            int p = Integer.parseInt(s);
            if (p >= 1 && p <= 65535) {
                return p;
            }
        } catch (NumberFormatException ignored) {
        }
        return 19850;
    }

    private void connectTo(String host, int port, boolean smooth) {
        if (host.isEmpty()) {
            statsText.setText("Enter laptop IP or tap a discovered device.");
            return;
        }
        prefs.edit()
                .putString(KEY_HOST, host)
                .putInt(KEY_PORT, port)
                .putBoolean(KEY_SMOOTH, smooth)
                .apply();

        Intent intent = new Intent(this, AudioBridgeService.class);
        intent.setAction(AudioBridgeService.ACTION_START);
        intent.putExtra(AudioBridgeService.EXTRA_HOST, host);
        intent.putExtra(AudioBridgeService.EXTRA_PORT, port);
        intent.putExtra(AudioBridgeService.EXTRA_SMOOTH, smooth);
        startForegroundService(intent);
        renderStatus();
    }

    private void sendStop() {
        Intent intent = new Intent(this, AudioBridgeService.class);
        intent.setAction(AudioBridgeService.ACTION_STOP);
        startService(intent);
        renderStatus();
    }

    private void renderStatus() {
        AudioBridgeService.Status st = AudioBridgeService.getSnapshot();
        if (!st.running) {
            statusBadge.setText("DISCONNECTED");
            statusBadge.setTextColor(TEXT_MUTED);
            actionBtn.setText("CONNECT");
            actionBtn.setBackground(rounded(ACCENT, 12));
            if (st.error != null && !st.error.isEmpty()) {
                statsText.setText("Error: " + st.error);
            } else if (st.rxFrames > 0) {
                statsText.setText(String.format(Locale.US,
                        "Last session: %d frames · %d lost · %d dropped",
                        st.rxFrames, st.lostFrames, st.droppedFrames));
            } else {
                statsText.setText("Ready to connect");
            }
            return;
        }

        actionBtn.setText("DISCONNECT");
        actionBtn.setBackground(rounded(DANGER, 12));

        if (!st.connected) {
            statusBadge.setText("CONNECTING…");
            statusBadge.setTextColor(WARN_AMBER);
            statsText.setText("Waiting for " + st.host + ":" + st.port);
            return;
        }

        if (st.idle) {
            statusBadge.setText("IDLE (SILENCE GATING)");
            statusBadge.setTextColor(WARN_AMBER);
        } else {
            statusBadge.setText("STREAMING");
            statusBadge.setTextColor(OK_GREEN);
        }

        long total = st.rxFrames + st.lostFrames;
        double lossPct = total > 0 ? (100.0 * st.lostFrames / total) : 0.0;
        statsText.setText(String.format(Locale.US,
                "Host: %s:%d (%s)\nBitrate: %.1f kbps · Loss: %.2f%%\nFrames: %d · Dropped: %d",
                st.host, st.port, st.smooth ? "Smooth" : "Low Latency",
                st.kbps, lossPct, st.rxFrames, st.droppedFrames));
    }

    private void rebuildDiscoveredUi() {
        discoveredBox.removeAllViews();
        if (discovered.isEmpty()) {
            discoveredBox.addView(label("Listening on UDP 19851…", 13, TEXT_MUTED, false));
            return;
        }
        for (Map.Entry<String, String> e : discovered.entrySet()) {
            final String key = e.getKey();
            final String[] parts = key.split(":");
            final String ip = parts[0];
            final int port = parts.length > 1 ? parsePort(parts[1]) : 19850;
            final String name = e.getValue();

            Button b = new Button(this);
            b.setText(name + "  (" + ip + ":" + port + ")");
            b.setAllCaps(false);
            b.setTextColor(TEXT_MAIN);
            b.setBackground(rounded(BG_DARK, 10));
            b.setPadding(dp(12), dp(10), dp(12), dp(10));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(8);
            b.setLayoutParams(lp);
            b.setOnClickListener(new DiscoveredClickListener(this, ip, port));
            discoveredBox.addView(b);
        }
    }

    private void startDiscovery() {
        if (discovering) {
            return;
        }
        discovering = true;
        discoveryThread = new Thread(new BeaconListenerRunnable(this), "BeaconListener");
        discoveryThread.start();
    }

    private void stopDiscovery() {
        discovering = false;
        Thread t = discoveryThread;
        discoveryThread = null;
        if (t != null) {
            t.interrupt();
        }
    }
}
