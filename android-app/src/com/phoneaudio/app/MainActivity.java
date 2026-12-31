package com.phoneaudio.app;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.transition.AutoTransition;
import android.transition.TransitionManager;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public final class MainActivity extends Activity {
    private static final String PREFS = "phone_audio_prefs";
    private static final String KEY_HOST = "host";
    private static final String KEY_PORT = "port";
    private static final String KEY_PIN = "pin";
    private static final String KEY_SMOOTH = "smooth";
    private static final String KEY_PROFILE = "profile";
    private static final int DISCOVERY_PORT = 19851;
    private static final long DISCOVERY_TTL_MS = 8000L;
    private static final int REQ_NOTIF = 101;

    private static final class Palette {
        final boolean dark;
        final int bg;
        final int surface;
        final int elevated;
        final int hairline;
        final int textPrimary;
        final int textSecondary;
        final int textMuted;
        final int primaryBg;
        final int primaryText;
        final int accent;
        final int live;
        final int danger;
        final int ripple;

        Palette(boolean dark) {
            this.dark = dark;
            if (dark) {
                /* Matte Graphite Studio */
                bg = Color.parseColor("#111113");
                surface = Color.parseColor("#18181B");
                elevated = Color.parseColor("#27272A");
                hairline = Color.parseColor("#2A2A2F");
                textPrimary = Color.parseColor("#F4F4F5");
                textSecondary = Color.parseColor("#A1A1AA");
                textMuted = Color.parseColor("#71717A");
                primaryBg = Color.parseColor("#F4F4F5");
                primaryText = Color.parseColor("#111113");
                accent = Color.parseColor("#E59500");
                live = Color.parseColor("#34C759");
                danger = Color.parseColor("#DC2626");
                ripple = Color.parseColor("#33FFFFFF");
            } else {
                /* Warm Paper / Braun Hardware */
                bg = Color.parseColor("#F5F4F0");
                surface = Color.parseColor("#ECEAE3");
                elevated = Color.parseColor("#FFFFFF");
                hairline = Color.parseColor("#DDDAD0");
                textPrimary = Color.parseColor("#18181B");
                textSecondary = Color.parseColor("#52525B");
                textMuted = Color.parseColor("#71717A");
                primaryBg = Color.parseColor("#18181B");
                primaryText = Color.parseColor("#F5F4F0");
                accent = Color.parseColor("#D9480F");
                live = Color.parseColor("#15803D");
                danger = Color.parseColor("#B91C1C");
                ripple = Color.parseColor("#1F000000");
            }
        }
    }

    private static final class ScrollToFocusRunnable implements Runnable {
        private final ScrollView scroll;
        private final View target;
        private final int imeBottom;

        ScrollToFocusRunnable(ScrollView scroll, View target, int imeBottom) {
            this.scroll = scroll;
            this.target = target;
            this.imeBottom = imeBottom;
        }

        @Override
        public void run() {
            int visibleH = Math.max(1, scroll.getHeight() - imeBottom);
            int pad = Math.round(24f * scroll.getResources().getDisplayMetrics().density);
            if (target != null) {
                int y = target.getBottom();
                View p = (View) target.getParent();
                while (p != null && p != scroll) {
                    y += p.getTop();
                    if (!(p.getParent() instanceof View)) {
                        break;
                    }
                    p = (View) p.getParent();
                }
                scroll.smoothScrollTo(0, Math.max(0, y - visibleH + pad));
            } else {
                scroll.fullScroll(View.FOCUS_DOWN);
            }
        }
    }

    private static final class InsetsListener implements View.OnApplyWindowInsetsListener {
        private final MainActivity activity;

        InsetsListener(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        @SuppressWarnings("deprecation")
        public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
            int top;
            int bottom;
            int left;
            int right;
            int imeBottom = 0;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                Insets ime = insets.getInsets(WindowInsets.Type.ime());
                top = bars.top;
                imeBottom = ime.bottom;
                bottom = Math.max(bars.bottom, ime.bottom);
                left = bars.left;
                right = bars.right;
            } else {
                top = insets.getSystemWindowInsetTop();
                bottom = insets.getSystemWindowInsetBottom();
                left = insets.getSystemWindowInsetLeft();
                right = insets.getSystemWindowInsetRight();
            }
            int p = activity.dp(20);
            activity.rootLayout.setPadding(p + left, p + top, p + right, p + bottom);
            if (imeBottom > 0 && activity.scrollView != null) {
                View focused = activity.getCurrentFocus();
                activity.scrollView.post(new ScrollToFocusRunnable(activity.scrollView, focused, imeBottom));
            }
            return insets;
        }
    }

    private static final class StatusPoller implements Runnable {
        private final MainActivity activity;

        StatusPoller(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void run() {
            activity.renderStatus();
            activity.uiHandler.postDelayed(this, 400L);
        }
    }

    private static final class ConnectClickListener implements View.OnClickListener {
        private final MainActivity activity;

        ConnectClickListener(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void onClick(View v) {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            AudioBridgeService.Status st = AudioBridgeService.getSnapshot();
            if (st.running) {
                activity.sendStop();
            } else {
                String host = activity.hostInput.getText().toString().trim();
                int port = activity.parsePort(activity.portInput.getText().toString().trim());
                int profile = activity.profileSwitch.getSelectedIndex();
                activity.connectTo(host, port, profile);
            }
        }
    }

    private static final class MuteClickListener implements View.OnClickListener {
        private final MainActivity activity;

        MuteClickListener(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void onClick(View v) {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            Intent intent = new Intent(activity, AudioBridgeService.class);
            intent.setAction(AudioBridgeService.ACTION_TOGGLE_MUTE);
            activity.startService(intent);
            activity.renderStatus();
        }
    }

    private static final class ManualToggleListener implements View.OnClickListener {
        private final MainActivity activity;

        ManualToggleListener(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void onClick(View v) {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            activity.beginTransition();
            activity.manualExpanded = !activity.manualExpanded;
            activity.manualPanel.setVisibility(activity.manualExpanded ? View.VISIBLE : View.GONE);
            activity.manualHeader.setText(activity.manualExpanded
                    ? "Manual connection  \u25BE" : "Manual connection  \u203A");
        }
    }

    private static final class ProfileListener implements SegmentedSwitchView.OnSelectionChangedListener {
        private final MainActivity activity;

        ProfileListener(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void onSelectionChanged(int index) {
            boolean smooth = (index == AudioBridgeService.PROFILE_SMOOTH);
            activity.prefs.edit()
                    .putInt(KEY_PROFILE, index)
                    .putBoolean(KEY_SMOOTH, smooth)
                    .apply();
            AudioBridgeService.Status st = AudioBridgeService.getSnapshot();
            if (st.running && !st.host.isEmpty()) {
                Intent intent = new Intent(activity, AudioBridgeService.class);
                intent.setAction(AudioBridgeService.ACTION_PROFILE);
                intent.putExtra(AudioBridgeService.EXTRA_PROFILE, index);
                intent.putExtra(AudioBridgeService.EXTRA_SMOOTH, smooth);
                activity.startService(intent);
            } else {
                activity.renderStatus();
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
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            activity.hostInput.setText(ip);
            activity.portInput.setText(String.valueOf(port));
            activity.connectTo(ip, port, activity.profileSwitch.getSelectedIndex());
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
            activity.discoveredSeenMs.put(key, Long.valueOf(SystemClock.elapsedRealtime()));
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

    private static final class BatteryHintClickListener implements View.OnClickListener {
        private final MainActivity activity;

        BatteryHintClickListener(MainActivity activity) {
            this.activity = activity;
        }

        @Override
        public void onClick(View v) {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            try {
                Intent intent = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
                activity.startActivity(intent);
            } catch (Exception ignored) {
            }
        }
    }

    private SharedPreferences prefs;
    private Palette palette;
    private ScrollView scrollView;
    private LinearLayout rootLayout;
    private View statusDot;
    private TextView statusLabel;
    private TextView hostSubtitle;
    private StereoMeterView meterView;
    private TextView valBitrate;
    private TextView valLoss;
    private TextView valBuffer;
    private Button actionBtn;
    private Button muteBtn;
    private SegmentedSwitchView profileSwitch;
    private TextView batteryHint;
    private LinearLayout discoveredBox;
    private TextView manualHeader;
    private LinearLayout manualPanel;
    private EditText hostInput;
    private EditText portInput;
    private EditText pinInput;
    private boolean manualExpanded = false;
    private boolean resumed = false;
    private boolean lastRunningState = false;
    private int lastActionVisual = -1; /* 0=connect, 1=disconnect */
    private int lastMuteVisual = -1;   /* 0=normal, 1=muted */
    private int lastDotColor = 0;
    private String lastHandledError = "";
    private WifiManager.MulticastLock multicastLock;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Map<String, String> discovered = new LinkedHashMap<String, String>();
    private final Map<String, Long> discoveredSeenMs = new LinkedHashMap<String, Long>();
    private final Runnable statusPoller = new StatusPoller(this);
    private volatile boolean discovering = false;
    private Thread discoveryThread;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        int night = getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        palette = new Palette(night == Configuration.UI_MODE_NIGHT_YES);

        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            }
        }

        String savedHost = prefs.getString(KEY_HOST, "");
        String savedPin = prefs.getString(KEY_PIN, "");
        lastRunningState = AudioBridgeService.getSnapshot().running;
        manualExpanded = savedHost.isEmpty() || savedPin.isEmpty();

        setContentView(buildUi(savedHost, savedPin));
        configureSystemBars();
        renderStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        AudioBridgeService.setMetersActive(true);
        updateBatteryHint();
        AudioBridgeService.Status st = AudioBridgeService.getSnapshot();
        if (!st.running || !st.connected) {
            startDiscovery();
        }
        meterView.wake();
        uiHandler.post(statusPoller);
    }

    @Override
    protected void onPause() {
        resumed = false;
        AudioBridgeService.setMetersActive(false);
        uiHandler.removeCallbacks(statusPoller);
        stopDiscovery();
        super.onPause();
    }

    @SuppressWarnings("deprecation")
    private void configureSystemBars() {
        Window window = getWindow();
        window.getDecorView();
        window.setStatusBarColor(palette.bg);
        window.setNavigationBarColor(palette.bg);
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
            WindowInsetsController ctrl = window.getInsetsController();
            if (ctrl != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                ctrl.setSystemBarsAppearance(palette.dark ? 0 : mask, mask);
            }
        } else if (!palette.dark) {
            View decor = window.getDecorView();
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable boxDrawable(int fill, int stroke, int radiusDp) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(fill);
        gd.setCornerRadius(dp(radiusDp));
        if (stroke != 0) {
            gd.setStroke(Math.max(1, dp(1)), stroke);
        }
        return gd;
    }

    private RippleDrawable rippleBox(int fill, int stroke, int radiusDp) {
        GradientDrawable content = boxDrawable(fill, stroke, radiusDp);
        GradientDrawable mask = boxDrawable(Color.WHITE, 0, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(palette.ripple), content, mask);
    }

    private TextView text(String s, int sizeSp, int color, boolean mono) {
        TextView tv = new TextView(this);
        tv.setText(s);
        tv.setTextSize(sizeSp);
        tv.setTextColor(color);
        if (mono) {
            tv.setTypeface(Typeface.MONOSPACE);
            tv.setFontFeatureSettings("tnum");
        }
        return tv;
    }

    private LinearLayout metricCell(String title, TextView valueView) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView lbl = text(title, 11, palette.textMuted, false);
        lbl.setPadding(0, 0, 0, dp(2));
        cell.addView(lbl);
        cell.addView(valueView);
        return cell;
    }

    private View hairline() {
        View v = new View(this);
        v.setBackgroundColor(palette.hairline);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        v.setLayoutParams(lp);
        return v;
    }

    private void beginTransition() {
        AutoTransition tr = new AutoTransition();
        tr.setDuration(180L);
        tr.setInterpolator(new DecelerateInterpolator());
        TransitionManager.beginDelayedTransition(rootLayout, tr);
    }

    private View buildUi(String savedHost, String savedPin) {
        scrollView = new ScrollView(this);
        scrollView.setBackgroundColor(palette.bg);
        scrollView.setFillViewport(true);

        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        int p = dp(20);
        rootLayout.setPadding(p, p, p, p);
        scrollView.setOnApplyWindowInsetsListener(new InsetsListener(this));

        /* 1. Header */
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams headerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        headerLp.bottomMargin = dp(20);
        header.setLayoutParams(headerLp);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView title = text("Phone Audio Bridge", 20, palette.textPrimary, false);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        titleCol.addView(title);
        hostSubtitle = text("48 kHz stereo · Opus", 12, palette.textMuted, true);
        hostSubtitle.setPadding(0, dp(2), 0, 0);
        titleCol.addView(hostSubtitle);
        header.addView(titleCol);

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        pill.setBackground(boxDrawable(palette.surface, palette.hairline, 20));
        pill.setPadding(dp(10), dp(6), dp(12), dp(6));

        statusDot = new View(this);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(8);
        statusDot.setLayoutParams(dotLp);
        statusDot.setBackground(boxDrawable(palette.textMuted, 0, 4));
        pill.addView(statusDot);

        statusLabel = text("Disconnected", 12, palette.textSecondary, false);
        pill.addView(statusLabel);
        header.addView(pill);
        rootLayout.addView(header);

        /* 2. Hero Instrument (Stereo Meter + Tabular Telemetry) */
        LinearLayout instrument = new LinearLayout(this);
        instrument.setOrientation(LinearLayout.VERTICAL);
        instrument.setBackground(boxDrawable(palette.surface, palette.hairline, 16));
        instrument.setPadding(dp(16), dp(16), dp(16), dp(16));
        LinearLayout.LayoutParams instLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        instLp.bottomMargin = dp(16);
        instrument.setLayoutParams(instLp);

        meterView = new StereoMeterView(this);
        meterView.applyColors(
                palette.bg,
                palette.accent,
                palette.danger,
                palette.textPrimary,
                palette.textMuted,
                palette.hairline);
        instrument.addView(meterView);

        View div = hairline();
        ((LinearLayout.LayoutParams) div.getLayoutParams()).topMargin = dp(12);
        ((LinearLayout.LayoutParams) div.getLayoutParams()).bottomMargin = dp(12);
        instrument.addView(div);

        LinearLayout metricsRow = new LinearLayout(this);
        metricsRow.setOrientation(LinearLayout.HORIZONTAL);
        valBitrate = text("—", 15, palette.textPrimary, true);
        valLoss = text("—", 15, palette.textPrimary, true);
        valBuffer = text("40 ms", 15, palette.textPrimary, true);
        metricsRow.addView(metricCell("Bitrate", valBitrate));
        metricsRow.addView(metricCell("Loss", valLoss));
        metricsRow.addView(metricCell("Buffer", valBuffer));
        instrument.addView(metricsRow);
        rootLayout.addView(instrument);

        /* 3. Primary Action + Quick Mute */
        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.bottomMargin = dp(16);
        actions.setLayoutParams(actLp);

        actionBtn = new Button(this);
        actionBtn.setText("Connect");
        actionBtn.setAllCaps(false);
        actionBtn.setTextSize(15);
        actionBtn.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        actionBtn.setTextColor(palette.primaryText);
        actionBtn.setBackground(rippleBox(palette.primaryBg, 0, 12));
        actionBtn.setStateListAnimator(null);
        actionBtn.setLayoutParams(new LinearLayout.LayoutParams(0, dp(52), 1f));
        actionBtn.setOnClickListener(new ConnectClickListener(this));
        actions.addView(actionBtn);

        muteBtn = new Button(this);
        muteBtn.setText("Mute");
        muteBtn.setAllCaps(false);
        muteBtn.setTextSize(14);
        muteBtn.setTextColor(palette.textPrimary);
        muteBtn.setBackground(rippleBox(palette.surface, palette.hairline, 12));
        muteBtn.setStateListAnimator(null);
        LinearLayout.LayoutParams muteLp = new LinearLayout.LayoutParams(dp(96), dp(52));
        muteLp.leftMargin = dp(8);
        muteBtn.setLayoutParams(muteLp);
        muteBtn.setVisibility(lastRunningState ? View.VISIBLE : View.GONE);
        muteBtn.setOnClickListener(new MuteClickListener(this));
        actions.addView(muteBtn);
        rootLayout.addView(actions);

        /* 4. Buffer Profile Segmented Switch */
        TextView profileTitle = text("Buffer profile", 12, palette.textMuted, false);
        profileTitle.setPadding(dp(2), 0, 0, dp(8));
        rootLayout.addView(profileTitle);

        profileSwitch = new SegmentedSwitchView(this);
        profileSwitch.setLabels(new String[]{"Low · 40ms", "Smooth · 80ms", "Safe · 360ms"});
        profileSwitch.applyColors(
                palette.surface,
                palette.hairline,
                palette.elevated,
                palette.textPrimary,
                palette.textMuted);
        int savedProfile = prefs.contains(KEY_PROFILE)
                ? prefs.getInt(KEY_PROFILE, AudioBridgeService.PROFILE_LOW)
                : (prefs.getBoolean(KEY_SMOOTH, false) ? AudioBridgeService.PROFILE_SMOOTH : AudioBridgeService.PROFILE_LOW);
        profileSwitch.setSelectedIndex(savedProfile, false);
        profileSwitch.setOnSelectionChangedListener(new ProfileListener(this));
        LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        swLp.bottomMargin = dp(12);
        profileSwitch.setLayoutParams(swLp);
        rootLayout.addView(profileSwitch);

        batteryHint = text("Battery: Restricted · Tap to allow background audio", 12, palette.accent, false);
        batteryHint.setBackground(rippleBox(palette.surface, palette.hairline, 10));
        batteryHint.setPadding(dp(12), dp(10), dp(12), dp(10));
        batteryHint.setClickable(true);
        batteryHint.setOnClickListener(new BatteryHintClickListener(this));
        LinearLayout.LayoutParams bhLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bhLp.bottomMargin = dp(16);
        batteryHint.setLayoutParams(bhLp);
        batteryHint.setVisibility(View.GONE);
        rootLayout.addView(batteryHint);
        updateBatteryHint();

        /* 5. Discovered Laptops (LAN) */
        TextView discTitle = text("On this network", 12, palette.textMuted, false);
        discTitle.setPadding(dp(2), 0, 0, dp(8));
        rootLayout.addView(discTitle);

        discoveredBox = new LinearLayout(this);
        discoveredBox.setOrientation(LinearLayout.VERTICAL);
        discoveredBox.setBackground(boxDrawable(palette.surface, palette.hairline, 14));
        LinearLayout.LayoutParams dbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dbLp.bottomMargin = dp(16);
        discoveredBox.setLayoutParams(dbLp);
        rebuildDiscoveredUi();
        rootLayout.addView(discoveredBox);

        /* 6. Collapsible Manual Connection */
        manualHeader = text(manualExpanded ? "Manual connection  \u25BE" : "Manual connection  \u203A",
                13, palette.textSecondary, false);
        manualHeader.setBackground(rippleBox(Color.TRANSPARENT, 0, 10));
        manualHeader.setPadding(dp(4), dp(12), dp(4), dp(12));
        manualHeader.setClickable(true);
        manualHeader.setOnClickListener(new ManualToggleListener(this));
        rootLayout.addView(manualHeader);

        manualPanel = new LinearLayout(this);
        manualPanel.setOrientation(LinearLayout.VERTICAL);
        manualPanel.setPadding(0, dp(4), 0, dp(12));
        manualPanel.setVisibility(manualExpanded ? View.VISIBLE : View.GONE);

        LinearLayout addrRow = new LinearLayout(this);
        addrRow.setOrientation(LinearLayout.HORIZONTAL);

        hostInput = new EditText(this);
        hostInput.setHint("192.168.1.10");
        hostInput.setHintTextColor(palette.textMuted);
        hostInput.setTextColor(palette.textPrimary);
        hostInput.setTypeface(Typeface.MONOSPACE);
        hostInput.setTextSize(14);
        hostInput.setBackground(boxDrawable(palette.surface, palette.hairline, 12));
        hostInput.setPadding(dp(12), dp(12), dp(12), dp(12));
        hostInput.setSingleLine(true);
        hostInput.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        hostInput.setText(savedHost);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                0, dp(48), 2.2f);
        hlp.rightMargin = dp(8);
        hostInput.setLayoutParams(hlp);
        addrRow.addView(hostInput);

        portInput = new EditText(this);
        portInput.setHint("19850");
        portInput.setHintTextColor(palette.textMuted);
        portInput.setTextColor(palette.textPrimary);
        portInput.setTypeface(Typeface.MONOSPACE);
        portInput.setTextSize(14);
        portInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        portInput.setBackground(boxDrawable(palette.surface, palette.hairline, 12));
        portInput.setPadding(dp(12), dp(12), dp(12), dp(12));
        portInput.setSingleLine(true);
        portInput.setImeOptions(EditorInfo.IME_ACTION_NEXT);
        portInput.setText(String.valueOf(prefs.getInt(KEY_PORT, 19850)));
        portInput.setLayoutParams(new LinearLayout.LayoutParams(0, dp(48), 1f));
        addrRow.addView(portInput);
        manualPanel.addView(addrRow);

        pinInput = new EditText(this);
        pinInput.setHint("PIN (6 digits from laptop)");
        pinInput.setHintTextColor(palette.textMuted);
        pinInput.setTextColor(palette.textPrimary);
        pinInput.setTypeface(Typeface.MONOSPACE);
        pinInput.setTextSize(14);
        pinInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        pinInput.setBackground(boxDrawable(palette.surface, palette.hairline, 12));
        pinInput.setPadding(dp(12), dp(12), dp(12), dp(12));
        pinInput.setSingleLine(true);
        pinInput.setImeOptions(EditorInfo.IME_ACTION_DONE);
        pinInput.setText(savedPin);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        plp.topMargin = dp(8);
        pinInput.setLayoutParams(plp);
        manualPanel.addView(pinInput);
        rootLayout.addView(manualPanel);

        scrollView.addView(rootLayout);
        return scrollView;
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

    private void connectTo(String host, int port, int profile) {
        String pin = pinInput.getText().toString().trim();
        if (host.isEmpty()) {
            beginTransition();
            manualExpanded = true;
            manualPanel.setVisibility(View.VISIBLE);
            manualHeader.setText("Manual connection  \u25BE");
            hostInput.requestFocus();
            return;
        }
        if (pin.isEmpty()) {
            beginTransition();
            manualExpanded = true;
            manualPanel.setVisibility(View.VISIBLE);
            manualHeader.setText("Manual connection  \u25BE");
            pinInput.requestFocus();
            hostSubtitle.setText("Enter 6-digit PIN from laptop");
            return;
        }
        boolean smooth = (profile == AudioBridgeService.PROFILE_SMOOTH);
        lastHandledError = "";
        prefs.edit()
                .putString(KEY_HOST, host)
                .putInt(KEY_PORT, port)
                .putString(KEY_PIN, pin)
                .putInt(KEY_PROFILE, profile)
                .putBoolean(KEY_SMOOTH, smooth)
                .apply();

        Intent intent = new Intent(this, AudioBridgeService.class);
        intent.setAction(AudioBridgeService.ACTION_START);
        intent.putExtra(AudioBridgeService.EXTRA_HOST, host);
        intent.putExtra(AudioBridgeService.EXTRA_PORT, port);
        intent.putExtra(AudioBridgeService.EXTRA_PIN, pin);
        intent.putExtra(AudioBridgeService.EXTRA_PROFILE, profile);
        intent.putExtra(AudioBridgeService.EXTRA_SMOOTH, smooth);
        startForegroundService(intent);
        meterView.wake();
        renderStatus();
    }

    private void sendStop() {
        Intent intent = new Intent(this, AudioBridgeService.class);
        intent.setAction(AudioBridgeService.ACTION_STOP);
        startService(intent);
        renderStatus();
    }

    private void setDotColor(int color) {
        if (lastDotColor != color) {
            lastDotColor = color;
            statusDot.setBackground(boxDrawable(color, 0, 4));
        }
    }

    private void pruneStaleDiscovered() {
        if (discoveredSeenMs.isEmpty()) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        boolean removed = false;
        Iterator<Map.Entry<String, Long>> it = discoveredSeenMs.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> entry = it.next();
            if (now - entry.getValue().longValue() > DISCOVERY_TTL_MS) {
                discovered.remove(entry.getKey());
                it.remove();
                removed = true;
            }
        }
        if (removed) {
            rebuildDiscoveredUi();
        }
    }

    private void updateBatteryHint() {
        if (batteryHint == null) {
            return;
        }
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        boolean unrestricted = (pm == null) || pm.isIgnoringBatteryOptimizations(getPackageName());
        batteryHint.setVisibility(unrestricted ? View.GONE : View.VISIBLE);
    }

    private void renderStatus() {
        pruneStaleDiscovered();
        AudioBridgeService.Status st = AudioBridgeService.getSnapshot();
        if (st.running && st.connected) {
            stopDiscovery();
        } else if (resumed) {
            startDiscovery();
        }
        int selectedProfile = st.running ? st.profile : profileSwitch.getSelectedIndex();
        if (st.running && st.connected && !st.idle) {
            valBuffer.setText(st.effectiveBufferMs + (st.cushion ? " ms*" : " ms"));
        } else {
            valBuffer.setText(selectedProfile == AudioBridgeService.PROFILE_SAFE ? "360 ms"
                    : selectedProfile == AudioBridgeService.PROFILE_SMOOTH ? "80–120 ms"
                    : "40 ms");
        }

        if (st.running != lastRunningState) {
            beginTransition();
            lastRunningState = st.running;
            muteBtn.setVisibility(st.running ? View.VISIBLE : View.GONE);
        }

        if (!st.running) {
            setDotColor(palette.textMuted);
            statusLabel.setText("Disconnected");
            statusLabel.setTextColor(palette.textSecondary);
            if (lastActionVisual != 0) {
                lastActionVisual = 0;
                actionBtn.setText("Connect");
                actionBtn.setTextColor(palette.primaryText);
                actionBtn.setBackground(rippleBox(palette.primaryBg, 0, 12));
            }
            valBitrate.setText("—");
            valLoss.setText("—");
            if (st.error != null && !st.error.isEmpty()) {
                boolean calmReason = "Host disconnected".equals(st.error)
                        || "Connection lost".equals(st.error)
                        || "Host unreachable".equals(st.error);
                hostSubtitle.setText(calmReason ? st.error : ("Error · " + st.error));
                if (!st.error.equals(lastHandledError) && st.error.contains("PIN")) {
                    lastHandledError = st.error;
                    beginTransition();
                    manualExpanded = true;
                    manualPanel.setVisibility(View.VISIBLE);
                    manualHeader.setText("Manual connection  \u25BE");
                    pinInput.requestFocus();
                }
            } else {
                hostSubtitle.setText("48 kHz stereo · Opus");
            }
            return;
        }

        if (lastActionVisual != 1) {
            lastActionVisual = 1;
            actionBtn.setText("Disconnect");
            actionBtn.setTextColor(Color.WHITE);
            actionBtn.setBackground(rippleBox(palette.danger, 0, 12));
        }
        hostSubtitle.setText(st.host + ":" + st.port);

        int wantMuteVis = st.muted ? 1 : 0;
        if (lastMuteVisual != wantMuteVis) {
            lastMuteVisual = wantMuteVis;
            if (st.muted) {
                muteBtn.setText("Unmute");
                muteBtn.setTextColor(palette.accent);
                muteBtn.setBackground(rippleBox(palette.surface, palette.accent, 12));
            } else {
                muteBtn.setText("Mute");
                muteBtn.setTextColor(palette.textPrimary);
                muteBtn.setBackground(rippleBox(palette.surface, palette.hairline, 12));
            }
        }

        if (!st.connected) {
            setDotColor(palette.accent);
            statusLabel.setText("Reconnecting".equals(st.error) ? st.error : "Connecting");
            statusLabel.setTextColor(palette.accent);
            valBitrate.setText("—");
            valLoss.setText("—");
            return;
        }

        if (st.muted) {
            setDotColor(palette.accent);
            statusLabel.setText("Muted");
            statusLabel.setTextColor(palette.accent);
        } else if (st.idle) {
            setDotColor(palette.accent);
            statusLabel.setText("Idle · silence");
            statusLabel.setTextColor(palette.textSecondary);
        } else {
            setDotColor(palette.live);
            statusLabel.setText("Streaming");
            statusLabel.setTextColor(palette.textPrimary);
            meterView.wake();
        }

        long total = st.rxFrames + st.lostFrames;
        double lossPct = total > 0 ? (100.0 * st.lostFrames / total) : 0.0;
        valBitrate.setText(String.format(Locale.US, "%.0f kbps", st.kbps));
        valLoss.setText(String.format(Locale.US, "%.1f%%", lossPct));
    }

    private void rebuildDiscoveredUi() {
        if (rootLayout != null) {
            beginTransition();
        }
        discoveredBox.removeAllViews();
        if (discovered.isEmpty()) {
            TextView empty = text("Listening for laptops on UDP 19851", 13, palette.textMuted, false);
            empty.setPadding(dp(16), dp(14), dp(16), dp(14));
            discoveredBox.addView(empty);
            return;
        }

        int i = 0;
        int count = discovered.size();
        for (Map.Entry<String, String> e : discovered.entrySet()) {
            String key = e.getKey();
            String[] parts = key.split(":");
            String ip = parts[0];
            int port = parts.length > 1 ? parsePort(parts[1]) : 19850;
            String name = e.getValue();

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(dp(56));
            row.setPadding(dp(16), dp(12), dp(16), dp(12));
            row.setBackground(rippleBox(Color.TRANSPARENT, 0, 12));
            row.setClickable(true);
            row.setOnClickListener(new DiscoveredClickListener(this, ip, port));

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            col.addView(text(name, 14, palette.textPrimary, false));
            TextView meta = text(ip + ":" + port, 12, palette.textMuted, true);
            meta.setPadding(0, dp(2), 0, 0);
            col.addView(meta);
            row.addView(col);

            TextView action = text("Connect", 13, palette.accent, false);
            row.addView(action);

            discoveredBox.addView(row);
            if (++i < count) {
                discoveredBox.addView(hairline());
            }
        }
    }

    private void startDiscovery() {
        if (discovering) {
            return;
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null && multicastLock == null) {
            multicastLock = wm.createMulticastLock("PhoneAudioBridge::Discovery");
            multicastLock.setReferenceCounted(false);
        }
        if (multicastLock != null && !multicastLock.isHeld()) {
            try {
                multicastLock.acquire();
            } catch (SecurityException ignored) {
            }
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
        if (multicastLock != null && multicastLock.isHeld()) {
            multicastLock.release();
        }
    }
}
