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
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import com.phoneaudio.app.SessionWorker.Stop;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

public final class AudioBridgeService extends Service {
    public static final String ACTION_START = "com.phoneaudio.app.START";
    public static final String ACTION_PROFILE = "com.phoneaudio.app.PROFILE";
    public static final String ACTION_STOP = "com.phoneaudio.app.STOP";
    public static final String ACTION_TOGGLE_MUTE = "com.phoneaudio.app.TOGGLE_MUTE";
    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_SMOOTH = "smooth";
    public static final String EXTRA_PIN = "pin";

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
    private static final int FRAME_PCM_BYTES = 3840; /* 20 ms * 48 kHz * 2 ch * 2 B */
    private static final long CONNECT_TIMEOUT_MS = 6000L;
    private static final long AUTO_IDLE_MS = 600L;
    private static final long WIFI_LOCK_RELEASE_MS = 10000L;
    private static final int TIMEOUT_ACTIVE_MS = 10;
    private static final int TIMEOUT_IDLE_MS = 250;
    private static final int TIMEOUT_DRAIN_MS = 1;
    private static final int MAX_BURST_DRAIN = 8;


    public static final class Status {
        public final boolean running;
        public final boolean connected;
        public final boolean idle;
        public final boolean muted;
        public final String host;
        public final int port;
        public final boolean smooth;
        public final long rxFrames;
        public final long lostFrames;
        public final long droppedFrames;
        public final double kbps;
        public final String error;

        Status(boolean running, boolean connected, boolean idle, boolean muted,
               String host, int port, boolean smooth, long rxFrames, long lostFrames,
               long droppedFrames, double kbps, String error) {
            this.running = running;
            this.connected = connected;
            this.idle = idle;
            this.muted = muted;
            this.host = host;
            this.port = port;
            this.smooth = smooth;
            this.rxFrames = rxFrames;
            this.lostFrames = lostFrames;
            this.droppedFrames = droppedFrames;
            this.kbps = kbps;
            this.error = error;
        }
    }

    private static volatile Status sStatus = new Status(
            false, false, false, false, "", 19850, false, 0, 0, 0, 0.0, "");
    private static final class Meters {
        volatile float left;
        volatile float right;
    }
    private static volatile Meters meters = new Meters();

