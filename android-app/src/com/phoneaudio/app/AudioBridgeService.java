package com.phoneaudio.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRouting;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.PlaybackParams;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import com.phoneaudio.app.SessionWorker.Stop;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;

public final class AudioBridgeService extends Service {
    public static final String ACTION_START = "com.phoneaudio.app.START";
    public static final String ACTION_PROFILE = "com.phoneaudio.app.PROFILE";
    public static final String ACTION_STOP = "com.phoneaudio.app.STOP";
    public static final String ACTION_TOGGLE_MUTE = "com.phoneaudio.app.TOGGLE_MUTE";
    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_SMOOTH = "smooth";
    public static final String EXTRA_PROFILE = "profile";
    public static final String EXTRA_PIN = "pin";

    public static final int PROFILE_LOW = 0;
    public static final int PROFILE_SMOOTH = 1;
    public static final int PROFILE_SAFE = 2;

    private static final String TAG = "PhoneAudioBridge";
    private static final String CHANNEL_ID = "phone_audio_channel";
    private static final int NOTIF_ID = 1001;

    private static final int MAGIC = 0x5042;
    private static final int VERSION = 2;
    private static final int HEADER_BYTES = 16;
    private static final int MAX_PAYLOAD = 4096;
    private static final int FLAG_OPUS = 0x01;
    private static final int FLAG_KEEPALIVE = 0x02;
    private static final int FLAG_SILENCE_START = 0x04;

    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 2;
    private static final int FRAME_PCM_SAMPLES = SAMPLE_RATE / 50;
    private static final int PCM_BYTES_PER_FRAME = CHANNELS * Short.BYTES;
    private static final int MAX_TRACK_PACKET_FRAMES = 20;
    private static final int SMOOTH_MAX_TRACK_FRAMES = 6;
    private static final int SAFE_TRACK_FRAMES = 4;
    private static final int LOW_MAX_QUEUE_FRAMES = 12;
    private static final int CUSHION_QUEUE_TARGET = 14; /* 280 ms queue + 80 ms track = 360 ms */
    private static final int CUSHION_MAX_FRAMES = 26;   /* 520 ms burst headroom (fits 32-slot ring) */
    private static final long CUSHION_GAP_TRIGGER_MS = 120L;
    private static final long CUSHION_STABLE_OFF_MS = 4000L;
    private static final long CUSHION_STABLE_ON_MS = 1500L;
    private static final float ELASTIC_DRAIN_SPEED = 1.03f;
    private static final int FADE_SAMPLES = 384;        /* 8 ms @ 48 kHz stereo */
    private static final int FRAME_PCM_BYTES = FRAME_PCM_SAMPLES * PCM_BYTES_PER_FRAME; /* 20 ms * 48 kHz * 2 ch * 2 B */
    private static final long CONNECT_TIMEOUT_MS = 6000L;
    private static final long AUTO_IDLE_MS = 600L;
    private static final long WIFI_LOCK_RELEASE_MS = 10000L;
    private static final int TIMEOUT_ACTIVE_MS = 10;
    private static final int TIMEOUT_FLUSH_MS = 2;
    private static final int TIMEOUT_IDLE_MS = 250;
    private static final int TIMEOUT_DRAIN_MS = 1;
    private static final int MAX_BURST_DRAIN = 24;
    private static final long UPLINK_TICKLE_NS = 30_000_000L;
    private static final long HEALTH_LOG_MS = 5000L;


    public static final class Status {
        public final boolean running;
        public final boolean connected;
        public final boolean idle;
        public final boolean muted;
        public final String host;
        public final int port;
        public final boolean smooth;
        public final int profile;
        public final int effectiveBufferMs;
        public final boolean cushion;
        public final long rxFrames;
        public final long lostFrames;
        public final long droppedFrames;
        public final double kbps;
        public final String error;

        Status(boolean running, boolean connected, boolean idle, boolean muted,
               String host, int port, int profile, int effectiveBufferMs, boolean cushion,
               long rxFrames, long lostFrames, long droppedFrames, double kbps, String error) {
            this.running = running;
            this.connected = connected;
            this.idle = idle;
            this.muted = muted;
            this.host = host;
            this.port = port;
            this.profile = profile;
            this.smooth = (profile == PROFILE_SMOOTH);
            this.effectiveBufferMs = effectiveBufferMs;
            this.cushion = cushion;
            this.rxFrames = rxFrames;
            this.lostFrames = lostFrames;
            this.droppedFrames = droppedFrames;
            this.kbps = kbps;
            this.error = error;
        }
    }

    private static int clampProfile(int profile) {
        if (profile == PROFILE_SMOOTH) return PROFILE_SMOOTH;
        if (profile == PROFILE_SAFE) return PROFILE_SAFE;
        return PROFILE_LOW;
    }

    private static int readProfileExtra(Intent intent) {
        if (intent.hasExtra(EXTRA_PROFILE)) {
            return clampProfile(intent.getIntExtra(EXTRA_PROFILE, PROFILE_LOW));
        }
        return intent.getBooleanExtra(EXTRA_SMOOTH, false) ? PROFILE_SMOOTH : PROFILE_LOW;
    }

    private static String profileLabel(int profile) {
        if (profile == PROFILE_SAFE) return "Safe";
        if (profile == PROFILE_SMOOTH) return "Smooth";
        return "Low latency";
    }

    private static int baseBufferMs(int profile) {
        if (profile == PROFILE_SAFE) return 360;
        if (profile == PROFILE_SMOOTH) return 80;
        return 40;
    }

    private static volatile Status sStatus = new Status(
            false, false, false, false, "", 19850, PROFILE_LOW, 40, false, 0, 0, 0, 0.0, "");
    private static final class Meters {
        volatile float left;
        volatile float right;
    }
    private static volatile Meters meters = new Meters();
    private static volatile boolean sMetersActive = false;

