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
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.PortUnreachableException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class AudioBridgeService extends Service {
    public static final String ACTION_START = "com.phoneaudio.app.START";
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
    private static final long SUB_INTERVAL_MS = 2000L;
    private static final long CONNECT_TIMEOUT_MS = 6000L;
    private static final long CONN_TIMEOUT_MS = 5000L;
    private static final long AUTO_IDLE_MS = 600L;
    private static final long WIFI_LOCK_RELEASE_MS = 10000L;
    private static final int TIMEOUT_ACTIVE_MS = 10;
    private static final int TIMEOUT_IDLE_MS = 250;
    private static final int TIMEOUT_DRAIN_MS = 1;
    private static final int MAX_BURST_DRAIN = 8;

    private static final byte[] MSG_BYE = "PAB_BYE\n".getBytes(StandardCharsets.US_ASCII);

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
    private static volatile float sLevelL = 0f;
    private static volatile float sLevelR = 0f;

    public static Status getSnapshot() {
        return sStatus;
    }

    public static float getLevelL() {
        return sLevelL;
    }

    public static float getLevelR() {
        return sLevelR;
    }

    private final AtomicInteger sessionGen = new AtomicInteger(0);
    private volatile int activeGen = 0;
    private volatile DatagramSocket activeSocket = null;
    private volatile boolean running = false;
    private volatile boolean muted = false;
    private volatile String lastNotifText = "";
    private Thread workerThread;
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
                if (service.running && !service.muted) {
                    service.muted = true;
                    sLevelL = 0f;
                    sLevelR = 0f;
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
            stopBridge();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_TOGGLE_MUTE.equals(intent.getAction())) {
            muted = !muted;
            if (muted) {
                sLevelL = 0f;
                sLevelR = 0f;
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
                stopSelf();
                return START_NOT_STICKY;
            }
            host = host.trim();

            String initLabel = "Connecting to " + host + ":" + port;
            lastNotifText = initLabel;
            Notification notif = buildNotification(initLabel);
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIF_ID, notif);
            }

            stopBridge();
            startBridge(host, port, smooth, pin);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        stopBridge();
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
        if (nm != null && running) {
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

    private static final class WorkerRunnable implements Runnable {
        private final AudioBridgeService service;
        private final int gen;
        private final String host;
        private final int port;
        private final boolean smooth;
        private final String pin;

        WorkerRunnable(AudioBridgeService service, int gen, String host, int port,
                       boolean smooth, String pin) {
            this.service = service;
            this.gen = gen;
            this.host = host;
            this.port = port;
            this.smooth = smooth;
            this.pin = pin;
        }

        @Override
        public void run() {
            service.runLoop(gen, host, port, smooth, pin);
        }
    }

    private void startBridge(String host, int port, boolean smooth, String pin) {
        int gen = sessionGen.incrementAndGet();
        activeGen = gen;
        running = true;
        muted = false;
        sLevelL = 0f;
        sLevelR = 0f;
        acquireLocks();
        registerNoisyReceiver();
        sStatus = new Status(true, false, false, false, host, port, smooth, 0, 0, 0, 0.0, "");
        workerThread = new Thread(new WorkerRunnable(this, gen, host, port, smooth, pin), "AudioBridgeWorker");
        workerThread.start();
    }

    private void stopBridge() {
        activeGen = sessionGen.incrementAndGet();
        running = false;
        muted = false;
        lastNotifText = "";
        sLevelL = 0f;
        sLevelR = 0f;
        DatagramSocket sock = activeSocket;
        activeSocket = null;
        if (sock != null) {
            sock.close();
        }
        unregisterNoisyReceiver();
        Thread t = workerThread;
        workerThread = null;
        if (t != null) {
            t.interrupt();
            try {
                t.join(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        releaseLocks();
        Status prev = sStatus;
        if (prev.running) {
            sStatus = new Status(false, false, false, false, prev.host, prev.port, prev.smooth,
                    prev.rxFrames, prev.lostFrames, prev.droppedFrames, 0.0, prev.error);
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

    private static void updateMeters(byte[] pcm, int length, boolean silence) {
        if (silence || length < 4) {
            sLevelL = 0f;
            sLevelR = 0f;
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
        sLevelL = rmsToNormalized(sumL, frames);
        sLevelR = rmsToNormalized(sumR, frames);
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

    private void runLoop(int gen, String host, int port, boolean smooth, String pin) {
        int targetFrames = smooth ? 4 : 2; /* ~80 ms vs ~40 ms */
        int maxFrames = targetFrames + 3;
        byte[] subMsg = (pin != null && !pin.isEmpty()
                ? ("PAB_SUB " + pin + "\n") : "PAB_SUB\n").getBytes(StandardCharsets.US_ASCII);

        DatagramSocket socket = null;
        MediaCodec codec = null;
        AudioTrack track = null;
        InetAddress serverAddr = null;

        long rxFrames = 0;
        long lostFrames = 0;
        long droppedFrames = 0;
        long bytesWindow = 0;
        long connectStartMs = SystemClock.elapsedRealtime();
        long lastStatsMs = connectStartMs;
        long lastSubMs = 0;
        long lastRxMs = 0;
        long lastAudioRxMs = 0;
        long idleSinceMs = 0;
        long expectedSeq = -1;
        int curTimeoutMs = -1;
        boolean connected = false;
        boolean idle = false;
        boolean paused = false;
        boolean localMuted = false;
        boolean primed = false;
        boolean authDenied = false;
        boolean hostBye = false;
        boolean autoStop = false;
        double kbps = 0.0;
        String error = "";

        try {
            serverAddr = InetAddress.getByName(host);
            socket = new DatagramSocket();
            socket.setReceiveBufferSize(65536);
            /* Connect UDP socket so kernel filters source IP/port and reports ICMP PortUnreachable. */
            socket.connect(serverAddr, port);
            socket.setSoTimeout(TIMEOUT_ACTIVE_MS);
            curTimeoutMs = TIMEOUT_ACTIVE_MS;
            if (gen != activeGen) {
                return;
            }
            activeSocket = socket;

            codec = createOpusDecoder();
            track = createAudioTrack(targetFrames);
            track.play();

            byte[] rxBuf = new byte[HEADER_BYTES + MAX_PAYLOAD];
            byte[] pcmBuf = new byte[FRAME_PCM_BYTES * 2];
            DatagramPacket pkt = new DatagramPacket(rxBuf, rxBuf.length);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            TreeMap<Long, byte[]> jitter = new TreeMap<Long, byte[]>();
            long ptsUs = 0;

            while (running && gen == activeGen) {
                long nowMs = SystemClock.elapsedRealtime();
                if (nowMs - lastSubMs >= SUB_INTERVAL_MS) {
                    try {
                        socket.send(new DatagramPacket(subMsg, subMsg.length));
                    } catch (PortUnreachableException e) {
                        error = connected ? "Host disconnected" : "Host unreachable";
                        hostBye = true;
                        autoStop = true;
                        running = false;
                        break;
                    }
                    lastSubMs = nowMs;
                }

                /* Adaptive timeout: 250 ms while idle (25x fewer CPU wakeups), 10 ms active, 1 ms drain. */
                int firstWaitMs = (connected && idle) ? TIMEOUT_IDLE_MS : TIMEOUT_ACTIVE_MS;
                for (int b = 0; b < MAX_BURST_DRAIN && running && gen == activeGen; b++) {
                    int wantTimeout = (b == 0) ? firstWaitMs : TIMEOUT_DRAIN_MS;
                    if (curTimeoutMs != wantTimeout) {
                        socket.setSoTimeout(wantTimeout);
                        curTimeoutMs = wantTimeout;
                    }
                    try {
                        pkt.setLength(rxBuf.length);
                        socket.receive(pkt);
                    } catch (PortUnreachableException e) {
                        error = connected ? "Host disconnected" : "Host unreachable";
                        hostBye = true;
                        autoStop = true;
                        running = false;
                        break;
                    } catch (SocketTimeoutException ignored) {
                        break;
                    }

                    /* Strictly validate sender IP and port (defense-in-depth alongside socket.connect). */
                    if (!serverAddr.equals(pkt.getAddress()) || pkt.getPort() != port) {
                        continue;
                    }

                    int len = pkt.getLength();
                    if (len >= 12 && rxBuf[0] == 'P' && rxBuf[1] == 'A' && rxBuf[2] == 'B'
                            && rxBuf[3] == '_' && rxBuf[4] == 'H' && rxBuf[5] == 'O'
                            && rxBuf[6] == 'S' && rxBuf[7] == 'T' && rxBuf[8] == '_'
                            && rxBuf[9] == 'B' && rxBuf[10] == 'Y' && rxBuf[11] == 'E') {
                        error = "Host disconnected";
                        hostBye = true;
                        autoStop = true;
                        running = false;
                        break;
                    }
                    if (len >= 8 && rxBuf[0] == 'P' && rxBuf[1] == 'A' && rxBuf[2] == 'B'
                            && rxBuf[3] == '_' && rxBuf[4] == 'D' && rxBuf[5] == 'E'
                            && rxBuf[6] == 'N' && rxBuf[7] == 'Y') {
                        error = "Invalid PIN";
                        authDenied = true;
                        autoStop = true;
                        running = false;
                        break;
                    }
                    if (len >= 7 && rxBuf[0] == 'P' && rxBuf[1] == 'A' && rxBuf[2] == 'B' && rxBuf[3] == '_') {
                        connected = true;
                        lastRxMs = SystemClock.elapsedRealtime();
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

                    if ((flags & FLAG_SILENCE_START) != 0) {
                        if (!idle) {
                            idle = true;
                            idleSinceMs = lastRxMs;
                        }
                        primed = false;
                        sLevelL = 0f;
                        sLevelR = 0f;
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
                            acquireWifiLock();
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

                if (authDenied || hostBye || autoStop || !running) {
                    break;
                }

                nowMs = SystemClock.elapsedRealtime();
                if (!connected && (nowMs - connectStartMs) >= CONNECT_TIMEOUT_MS) {
                    error = "Host unreachable";
                    autoStop = true;
                    running = false;
                    break;
                }
                if (connected && (nowMs - lastRxMs) > CONN_TIMEOUT_MS) {
                    error = "Connection lost";
                    autoStop = true;
                    running = false;
                    break;
                }

                /* Auto-pause fallback if SILENCE_START UDP packet was lost. */
                if (connected && !idle && lastAudioRxMs > 0 && (nowMs - lastAudioRxMs) > AUTO_IDLE_MS) {
                    idle = true;
                    idleSinceMs = nowMs;
                    primed = false;
                    sLevelL = 0f;
                    sLevelR = 0f;
                    jitter.clear();
                    if (!paused) {
                        track.pause();
                        track.flush();
                        paused = true;
                    }
                }

                /* Release low-latency WifiLock after prolonged silence to save phone battery. */
                if (idle && idleSinceMs > 0 && (nowMs - idleSinceMs) >= WIFI_LOCK_RELEASE_MS) {
                    releaseWifiLock();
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
                        sLevelL = 0f;
                        sLevelR = 0f;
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
                        updateMeters(pcmBuf, info.size, localMuted);
                        if (!localMuted) {
                            int off = 0;
                            while (off < info.size && running && !idle && !muted) {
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

                    sStatus = new Status(true, connected, idle, localMuted, host, port, smooth,
                            rxFrames, lostFrames, droppedFrames, kbps, "");

                    String stateLabel = !connected ? ("Waiting for " + host)
                            : localMuted ? ("Muted · " + host)
                            : idle ? "Idle · silence"
                            : ("Streaming · " + host + (smooth ? " (Smooth)" : " (Low latency)"));
                    updateNotification(stateLabel);
                }
            }
        } catch (Exception e) {
            if (gen == activeGen && running) {
                error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                autoStop = true;
                Log.e(TAG, "Bridge error", e);
            }
        } finally {
            if (activeSocket == socket) {
                activeSocket = null;
            }
            if (socket != null && serverAddr != null && !authDenied && !hostBye && !socket.isClosed()) {
                try {
                    socket.send(new DatagramPacket(MSG_BYE, MSG_BYE.length));
                } catch (IOException ignored) {
                }
            }
            if (socket != null) {
                socket.close();
            }
            if (codec != null) {
                try {
                    codec.stop();
                } catch (RuntimeException ignored) {
                }
                codec.release();
            }
            if (track != null) {
                try {
                    track.stop();
                } catch (RuntimeException ignored) {
                }
                track.release();
            }
            if (gen == activeGen) {
                running = false;
                muted = false;
                lastNotifText = "";
                sLevelL = 0f;
                sLevelR = 0f;
                unregisterNoisyReceiver();
                releaseLocks();
                sStatus = new Status(false, false, false, false, host, port, smooth,
                        rxFrames, lostFrames, droppedFrames, 0.0, error);
                if (autoStop) {
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                }
            }
        }
    }
}