    public static Status getSnapshot() {
        return sStatus;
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
                            prev.host, prev.port, prev.smooth, prev.rxFrames, prev.lostFrames,
                            prev.droppedFrames, prev.kbps, prev.error);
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
                active.smooth = intent.getBooleanExtra(EXTRA_SMOOTH, false);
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
                    prev.host, prev.port, prev.smooth, prev.rxFrames, prev.lostFrames,
                    prev.droppedFrames, prev.kbps, prev.error);
            if (prev.running) {
                String label = muted ? ("Muted · " + prev.host)
                        : prev.idle ? "Idle · silence"
                        : prev.connected ? ("Streaming · " + prev.host + (prev.smooth ? " (Smooth)" : " (Low latency)"))
                        : ("Waiting for " + prev.host);
                updateNotification(label);
            }
            return START_NOT_STICKY;
        }

        if (ACTION_START.equals(intent.getAction())) {
            String host = intent.getStringExtra(EXTRA_HOST);
            int port = intent.getIntExtra(EXTRA_PORT, 19850);
            boolean smooth = intent.getBooleanExtra(EXTRA_SMOOTH, false);
            String pin = intent.getStringExtra(EXTRA_PIN);
            if (pin == null) {
                pin = "";
            } else {
                pin = pin.trim();
            }
            if (host == null || host.trim().isEmpty()) {
                sStatus = new Status(false, false, false, false, "", port, smooth, 0, 0, 0, 0.0, "Host IP empty");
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

            active = new Playback(this, host, port, smooth, pin, startId);
            meters = active.meters;
            acquireLocks();
            registerNoisyReceiver();
            sStatus = new Status(true, false, false, false, host, port, smooth, 0, 0, 0, 0.0, "");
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

    private void stopBridge(Stop reason) {
        if (active == null) return;
        active.requestStop(reason);
        active = null;
        lastNotifText = "";
        meters = new Meters();
        unregisterNoisyReceiver();
        releaseLocks();
        Status prev = sStatus;
        sStatus = new Status(false, false, false, false, prev.host, prev.port, prev.smooth,
                prev.rxFrames, prev.lostFrames, prev.droppedFrames, 0.0, prev.error);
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

    private static AudioTrack createAudioTrack(int targetFrames) {
        int minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf, FRAME_PCM_BYTES * Math.max(2, targetFrames));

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
        volatile boolean muted;
        int startId;
        MediaCodec codec;
        AudioTrack track;
        long rxFrames;
        long lostFrames;
        long droppedFrames;

        Playback(AudioBridgeService service, String host, int port, boolean smooth, String pin, int startId) {
            super(host, port, smooth, pin);
            this.service = service;
            this.startId = startId;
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
                if (service.active != session || snapshot.muted != session.muted || snapshot.smooth != session.smooth) return;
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
                sStatus = new Status(false, false, false, false, session.host, session.port, session.smooth,
                        session.rxFrames, session.lostFrames, session.droppedFrames, 0.0, error);
                service.stopForeground(STOP_FOREGROUND_REMOVE);
                service.stopSelf(session.startId);
            }
        }

        @Override
        void stream() throws IOException {
            long bytesWindow = 0;
            long connectStartMs = SystemClock.elapsedRealtime();
            long lastStatsMs = connectStartMs;
            long lastRxMs = 0;
            long lastAudioRxMs = 0;
            long idleSinceMs = 0;
            long expectedSeq = -1;
            boolean idle = false;
            boolean paused = false;
            boolean localMuted = false;
            boolean primed = false;
            double kbps = 0.0;
            boolean wifiReleased = false;
            boolean keepWifiLockForSession = false;
            IdleRecovery recovery = new IdleRecovery();

            codec = createOpusDecoder();
            // Reserve both profiles so switching never tears down the UDP subscription.
            track = createAudioTrack(4);
            int bufferFrames = -1;
            track.play();

            byte[] rxBuf = new byte[HEADER_BYTES + MAX_PAYLOAD];
            byte[] pcmBuf = new byte[FRAME_PCM_BYTES * 2];
            DatagramPacket pkt = new DatagramPacket(rxBuf, rxBuf.length);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            TreeMap<Long, byte[]> jitter = new TreeMap<Long, byte[]>();
            long ptsUs = 0;

            while (running()) {
                int targetFrames = smooth ? 4 : 2;
                int maxFrames = targetFrames + 3;
                if (targetFrames != bufferFrames) {
                    track.setBufferSizeInFrames(targetFrames * SAMPLE_RATE / 50);
                    bufferFrames = targetFrames;
                }
                /* Adaptive timeout: 250 ms idle, 10 ms active, 1 ms drain. */
                int firstWaitMs = (connected && idle) ? TIMEOUT_IDLE_MS : TIMEOUT_ACTIVE_MS;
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
                    int payloadLen = readU16Le(rxBuf, 12);

                    if (magic != MAGIC || version != VERSION || payloadLen > MAX_PAYLOAD
                            || HEADER_BYTES + payloadLen > len) {
                        continue;
                    }

                    connected = true;
                    lastRxMs = SystemClock.elapsedRealtime();
                    recovery.received();
                    bytesWindow += len;

                    if (expectedSeq >= 0) {
                        long back = (expectedSeq - seq) & 0xFFFFFFFFL;
                        if (seq == 0 || (back > 100L && back < 0x80000000L)) {
                            /* Sender restarted; reset sequence tracking and decoder buffers. */
                            expectedSeq = (seq + 1L) & 0xFFFFFFFFL;
                            jitter.clear();
                            codec.flush();
                            primed = false;
                        } else {
                            long diff = (seq - expectedSeq) & 0xFFFFFFFFL;
                            if (diff > 0 && diff < 1000L) {
                                lostFrames += diff;
                                expectedSeq = (seq + 1L) & 0xFFFFFFFFL;
                            } else if (diff == 0) {
                                expectedSeq = (seq + 1L) & 0xFFFFFFFFL;
                            } else if (diff >= 1000L && diff < 0x80000000L) {
                                expectedSeq = (seq + 1L) & 0xFFFFFFFFL;
                            }
                        }
                    } else {
                        expectedSeq = (seq + 1L) & 0xFFFFFFFFL;
                    }

                    boolean idleKeepalive = (flags & FLAG_KEEPALIVE) != 0 && !idle
                            && (lastAudioRxMs == 0 || lastRxMs - lastAudioRxMs >= AUTO_IDLE_MS);
                    if ((flags & FLAG_SILENCE_START) != 0 || idleKeepalive) {
                        if (!idle) {
                            idle = true;
                            idleSinceMs = lastRxMs;
                        }
                        primed = false;
                        meters.left = 0f;
                        meters.right = 0f;
                        jitter.clear();
                        if (!paused) {
                            track.pause();
                            track.flush();
                            paused = true;
                        }
                    } else if ((flags & FLAG_KEEPALIVE) != 0) {
                        /* Keepalive only; preserve idle state. */
                    } else if ((flags & FLAG_OPUS) != 0 && payloadLen > 0) {
                        if (idle) {
                            idle = false;
                            idleSinceMs = 0;
                            if (wifiReleased) {
                                service.main.post(new SetWifiLock(this, true));
                                wifiReleased = false;
                            }
                        }
                        lastAudioRxMs = lastRxMs;
                        if (paused && !muted) {
                            track.play();
                            paused = false;
                        }
                        byte[] copy = new byte[payloadLen];
                        System.arraycopy(rxBuf, HEADER_BYTES, copy, 0, payloadLen);
                        jitter.put(seq, copy);
                        rxFrames++;

                        while (jitter.size() > maxFrames) {
                            Map.Entry<Long, byte[]> oldest = jitter.pollFirstEntry();
                            if (oldest != null) {
                                droppedFrames++;
                            }
                        }
                    }
                }

                if (!running()) break;

                long nowMs = SystemClock.elapsedRealtime();
                long receiveGapMs = nowMs - lastRxMs;
                int health = connected
                        ? recovery.check(nowMs, receiveGapMs, idle || lastAudioRxMs == 0, wifiReleased)
                        : IdleRecovery.WAIT;
                if (health == IdleRecovery.PROBE) {
                    Log.i(TAG, "Idle connection probe after " + receiveGapMs
                            + " ms without a reply, Wi-Fi lock released=" + wifiReleased);
                    if (wifiReleased) {
                        service.main.post(new SetWifiLock(this, true));
                        wifiReleased = false;
                        keepWifiLockForSession = true;
                    }
                    probeHost();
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
                    meters.left = 0f;
                    meters.right = 0f;
                    jitter.clear();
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

                if (!primed && jitter.size() >= targetFrames) {
                    primed = true;
                }

                while (primed && !jitter.isEmpty()) {
                    int inIdx = codec.dequeueInputBuffer(0);
                    if (inIdx < 0) {
                        break;
                    }
                    Map.Entry<Long, byte[]> entry = jitter.pollFirstEntry();
                    if (entry == null) {
                        break;
                    }
                    byte[] opusData = entry.getValue();
                    ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                    if (inBuf != null) {
                        inBuf.clear();
                        inBuf.put(opusData);
                        codec.queueInputBuffer(inIdx, 0, opusData.length, ptsUs, 0);
                        ptsUs += 20000L;
                    }
                }

                boolean wantMute = muted;
                if (wantMute != localMuted) {
                    localMuted = wantMute;
                    if (localMuted) {
                        meters.left = 0f;
                        meters.right = 0f;
                        if (!paused) {
                            track.pause();
                            track.flush();
                            paused = true;
                        }
                    } else if (!idle && paused) {
                        track.play();
                        paused = false;
                    }
                }

                for (;;) {
                    int outIdx = codec.dequeueOutputBuffer(info, 0);
                    if (outIdx < 0) {
                        break;
                    }
                    ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0 && !idle) {
                        if (pcmBuf.length < info.size) {
                            pcmBuf = new byte[info.size];
                        }
                        outBuf.position(info.offset);
                        outBuf.get(pcmBuf, 0, info.size);
                        updateMeters(meters, pcmBuf, info.size, localMuted);
                        if (!localMuted) {
                            int off = 0;
                            while (off < info.size && running() && !idle && !muted) {
                                int w = track.write(pcmBuf, off, info.size - off);
                                if (w <= 0) {
                                    break;
                                }
                                off += w;
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                }

                nowMs = SystemClock.elapsedRealtime();
                if (nowMs - lastStatsMs >= 1000L) {
                    double elapsedS = (nowMs - lastStatsMs) / 1000.0;
                    kbps = ((bytesWindow * 8.0) / 1000.0) / elapsedS;
                    bytesWindow = 0;
                    lastStatsMs = nowMs;

                    Status snapshot = new Status(true, connected, idle, localMuted, host, port, smooth,
                            rxFrames, lostFrames, droppedFrames, kbps, "");

                    String stateLabel = !connected ? ("Waiting for " + host)
                            : localMuted ? ("Muted · " + host)
                            : idle ? "Idle · silence"
                            : ("Streaming · " + host + (smooth ? " (Smooth)" : " (Low latency)"));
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
                if (track != null) track.release();
            }
        }
    }
}