    public static Status getSnapshot() {
        return sStatus;
    }

    public static void setMetersActive(boolean active) {
        sMetersActive = active;
        if (!active) {
            meters.left = 0f;
            meters.right = 0f;
        }
    }

    public static float getLevelL() {
        return meters.left;
    }

    public static float getLevelR() {
        return meters.right;
    }

    // Only the main looper publishes status and changes shared service resources.
    private final Handler main = new Handler(Looper.getMainLooper());
    private Playback active;
    private String lastNotifText = "";
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private NoisyReceiver noisyReceiver;
    private ScreenReceiver screenReceiver;
    private volatile boolean screenInteractive = true;

    private static final class ScreenReceiver extends BroadcastReceiver {
        private final AudioBridgeService service;

        ScreenReceiver(AudioBridgeService service) {
            this.service = service;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                service.screenInteractive = false;
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                service.screenInteractive = true;
            }
        }
    }

    private static final class NoisyReceiver extends BroadcastReceiver {
        private final AudioBridgeService service;

        NoisyReceiver(AudioBridgeService service) {
            this.service = service;
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent != null && AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                if (service.active != null && !service.active.muted) {
                    service.active.muted = true;
                    meters.left = 0f;
                    meters.right = 0f;
                    Status prev = sStatus;
                    sStatus = new Status(prev.running, prev.connected, prev.idle, true,
                            prev.host, prev.port, prev.profile, prev.effectiveBufferMs, prev.cushion,
                            prev.rxFrames, prev.lostFrames, prev.droppedFrames, prev.kbps, prev.error);
                    service.updateNotification("Muted (headset unplugged)");
                }
            }
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || ACTION_STOP.equals(intent.getAction())) {
            stopBridge(Stop.USER);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf(startId);
            return START_NOT_STICKY;
        }

        if (ACTION_PROFILE.equals(intent.getAction()) || ACTION_TOGGLE_MUTE.equals(intent.getAction())) {
            if (active == null) {
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            active.startId = startId;
            if (ACTION_PROFILE.equals(intent.getAction())) {
                int nextProfile = readProfileExtra(intent);
                active.profile = nextProfile;
                active.smooth = (nextProfile == PROFILE_SMOOTH);
                return START_NOT_STICKY;
            }
            boolean muted = !active.muted;
            active.muted = muted;
            if (muted) {
                meters.left = 0f;
                meters.right = 0f;
            }
            Status prev = sStatus;
            sStatus = new Status(prev.running, prev.connected, prev.idle, muted,
                    prev.host, prev.port, prev.profile, prev.effectiveBufferMs, prev.cushion,
                    prev.rxFrames, prev.lostFrames, prev.droppedFrames, prev.kbps, prev.error);
            if (prev.running) {
                String label = muted ? ("Muted · " + prev.host)
                        : prev.idle ? "Idle · silence"
                        : prev.connected ? ("Streaming · " + prev.host + " (" + profileLabel(prev.profile) + ")")
                        : ("Waiting for " + prev.host);
                updateNotification(label);
            }
            return START_NOT_STICKY;
        }

        if (ACTION_START.equals(intent.getAction())) {
            String host = intent.getStringExtra(EXTRA_HOST);
            int port = intent.getIntExtra(EXTRA_PORT, 19850);
            int profile = readProfileExtra(intent);
            String pin = intent.getStringExtra(EXTRA_PIN);
            if (pin == null) {
                pin = "";
            } else {
                pin = pin.trim();
            }
            if (host == null || host.trim().isEmpty()) {
                sStatus = new Status(false, false, false, false, "", port, profile,
                        baseBufferMs(profile), false, 0, 0, 0, 0.0, "Host IP empty");
                stopSelf(startId);
                return START_NOT_STICKY;
            }
            host = host.trim();

            stopBridge(Stop.REPLACED);
            String initLabel = "Connecting to " + host + ":" + port;
            lastNotifText = initLabel;
            Notification notif = buildNotification(initLabel);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, notif);
            }

            active = new Playback(this, host, port, profile, pin, startId);
            meters = active.meters;
            acquireLocks();
            registerNoisyReceiver();
            registerScreenReceiver();
            sStatus = new Status(true, false, false, false, host, port, profile,
                    baseBufferMs(profile), false, 0, 0, 0, 0.0, "");
            new Thread(active, "AudioBridgeWorker").start();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopBridge(Stop.USER);
        super.onDestroy();
    }

    private void createNotificationChannel() {
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "Phone Audio Bridge",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("Wireless low-latency audio forwarding");
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Intent stopIntent = new Intent(this, AudioBridgeService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_audio)
                .setContentTitle("Phone Audio Bridge")
                .setContentText(text)
                .setContentIntent(contentPi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Disconnect", stopPi).build())
                .build();
    }

    private void updateNotification(String text) {
        if (text == null || text.equals(lastNotifText)) {
            return;
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && active != null) {
            lastNotifText = text;
            nm.notify(NOTIF_ID, buildNotification(text));
        }
    }

    private void acquireWifiLock() {
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null && wifiLock == null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "PhoneAudioBridge::WifiLock");
            wifiLock.setReferenceCounted(false);
        }
        if (wifiLock != null && !wifiLock.isHeld()) {
            wifiLock.acquire();
        }
    }

    private void releaseWifiLock() {
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
    }

    private void acquireLocks() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneAudioBridge::WakeLock");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
        acquireWifiLock();
    }

    private void releaseLocks() {
        releaseWifiLock();
        wifiLock = null;
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        wakeLock = null;
    }

    private void registerNoisyReceiver() {
        if (noisyReceiver != null) {
            return;
        }
        noisyReceiver = new NoisyReceiver(this);
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(noisyReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(noisyReceiver, filter);
        }
    }

    private void unregisterNoisyReceiver() {
        if (noisyReceiver != null) {
            try {
                unregisterReceiver(noisyReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            noisyReceiver = null;
        }
    }

    private void registerScreenReceiver() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        screenInteractive = (pm == null) || pm.isInteractive();
        if (screenReceiver != null) {
            return;
        }
        screenReceiver = new ScreenReceiver(this);
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(screenReceiver, filter);
        }
    }

    private void unregisterScreenReceiver() {
        if (screenReceiver != null) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (IllegalArgumentException ignored) {
            }
            screenReceiver = null;
        }
    }

    private static String routeName(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "speaker";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "earpiece";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "bt_a2dp";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "bt_sco";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "wired";
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "usb";
            case -1: return "unknown";
            default: return "type_" + type;
        }
    }

    private void stopBridge(Stop reason) {
        if (active == null) return;
        active.requestStop(reason);
        active = null;
        lastNotifText = "";
        meters = new Meters();
        unregisterScreenReceiver();
        unregisterNoisyReceiver();
        releaseLocks();
        Status prev = sStatus;
        sStatus = new Status(false, false, false, false, prev.host, prev.port, prev.profile,
                baseBufferMs(prev.profile), false, prev.rxFrames, prev.lostFrames, prev.droppedFrames, 0.0, prev.error);
    }

    private static void applyFade(byte[] pcm, int offset, int length, boolean fadeIn) {
        int frames = length / PCM_BYTES_PER_FRAME;
        int n = Math.min(FADE_SAMPLES, frames);
        if (n <= 0) {
            return;
        }
        for (int i = 0; i < n; i++) {
            int pos = offset + (fadeIn ? (i * PCM_BYTES_PER_FRAME) : ((frames - 1 - i) * PCM_BYTES_PER_FRAME));
            float gain = (float) i / (float) n;
            short l = (short) ((pcm[pos] & 0xFF) | ((pcm[pos + 1] & 0xFF) << 8));
            short r = (short) ((pcm[pos + 2] & 0xFF) | ((pcm[pos + 3] & 0xFF) << 8));
            int sl = Math.round(l * gain);
            int sr = Math.round(r * gain);
            pcm[pos] = (byte) (sl & 0xFF);
            pcm[pos + 1] = (byte) ((sl >> 8) & 0xFF);
            pcm[pos + 2] = (byte) (sr & 0xFF);
            pcm[pos + 3] = (byte) ((sr >> 8) & 0xFF);
        }
    }

    private static float rmsToNormalized(double sumSq, int frames) {
        if (frames <= 0 || sumSq <= 0.0) {
            return 0f;
        }
        double rms = Math.sqrt(sumSq / frames) / 32768.0;
        if (rms <= 1e-6) {
            return 0f;
        }
        double db = 20.0 * Math.log10(rms);
        float norm = (float) ((db + 60.0) / 60.0);
        if (norm < 0f) return 0f;
        if (norm > 1f) return 1f;
        return norm;
    }

    private static void updateMeters(Meters meters, byte[] pcm, int length, boolean silence) {
        if (silence || length < 4) {
            meters.left = 0f;
            meters.right = 0f;
            return;
        }
        int frames = length / 4;
        double sumL = 0.0;
        double sumR = 0.0;
        for (int i = 0; i + 3 < length; i += 4) {
            short l = (short) ((pcm[i] & 0xFF) | ((pcm[i + 1] & 0xFF) << 8));
            short r = (short) ((pcm[i + 2] & 0xFF) | ((pcm[i + 3] & 0xFF) << 8));
            sumL += (double) l * (double) l;
            sumR += (double) r * (double) r;
        }
        meters.left = rmsToNormalized(sumL, frames);
        meters.right = rmsToNormalized(sumR, frames);
    }

    private static int readU16Le(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long readU32Le(byte[] b, int off) {
        return ((long) (b[off] & 0xFF))
                | ((long) (b[off + 1] & 0xFF) << 8)
                | ((long) (b[off + 2] & 0xFF) << 16)
                | ((long) (b[off + 3] & 0xFF) << 24);
    }

    private static byte[] buildOpusHead() {
        ByteBuffer bb = ByteBuffer.allocate(19).order(ByteOrder.LITTLE_ENDIAN);
        bb.put("OpusHead".getBytes(StandardCharsets.US_ASCII));
        bb.put((byte) 1);           /* version */
        bb.put((byte) CHANNELS);    /* channels */
        bb.putShort((short) 312);   /* pre-skip samples */
        bb.putInt(SAMPLE_RATE);     /* sample rate */
        bb.putShort((short) 0);     /* output gain */
        bb.put((byte) 0);           /* mapping family */
        return bb.array();
    }

    private static byte[] longToLeBytes(long v) {
        ByteBuffer bb = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
        bb.putLong(v);
        return bb.array();
    }

    private static MediaCodec createOpusDecoder() throws IOException {
        MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, SAMPLE_RATE, CHANNELS);
        fmt.setByteBuffer("csd-0", ByteBuffer.wrap(buildOpusHead()));
        fmt.setByteBuffer("csd-1", ByteBuffer.wrap(longToLeBytes(6500000L)));   /* 312 samples in ns */
        fmt.setByteBuffer("csd-2", ByteBuffer.wrap(longToLeBytes(80000000L)));  /* 80 ms seek pre-roll */

        MediaCodec codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS);
        codec.configure(fmt, null, null, 0);
        codec.start();
        return codec;
    }

    private static int minimumTrackBytes() {
        return AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
    }

    private static AudioTrack createAudioTrack(int minimumBytes) {
        int bufSize = Math.max(minimumBytes, FRAME_PCM_BYTES * MAX_TRACK_PACKET_FRAMES);

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();
        return new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build();
    }

    private static final class Playback extends SessionWorker {
        final AudioBridgeService service;
        final Meters meters = new Meters();
        volatile int profile;
        volatile boolean muted;
        int startId;
        MediaCodec codec;
        AudioTrack track;
        float currentSpeed = 1.0f;
        long rxFrames;
        long lostFrames;
        long droppedFrames;
        volatile int routedDeviceType = -1;
        volatile boolean routeChanged;
        AudioRouting.OnRoutingChangedListener routeListener;

        private static final class RouteListener implements AudioRouting.OnRoutingChangedListener {
            private final Playback session;

            RouteListener(Playback session) {
                this.session = session;
            }

            @Override
            public void onRoutingChanged(AudioRouting router) {
                if (router == null) return;
                AudioDeviceInfo device = router.getRoutedDevice();
                int type = (device != null) ? device.getType() : -1;
                if (session.routedDeviceType == -1) {
                    session.routedDeviceType = type;
                } else if (type != -1 && type != session.routedDeviceType) {
                    session.routedDeviceType = type;
                    session.routeChanged = true;
                }
            }
        }

        private void attachRouteListener(AudioTrack target) {
            routedDeviceType = -1;
            routeChanged = false;
            if (target == null) return;
            AudioDeviceInfo initial = target.getRoutedDevice();
            if (initial != null) routedDeviceType = initial.getType();
            RouteListener listener = new RouteListener(this);
            routeListener = listener;
            target.addOnRoutingChangedListener(listener, service.main);
        }

        private void detachRouteListener(AudioTrack target) {
            AudioRouting.OnRoutingChangedListener listener = routeListener;
            routeListener = null;
            if (target != null && listener != null) {
                try {
                    target.removeOnRoutingChangedListener(listener);
                } catch (IllegalStateException ignored) {
                }
            }
        }

        Playback(AudioBridgeService service, String host, int port, int profile, String pin, int startId) {
            super(host, port, profile == PROFILE_SMOOTH, pin);
            this.service = service;
            this.profile = profile;
            this.startId = startId;
        }

        private boolean setTrackSpeed(AudioTrack target, float speed) {
            if (target == null) {
                return false;
            }
            if (Math.abs(currentSpeed - speed) < 0.001f) {
                return true;
            }
            try {
                PlaybackParams params = new PlaybackParams();
                params.setSpeed(speed);
                params.setPitch(1.0f);
                target.setPlaybackParams(params);
                currentSpeed = speed;
                return true;
            } catch (RuntimeException error) {
                currentSpeed = 1.0f;
                Log.w(TAG, "PlaybackParams speed=" + speed + " unsupported: "
                        + error.getClass().getSimpleName());
                return false;
            }
        }

        private static final class SetWifiLock implements Runnable {
            private final Playback session;
            private final boolean held;

            SetWifiLock(Playback session, boolean held) {
                this.session = session;
                this.held = held;
            }

            @Override public void run() {
                AudioBridgeService service = session.service;
                if (service.active != session) return;
                if (held) service.acquireWifiLock();
                else service.releaseWifiLock();
            }
        }

        private static final class Publish implements Runnable {
            private final Playback session;
            private final Status snapshot;
            private final String label;

            Publish(Playback session, Status snapshot, String label) {
                this.session = session;
                this.snapshot = snapshot;
                this.label = label;
            }

            @Override public void run() {
                AudioBridgeService service = session.service;
                if (service.active != session || snapshot.muted != session.muted || snapshot.profile != session.profile) return;
                sStatus = snapshot;
                service.updateNotification(label);
            }
        }

        private static final class Finish implements Runnable {
            private final Playback session;
            private final String error;

            Finish(Playback session, String error) {
                this.session = session;
                this.error = error;
            }

            @Override public void run() {
                AudioBridgeService service = session.service;
                if (service.active != session) return;
                service.stopBridge(Stop.FAILURE);
                sStatus = new Status(false, false, false, false, session.host, session.port, session.profile,
                        baseBufferMs(session.profile), false,
                        session.rxFrames, session.lostFrames, session.droppedFrames, 0.0, error);
                service.stopForeground(STOP_FOREGROUND_REMOVE);
                service.stopSelf(session.startId);
            }
        }

        @Override
        void stream() throws IOException {
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            } catch (IllegalArgumentException | SecurityException ignored) {
            }

            long bytesWindow = 0;
            long connectStartMs = SystemClock.elapsedRealtime();
            long lastStatsMs = connectStartMs;
            long lastHealthMs = connectStartMs;
            long lastRxMs = 0;
            long lastAudioRxMs = 0;
            long idleSinceMs = 0;
            boolean idle = false;
            boolean paused = true;
            boolean localMuted = false;
            boolean primed = false;
            double kbps = 0.0;
            boolean wifiReleased = false;
            boolean keepWifiLockForSession = false;
            IdleRecovery recovery = new IdleRecovery();

            codec = createOpusDecoder();
            // Reserve room for Smooth and Safe/cushion growth. Apply the active
            // profile's effective limit separately and respect the device minimum.
            int trackMinBytes = minimumTrackBytes();
            track = createAudioTrack(trackMinBytes);
            currentSpeed = 1.0f;
            attachRouteListener(track);
            int bufferFrames = -1;
            int previousProfile = profile;
            int extraFrames = 0;
            boolean prevScreenInteractive = service.screenInteractive;
            boolean cushionActive = false;
            boolean elasticDraining = false;
            boolean drainViaSpeed = false;
            long drainCheckMs = 0L;
            int drainCheckDepth = 0;
            boolean needFadeIn = true;
            long stableSinceMs = connectStartMs;
            int lastUnderruns = track.getUnderrunCount();
            long lastBufferChangeMs = connectStartMs;
            long lastUnderrunMs = connectStartMs;
            int pcmOffset = 0;
            int pcmLength = 0;
            long maxAudioGapMs = 0;
            long healthMaxGapMs = 0;
            int healthUnderruns = 0;
            int pingsWindow = 0;
            int healthPings = 0;

            byte[] rxBuf = new byte[HEADER_BYTES + MAX_PAYLOAD];
            byte[] opusScratch = new byte[MAX_PAYLOAD];
            byte[] pcmBuf = new byte[FRAME_PCM_BYTES * 2];
            DatagramPacket pkt = new DatagramPacket(rxBuf, rxBuf.length);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            PlayoutQueue jitter = new PlayoutQueue();
            long ptsUs = 0;
            int codecInput = -1;
            boolean codecHasInput = false;

            while (running()) {
                int activeProfile = profile;
                boolean screenOn = service.screenInteractive;
                if (previousProfile != activeProfile) {
                    if (previousProfile == PROFILE_SAFE && activeProfile != PROFILE_SAFE && jitter.size() > (activeProfile == PROFILE_SMOOTH ? 4 : 2)) {
                        cushionActive = true;
                        elasticDraining = false;
                        stableSinceMs = SystemClock.elapsedRealtime();
                    } else if (activeProfile == PROFILE_SAFE) {
                        cushionActive = false;
                        elasticDraining = false;
                        setTrackSpeed(track, 1.0f);
                    }
                    extraFrames = 0;
                    previousProfile = activeProfile;
                }
                if (prevScreenInteractive != screenOn) {
                    prevScreenInteractive = screenOn;
                    Log.i(TAG, "Screen state changed: screenOn=" + screenOn
                            + ", profile=" + profileLabel(activeProfile)
                            + ", idle=" + idle);
                    if (!screenOn && connected && !idle && !muted && activeProfile != PROFILE_SAFE) {
                        long transMs = SystemClock.elapsedRealtime();
                        if (!cushionActive) {
                            cushionActive = true;
                            elasticDraining = false;
                            stableSinceMs = transMs;
                            primed = false;
                            needFadeIn = true;
                            if (pcmOffset < pcmLength) {
                                applyFade(pcmBuf, pcmOffset, pcmLength - pcmOffset, false);
                                track.write(pcmBuf, pcmOffset, pcmLength - pcmOffset,
                                        AudioTrack.WRITE_NON_BLOCKING);
                                pcmOffset = pcmLength;
                            }
                            if (!paused) {
                                track.pause();
                                track.flush();
                                paused = true;
                            }
                            Log.i(TAG, "Activated screen-off cushion (360 ms target)");
                        } else {
                            stableSinceMs = transMs;
                            if (elasticDraining) {
                                setTrackSpeed(track, 1.0f);
                                elasticDraining = false;
                            }
                        }
                    } else if (screenOn && cushionActive) {
                        stableSinceMs = SystemClock.elapsedRealtime();
                    }
                }
                boolean smoothProfile = (activeProfile == PROFILE_SMOOTH);
                boolean safeProfile = (activeProfile == PROFILE_SAFE);
                boolean useCushion = safeProfile || cushionActive;
                int baseQueueTarget = smoothProfile ? (4 + extraFrames) : 2;
                int targetFrames = useCushion ? CUSHION_QUEUE_TARGET : baseQueueTarget;
                int trackTargetFrames = useCushion ? SAFE_TRACK_FRAMES : baseQueueTarget;
                int maxFrames = useCushion ? CUSHION_MAX_FRAMES : (smoothProfile ? CUSHION_MAX_FRAMES : LOW_MAX_QUEUE_FRAMES);
                if (trackTargetFrames != bufferFrames) {
                    int minFrames = (trackMinBytes + PCM_BYTES_PER_FRAME - 1) / PCM_BYTES_PER_FRAME;
                    int configuredFrames = Math.max(minFrames, trackTargetFrames * FRAME_PCM_SAMPLES);
                    track.setBufferSizeInFrames(configuredFrames);
                    bufferFrames = trackTargetFrames;
                }
                /* Adaptive timeout: 250 ms idle, 2 ms PCM flush, 10 ms active, 1 ms drain. */
                int firstWaitMs = (connected && idle) ? TIMEOUT_IDLE_MS
                        : (pcmOffset < pcmLength) ? TIMEOUT_FLUSH_MS
                        : TIMEOUT_ACTIVE_MS;
                for (int b = 0; b < MAX_BURST_DRAIN && running(); b++) {
                    int wantTimeout = (b == 0) ? firstWaitMs : TIMEOUT_DRAIN_MS;
                    if (!receive(pkt, wantTimeout)) break;
                    int len = pkt.getLength();
                    if (len == 8 && rxBuf[0] == 'P' && connected) {
                        lastRxMs = SystemClock.elapsedRealtime();
                        recovery.received();
                        continue;
                    }
                    if (len < HEADER_BYTES) {
                        continue;
                    }

                    int magic = readU16Le(rxBuf, 0);
                    int version = rxBuf[2] & 0xFF;
                    int flags = rxBuf[3] & 0xFF;
                    long seq = readU32Le(rxBuf, 4);
                    long senderTsUs = readU32Le(rxBuf, 8);
                    int payloadLen = readU16Le(rxBuf, 12);

                    boolean audio = flags == FLAG_OPUS && payloadLen > 0
                            && readU16Le(rxBuf, 14) == FRAME_PCM_SAMPLES;
                    boolean control = (flags == FLAG_KEEPALIVE || flags == FLAG_SILENCE_START)
                            && payloadLen == 0 && readU16Le(rxBuf, 14) == 0;
                    if (magic != MAGIC || version != VERSION || payloadLen > MAX_PAYLOAD
                            || HEADER_BYTES + payloadLen != len || (!audio && !control)) {
                        continue;
                    }

                    long packetArrivalMs = SystemClock.elapsedRealtime();
                    if (packetArrivalMs - lastRxMs > 2_000L) jitter.clear();
                    connected = true;
                    lastRxMs = packetArrivalMs;
                    recovery.received();
                    bytesWindow += len;
                    if (control && !jitter.controlIsCurrent(seq)) continue;

                    boolean idleKeepalive = (flags & FLAG_KEEPALIVE) != 0 && !idle
                            && (lastAudioRxMs == 0 || lastRxMs - lastAudioRxMs >= AUTO_IDLE_MS);
                    if ((flags & FLAG_SILENCE_START) != 0 || idleKeepalive) {
                        if (!idle) {
                            idle = true;
                            idleSinceMs = lastRxMs;
                        }
                        primed = false;
                        needFadeIn = true;
                        cushionActive = false;
                        elasticDraining = false;
                        setTrackSpeed(track, 1.0f);
                        meters.left = 0f;
                        meters.right = 0f;
                        jitter.startAfterControl(seq);
                        pcmLength = 0;
                        pcmOffset = 0;
                        if (codecHasInput) {
                            codec.flush();
                            codecInput = -1;
                            codecHasInput = false;
                        }
                        if (!paused) {
                            track.pause();
                            track.flush();
                            paused = true;
                        }
                    } else if ((flags & FLAG_KEEPALIVE) != 0) {
                        if (idle) jitter.startAfterControl(seq);
                    } else {
                        if (!jitter.offerCopy(seq, senderTsUs, packetArrivalMs,
                                rxBuf, HEADER_BYTES, payloadLen, maxFrames)) continue;
                        rxFrames++;
                        if (idle) {
                            idle = false;
                            idleSinceMs = 0;
                            needFadeIn = true;
                            if (wifiReleased) {
                                service.main.post(new SetWifiLock(this, true));
                                wifiReleased = false;
                            }
                        }
                        if (lastAudioRxMs > 0 && lastRxMs - lastAudioRxMs <= AUTO_IDLE_MS) {
                            long gap = lastRxMs - lastAudioRxMs;
                            if (gap > maxAudioGapMs) maxAudioGapMs = gap;
                            if (gap > healthMaxGapMs) healthMaxGapMs = gap;
                            if (gap >= 60L) {
                                stableSinceMs = lastRxMs;
                                if (elasticDraining) {
                                    setTrackSpeed(track, 1.0f);
                                    elasticDraining = false;
                                }
                            }
                            if (!safeProfile && gap >= CUSHION_GAP_TRIGGER_MS && !muted) {
                                if (!cushionActive) {
                                    cushionActive = true;
                                    elasticDraining = false;
                                    stableSinceMs = lastRxMs;
                                    Log.i(TAG, "Activated cushion after " + gap + " ms arrival gap");
                                }
                            }
                        }
                        lastAudioRxMs = lastRxMs;
                    }
                }

                if (!running()) break;

                if (routeChanged) {
                    routeChanged = false;
                    jitter.clear();
                    pcmOffset = 0;
                    pcmLength = 0;
                    primed = false;
                    needFadeIn = true;
                    elasticDraining = false;
                    setTrackSpeed(track, 1.0f);
                    extraFrames = 0;
                    if (codecHasInput) {
                        codec.flush();
                        codecInput = -1;
                        codecHasInput = false;
                    }
                    if (!paused) {
                        track.pause();
                        track.flush();
                        paused = true;
                    }
                    lastUnderruns = track.getUnderrunCount();
                    lastBufferChangeMs = SystemClock.elapsedRealtime();
                    Log.i(TAG, "Audio route changed: " + routeName(routedDeviceType)
                            + " (screenOn=" + service.screenInteractive + ")");
                }

                long nowMs = SystemClock.elapsedRealtime();
                long receiveGapMs = nowMs - lastRxMs;
                int health = connected
                        ? recovery.check(nowMs, receiveGapMs, wifiReleased)
                        : IdleRecovery.WAIT;
                if (health == IdleRecovery.PROBE) {
                    Log.i(TAG, "Connection probe after " + receiveGapMs
                            + " ms without a reply, Wi-Fi lock released=" + wifiReleased);
                    if (wifiReleased) {
                        service.main.post(new SetWifiLock(this, true));
                        wifiReleased = false;
                        keepWifiLockForSession = true;
                    }
                    probeHost();
                } else if (health == IdleRecovery.REOPEN) {
                    Log.i(TAG, "Renewing UDP socket after " + receiveGapMs + " ms without a reply");
                    try {
                        reopenSocket();
                    } catch (java.net.SocketException error) {
                        Log.i(TAG, "UDP socket renewal failed, keeping the existing socket");
                        probeHost();
                    }
                }
                if ((!connected && nowMs - connectStartMs >= CONNECT_TIMEOUT_MS)
                        || health == IdleRecovery.LOST) {
                    Log.i(TAG, connected ? "Host stopped replying for " + receiveGapMs + " ms"
                            : "Timed out waiting for first reply");
                    requestStop(Stop.LOST);
                    break;
                }

                /* Auto-pause fallback if SILENCE_START UDP packet was lost. */
                if (connected && !idle && lastAudioRxMs > 0 && (nowMs - lastAudioRxMs) > AUTO_IDLE_MS) {
                    idle = true;
                    idleSinceMs = nowMs;
                    primed = false;
                    needFadeIn = true;
                    cushionActive = false;
                    elasticDraining = false;
                    setTrackSpeed(track, 1.0f);
                    meters.left = 0f;
                    meters.right = 0f;
                    jitter.clear();
                    pcmLength = 0;
                    pcmOffset = 0;
                    if (codecHasInput) {
                        codec.flush();
                        codecInput = -1;
                        codecHasInput = false;
                    }
                    if (!paused) {
                        track.pause();
                        track.flush();
                        paused = true;
                    }
                }

                /* Release low-latency WifiLock after prolonged silence to save phone battery. */
                if (!keepWifiLockForSession && !wifiReleased && idle && idleSinceMs > 0
                        && receiveGapMs < AUTO_IDLE_MS
                        && (nowMs - idleSinceMs) >= WIFI_LOCK_RELEASE_MS) {
                    Log.i(TAG, "Releasing Wi-Fi lock during healthy idle");
                    service.main.post(new SetWifiLock(this, false));
                    wifiReleased = true;
                }

                if (connected && !idle && !muted && !service.screenInteractive) {
                    if (maybeSendUplinkTickle(System.nanoTime(), UPLINK_TICKLE_NS)) {
                        pingsWindow++;
                        healthPings++;
                    }
                }

                if (!primed && jitter.size() >= targetFrames) {
                    primed = true;
                    needFadeIn = true;
                }

                if (!safeProfile && cushionActive && primed && !idle && !muted && !paused) {
                    long requiredStableMs = screenOn ? CUSHION_STABLE_ON_MS : CUSHION_STABLE_OFF_MS;
                    if (!elasticDraining && nowMs - stableSinceMs >= requiredStableMs) {
                        if (jitter.size() > baseQueueTarget) {
                            elasticDraining = true;
                            drainViaSpeed = setTrackSpeed(track, ELASTIC_DRAIN_SPEED);
                            drainCheckMs = nowMs;
                            drainCheckDepth = jitter.size();
                            Log.i(TAG, "Draining screen-off cushion (viaSpeed=" + drainViaSpeed
                                    + ", depth=" + drainCheckDepth + ")");
                        } else {
                            cushionActive = false;
                        }
                    }
                    if (elasticDraining && jitter.size() <= baseQueueTarget) {
                        setTrackSpeed(track, 1.0f);
                        elasticDraining = false;
                        drainViaSpeed = false;
                        cushionActive = false;
                        Log.i(TAG, "Screen-off cushion drained to steady-state ("
                                + profileLabel(activeProfile) + ")");
                    } else if (elasticDraining && (!drainViaSpeed
                            || (nowMs - drainCheckMs >= 3000L && jitter.size() >= drainCheckDepth))) {
                        /* HAL rejected or ignored PlaybackParams; re-anchor cleanly once. */
                        setTrackSpeed(track, 1.0f);
                        if (pcmOffset < pcmLength) {
                            applyFade(pcmBuf, pcmOffset, pcmLength - pcmOffset, false);
                            track.write(pcmBuf, pcmOffset, pcmLength - pcmOffset,
                                    AudioTrack.WRITE_NON_BLOCKING);
                            pcmOffset = pcmLength;
                        }
                        int skipped = 0;
                        while (jitter.size() > baseQueueTarget) {
                            if (jitter.pollInto(nowMs, 0, opusScratch) < 0) break;
                            skipped++;
                        }
                        if (codecHasInput) {
                            codec.flush();
                            codecInput = -1;
                            codecHasInput = false;
                        }
                        needFadeIn = true;
                        elasticDraining = false;
                        drainViaSpeed = false;
                        cushionActive = false;
                        Log.i(TAG, "Re-anchored cushion to steady-state (skipped=" + skipped
                                + ", depth=" + jitter.size() + ", profile=" + profileLabel(activeProfile) + ")");
                    }
                }

                int reorderWaitMs = (smoothProfile || useCushion) ? 20 : 0;
                while (primed && jitter.size() > 0 && pcmOffset == pcmLength) {
                    if (codecInput < 0) codecInput = codec.dequeueInputBuffer(0);
                    if (codecInput < 0) break;
                    int opusLen = jitter.pollInto(nowMs, reorderWaitMs, opusScratch);
                    if (opusLen < 0) break;
                    ByteBuffer inBuf = codec.getInputBuffer(codecInput);
                    if (inBuf != null) {
                        inBuf.clear();
                        inBuf.put(opusScratch, 0, opusLen);
                        codec.queueInputBuffer(codecInput, 0, opusLen, ptsUs, 0);
                        codecHasInput = true;
                        ptsUs += 20000L;
                    }
                    codecInput = -1;
                }

                boolean wantMute = muted;
                if (wantMute != localMuted) {
                    localMuted = wantMute;
                    if (localMuted) {
                        if (pcmOffset < pcmLength) {
                            applyFade(pcmBuf, pcmOffset, pcmLength - pcmOffset, false);
                            track.write(pcmBuf, pcmOffset, pcmLength - pcmOffset,
                                    AudioTrack.WRITE_NON_BLOCKING);
                        }
                        pcmLength = 0;
                        pcmOffset = 0;
                        needFadeIn = true;
                        meters.left = 0f;
                        meters.right = 0f;
                        if (!paused) {
                            track.pause();
                            track.flush();
                            paused = true;
                        }
                    }
                }

                while (running()) {
                    if (pcmOffset < pcmLength) {
                        if (muted) break;
                        if (paused) {
                            track.play();
                            paused = false;
                            needFadeIn = true;
                        }
                        int wrote = track.write(pcmBuf, pcmOffset, pcmLength - pcmOffset,
                                AudioTrack.WRITE_NON_BLOCKING);
                        if (wrote == AudioTrack.ERROR_DEAD_OBJECT) {
                            detachRouteListener(track);
                            track.release();
                            track = null;
                            track = createAudioTrack(trackMinBytes);
                            currentSpeed = 1.0f;
                            elasticDraining = false;
                            attachRouteListener(track);
                            bufferFrames = -1;
                            lastUnderruns = track.getUnderrunCount();
                            paused = true;
                            needFadeIn = true;
                            pcmOffset = pcmLength;
                            Log.i(TAG, "Recreated audio output after route change");
                            break;
                        }
                        if (wrote < 0) throw new IOException("Audio output error " + wrote);
                        pcmOffset += wrote;
                        if (pcmOffset < pcmLength) break;
                    }

                    int outIdx = codec.dequeueOutputBuffer(info, 0);
                    if (outIdx < 0) break;
                    try {
                        ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                        if (outBuf != null && info.size > 0 && !idle && !muted) {
                            if (pcmBuf.length < info.size) pcmBuf = new byte[info.size];
                            outBuf.position(info.offset);
                            outBuf.get(pcmBuf, 0, info.size);
                            if (needFadeIn) {
                                applyFade(pcmBuf, 0, info.size, true);
                                needFadeIn = false;
                            }
                            if (sMetersActive) {
                                updateMeters(meters, pcmBuf, info.size, false);
                            }
                            pcmOffset = 0;
                            pcmLength = info.size;
                        }
                    } finally {
                        codec.releaseOutputBuffer(outIdx, false);
                    }
                }

                nowMs = SystemClock.elapsedRealtime();
                if (nowMs - lastStatsMs >= 1000L) {
                    double elapsedS = (nowMs - lastStatsMs) / 1000.0;
                    kbps = ((bytesWindow * 8.0) / 1000.0) / elapsedS;
                    bytesWindow = 0;
                    lastStatsMs = nowMs;

                    int underruns = track.getUnderrunCount();
                    int underrunDelta = underruns - lastUnderruns;
                    lastUnderruns = underruns;
                    if (!paused && underrunDelta > 0) {
                        lastUnderrunMs = nowMs;
                        stableSinceMs = nowMs;
                        needFadeIn = true;
                        healthUnderruns += underrunDelta;
                        if (elasticDraining) {
                            setTrackSpeed(track, 1.0f);
                            elasticDraining = false;
                        }
                        Log.d(TAG, "Playback underruns=" + underrunDelta
                                + ", largest arrival gap=" + maxAudioGapMs + " ms"
                                + ", buffer=" + track.getBufferSizeInFrames() + " frames"
                                + ", depth=" + jitter.size()
                                + ", cushion=" + cushionActive
                                + ", drain=" + elasticDraining
                                + ", late/lost=" + jitter.lost
                                + ", queue drops=" + jitter.dropped
                                + ", screenOn=" + service.screenInteractive
                                + ", route=" + routeName(routedDeviceType)
                                + ", pings=" + pingsWindow);
                        if (smoothProfile && !cushionActive
                                && extraFrames < SMOOTH_MAX_TRACK_FRAMES - 4
                                && nowMs - lastBufferChangeMs >= 5000L) {
                            extraFrames++;
                            lastBufferChangeMs = nowMs;
                        }
                    } else if (!paused && !cushionActive && extraFrames > 0
                            && nowMs - lastUnderrunMs >= 60000L
                            && nowMs - lastBufferChangeMs >= 60000L) {
                        extraFrames--;
                        lastBufferChangeMs = nowMs;
                    }
                    maxAudioGapMs = 0;
                    pingsWindow = 0;
                    if (nowMs - lastHealthMs >= HEALTH_LOG_MS) {
                        if (connected && !idle && !paused) {
                            Log.d(TAG, "Stream health screenOn=" + service.screenInteractive
                                    + ", profile=" + profileLabel(activeProfile)
                                    + ", route=" + routeName(routedDeviceType)
                                    + ", maxGap=" + healthMaxGapMs + " ms"
                                    + ", jitterMs=" + jitter.lastJitterMs()
                                    + ", underruns=" + healthUnderruns
                                    + ", buffer=" + track.getBufferSizeInFrames() + " frames"
                                    + ", depth=" + jitter.size()
                                    + ", cushion=" + cushionActive
                                    + ", drain=" + elasticDraining
                                    + ", late/lost=" + jitter.lost
                                    + ", drops=" + jitter.dropped
                                    + ", pings=" + healthPings);
                        }
                        lastHealthMs = nowMs;
                        healthMaxGapMs = 0;
                        healthUnderruns = 0;
                        healthPings = 0;
                    }
                    lostFrames = jitter.lost;
                    droppedFrames = jitter.dropped;

                    int effectiveBufferMs = useCushion ? 360 : (smoothProfile ? (4 + extraFrames) * 20 : 40);
                    boolean recovering = recovery.isRecovering();
                    Status snapshot = new Status(true, connected && !recovering, idle, localMuted,
                            host, port, activeProfile, effectiveBufferMs, cushionActive,
                            rxFrames, lostFrames, droppedFrames, kbps,
                            recovering ? "Reconnecting" : "");

                    String stateLabel = recovering ? "Reconnecting"
                            : !connected ? ("Waiting for " + host)
                            : localMuted ? ("Muted · " + host)
                            : idle ? "Idle · silence"
                            : ("Streaming · " + host + " (" + profileLabel(activeProfile) + ")");
                    service.main.post(new Publish(this, snapshot, stateLabel));
                }
            }
        }

        @Override
        void finished(String error) {
            if ("Host disconnected".equals(error) || "Host unreachable".equals(error)
                    || "Invalid PIN".equals(error) || "Connection lost".equals(error)) {
                Log.i(TAG, "Session ended: " + error);
            } else if (!error.isEmpty()) {
                Log.w(TAG, "Session ended after a playback or network error");
            }
            service.main.post(new Finish(this, error));
            try {
                if (codec != null) codec.release();
            } finally {
                if (track != null) {
                    detachRouteListener(track);
                    track.release();
                }
            }
        }
    }
}
