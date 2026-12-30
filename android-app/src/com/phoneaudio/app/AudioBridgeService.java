package com.phoneaudio.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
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
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

public final class AudioBridgeService extends Service {
    public static final String ACTION_START = "com.phoneaudio.app.START";
    public static final String ACTION_STOP = "com.phoneaudio.app.STOP";
    public static final String ACTION_TOGGLE_MUTE = "com.phoneaudio.app.TOGGLE_MUTE";
    public static final String EXTRA_HOST = "host";
    public static final String EXTRA_PORT = "port";
    public static final String EXTRA_SMOOTH = "smooth";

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
    private static final long CONN_TIMEOUT_MS = 6500L;

    private static final byte[] MSG_SUB = "PAB_SUB\n".getBytes(StandardCharsets.US_ASCII);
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

    private volatile boolean running = false;
    private volatile boolean muted = false;
    private volatile String lastNotifText = "";
    private Thread workerThread;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;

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
            startBridge(host, port, smooth);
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

    private void acquireLocks() {
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null && wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneAudioBridge::WakeLock");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        }
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null && wifiLock == null) {
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "PhoneAudioBridge::WifiLock");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        }
    }

    private void releaseLocks() {
        if (wifiLock != null && wifiLock.isHeld()) {
            wifiLock.release();
        }
        wifiLock = null;
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        wakeLock = null;
    }

    private static final class WorkerRunnable implements Runnable {
        private final AudioBridgeService service;
        private final String host;
        private final int port;
        private final boolean smooth;

        WorkerRunnable(AudioBridgeService service, String host, int port, boolean smooth) {
            this.service = service;
            this.host = host;
            this.port = port;
            this.smooth = smooth;
        }

        @Override
        public void run() {
            service.runLoop(host, port, smooth);
        }
    }

    private void startBridge(String host, int port, boolean smooth) {
        running = true;
        muted = false;
        sLevelL = 0f;
        sLevelR = 0f;
        acquireLocks();
        sStatus = new Status(true, false, false, false, host, port, smooth, 0, 0, 0, 0.0, "");
        workerThread = new Thread(new WorkerRunnable(this, host, port, smooth), "AudioBridgeWorker");
        workerThread.start();
    }

    private void stopBridge() {
        running = false;
        muted = false;
        lastNotifText = "";
        sLevelL = 0f;
        sLevelR = 0f;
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

    private void runLoop(String host, int port, boolean smooth) {
        int targetFrames = smooth ? 4 : 2; /* ~80 ms vs ~40 ms */
        int maxFrames = targetFrames + 3;

        DatagramSocket socket = null;
        MediaCodec codec = null;
        AudioTrack track = null;
        InetAddress serverAddr = null;

        long rxFrames = 0;
        long lostFrames = 0;
        long droppedFrames = 0;
        long bytesWindow = 0;
        long lastStatsMs = SystemClock.elapsedRealtime();
        long lastSubMs = 0;
        long lastRxMs = 0;
        long expectedSeq = -1;
        boolean connected = false;
        boolean idle = false;
        boolean paused = false;
        boolean localMuted = false;
        boolean primed = false;
        double kbps = 0.0;
        String error = "";

        try {
            serverAddr = InetAddress.getByName(host);
            socket = new DatagramSocket();
            socket.setSoTimeout(10);
            socket.setReceiveBufferSize(65536);

            codec = createOpusDecoder();
            track = createAudioTrack(targetFrames);
            track.play();

            byte[] rxBuf = new byte[HEADER_BYTES + MAX_PAYLOAD];
            byte[] pcmBuf = new byte[FRAME_PCM_BYTES * 2];
            DatagramPacket pkt = new DatagramPacket(rxBuf, rxBuf.length);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            TreeMap<Long, byte[]> jitter = new TreeMap<Long, byte[]>();
            long ptsUs = 0;

            while (running) {
                long nowMs = SystemClock.elapsedRealtime();
                if (nowMs - lastSubMs >= SUB_INTERVAL_MS) {
                    socket.send(new DatagramPacket(MSG_SUB, MSG_SUB.length, serverAddr, port));
                    lastSubMs = nowMs;
                }

                try {
                    pkt.setLength(rxBuf.length);
                    socket.receive(pkt);
                    int len = pkt.getLength();
                    if (len >= 7 && rxBuf[0] == 'P' && rxBuf[1] == 'A' && rxBuf[2] == 'B' && rxBuf[3] == '_') {
                        connected = true;
                        lastRxMs = SystemClock.elapsedRealtime();
                    } else if (len >= HEADER_BYTES) {
                        int magic = readU16Le(rxBuf, 0);
                        int version = rxBuf[2] & 0xFF;
                        int flags = rxBuf[3] & 0xFF;
                        long seq = readU32Le(rxBuf, 4);
                        int payloadLen = readU16Le(rxBuf, 12);

                        if (magic == MAGIC && version == VERSION && payloadLen <= MAX_PAYLOAD
                                && HEADER_BYTES + payloadLen <= len) {
                            connected = true;
                            lastRxMs = SystemClock.elapsedRealtime();
                            bytesWindow += len;

                            if (expectedSeq >= 0) {
                                long diff = (seq - expectedSeq) & 0xFFFFFFFFL;
                                if (diff > 0 && diff < 1000) {
                                    lostFrames += diff;
                                    expectedSeq = (seq + 1L) & 0xFFFFFFFFL;
                                } else if (diff == 0) {
                                    expectedSeq = (seq + 1L) & 0xFFFFFFFFL;
                                } else if (diff >= 1000 && diff < 0x80000000L) {
                                    expectedSeq = (seq + 1L) & 0xFFFFFFFFL;
                                }
                            } else {
                                expectedSeq = (seq + 1L) & 0xFFFFFFFFL;
                            }

                            if ((flags & FLAG_SILENCE_START) != 0) {
                                idle = true;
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
                                /* Keepalive only; keep audio paused if idle. */
                            } else if ((flags & FLAG_OPUS) != 0 && payloadLen > 0) {
                                idle = false;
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
                    }
                } catch (SocketTimeoutException ignored) {
                    /* Normal polling timeout */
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
                if (connected && nowMs - lastRxMs > CONN_TIMEOUT_MS) {
                    connected = false;
                    sLevelL = 0f;
                    sLevelR = 0f;
                }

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
            error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            Log.e(TAG, "Bridge error", e);
        } finally {
            if (socket != null && serverAddr != null) {
                try {
                    socket.send(new DatagramPacket(MSG_BYE, MSG_BYE.length, serverAddr, port));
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
            running = false;
            muted = false;
            sLevelL = 0f;
            sLevelR = 0f;
            releaseLocks();
            sStatus = new Status(false, false, false, false, host, port, smooth,
                    rxFrames, lostFrames, droppedFrames, 0.0, error);
        }
    }
}
