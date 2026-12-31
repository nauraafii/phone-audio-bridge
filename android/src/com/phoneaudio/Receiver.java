package com.phoneaudio;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.Build;
import android.os.Process;

import java.io.IOException;
import java.io.InputStream;

public final class Receiver {
    private static final String SOCKET_NAME = "phoneaudio";
    private static final int MAGIC = 0x5042;
    private static final int VERSION = 2;
    private static final int FLAG_KEEPALIVE = 0x02;
    private static final int FLAG_SILENCE_START = 0x04;

    private static final int SAMPLE_RATE = 48000;
    private static final int HEADER_BYTES = 16;
    private static final int PCM_BYTES = 1920; /* 10 ms * 48 kHz * 2 ch * 2 B */
    private static final int PACKET_BYTES = HEADER_BYTES + PCM_BYTES;
    private static final int MAX_PAYLOAD = 4096;
    private static final int DRIFT_LIMIT_BYTES = PACKET_BYTES * 4; /* ~40 ms */

    private Receiver() {}

    private static int readU16Le(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8);
    }

    private static long readU32Le(byte[] b, int off) {
        return ((long) (b[off] & 0xFF))
                | ((long) (b[off + 1] & 0xFF) << 8)
                | ((long) (b[off + 2] & 0xFF) << 16)
                | ((long) (b[off + 3] & 0xFF) << 24);
    }

    private static boolean readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                return false;
            }
            off += n;
        }
        return true;
    }

    private static AudioTrack createAudioTrack() {
        int minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf, PCM_BYTES * 2);

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();

        AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build();

        AudioTrack.Builder builder = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM);

        if (Build.VERSION.SDK_INT >= 26) {
            builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
        }
        return builder.build();
    }

    public static void main(String[] args) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (IllegalArgumentException | SecurityException ignored) {
        }
        LocalServerSocket server = null;
        LocalSocket client = null;
        AudioTrack track = null;
        int exitCode = 0;

        try {
            server = new LocalServerSocket(SOCKET_NAME);
            System.out.println("PHONE_AUDIO_READY");
            System.out.flush();

            client = server.accept();
            InputStream in = client.getInputStream();

            track = createAudioTrack();
            track.play();
            boolean paused = false;

            byte[] header = new byte[HEADER_BYTES];
            byte[] payload = new byte[MAX_PAYLOAD];
            long frames = 0;
            long dropped = 0;
            long expectedSeq = -1;
            long gaps = 0;

            while (readFully(in, header, HEADER_BYTES)) {
                int magic = readU16Le(header, 0);
                int version = header[2] & 0xFF;
                int flags = header[3] & 0xFF;
                long seq = readU32Le(header, 4);
                int payloadLen = readU16Le(header, 12);

                if (magic != MAGIC || version != VERSION || payloadLen > MAX_PAYLOAD) {
                    System.err.println("receiver: invalid header magic=0x"
                            + Integer.toHexString(magic) + " v=" + version + " len=" + payloadLen);
                    break;
                }

                if (payloadLen > 0 && !readFully(in, payload, payloadLen)) {
                    break;
                }

                if (expectedSeq >= 0 && seq != expectedSeq) {
                    gaps++;
                }
                expectedSeq = (seq + 1L) & 0xFFFFFFFFL;

                if ((flags & FLAG_SILENCE_START) != 0) {
                    if (!paused) {
                        track.pause();
                        track.flush();
                        paused = true;
                    }
                    continue;
                }
                if ((flags & FLAG_KEEPALIVE) != 0 || payloadLen == 0) {
                    continue;
                }

                if (paused) {
                    track.play();
                    paused = false;
                }

                /* Drift guard: drop queued frames if socket backlog exceeds ~40 ms. */
                if (in.available() > DRIFT_LIMIT_BYTES) {
                    dropped++;
                    continue;
                }

                int written = 0;
                while (written < payloadLen) {
                    int w = track.write(payload, written, payloadLen - written);
                    if (w == AudioTrack.ERROR_DEAD_OBJECT) {
                        try {
                            track.stop();
                        } catch (RuntimeException ignored) {
                        }
                        track.release();
                        track = createAudioTrack();
                        track.play();
                        paused = false;
                        System.err.println("receiver: recreated AudioTrack after route change");
                        break;
                    }
                    if (w <= 0) {
                        throw new IOException("AudioTrack.write returned " + w);
                    }
                    written += w;
                }
                frames++;
            }

            System.err.println("receiver: done frames=" + frames
                    + " dropped=" + dropped + " gaps=" + gaps);
        } catch (IOException e) {
            System.err.println("receiver: I/O error: " + e.getMessage());
            exitCode = 1;
        } finally {
            if (track != null) {
                try {
                    track.stop();
                } catch (RuntimeException ignored) {
                }
                track.release();
            }
            if (client != null) {
                try {
                    client.close();
                } catch (IOException ignored) {
                }
            }
            if (server != null) {
                try {
                    server.close();
                } catch (IOException ignored) {
                }
            }
        }
        /* Exit explicitly so Android app_process binder/audio threads do not linger. */
        System.exit(exitCode);
    }
}
