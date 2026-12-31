package com.phoneaudio.app;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.PortUnreachableException;
import java.net.SocketTimeoutException;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicReference;

/** One worker owns one connected UDP socket, including its final control packets. */
abstract class SessionWorker implements Runnable {
    // Avoid synthetic enum constructor parameters unsupported by the bundled D8.
    static final class Stop {
        static final Stop USER = new Stop();
        static final Stop REPLACED = new Stop();
        static final Stop DENIED = new Stop();
        static final Stop HOST_BYE = new Stop();
        static final Stop LOST = new Stop();
        static final Stop FAILURE = new Stop();

        private Stop() {}
    }

    private static final byte[] BYE = "PAB_BYE\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] PING = "PAB_PING\n".getBytes(StandardCharsets.US_ASCII);
    private static final ScheduledExecutorService WATCHDOG =
            Executors.newSingleThreadScheduledExecutor(new WatchdogFactory());

    private static final class WatchdogFactory implements ThreadFactory {
        @Override public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "BridgeStopWatchdog");
            thread.setDaemon(true);
            return thread;
        }
    }

    final String host;
    final int port;
    volatile boolean smooth;
    boolean connected;
    private final byte[] subscribe;
    private final DatagramPacket pingPacket = new DatagramPacket(PING, PING.length);
    private final AtomicReference<Stop> stop = new AtomicReference<>();
    private volatile DatagramSocket socket;
    private InetAddress address;
    private volatile Thread worker;
    private long lastSubNs;
    private long lastUplinkNs;
    private boolean subscribed;
    private boolean probeRequested;
    private int timeout;

    SessionWorker(String host, int port, boolean smooth, String pin) {
        this.host = host;
        this.port = port;
        this.smooth = smooth;
        subscribe = (pin.isEmpty() ? "PAB_SUB\n" : "PAB_SUB " + pin + "\n")
                .getBytes(StandardCharsets.US_ASCII);
    }

    final boolean running() {
        return stop.get() == null;
    }

    final void requestStop(Stop reason) {
        if (!stop.compareAndSet(null, reason)) return;
        WATCHDOG.schedule(new ForceClose(this), 750, TimeUnit.MILLISECONDS);
    }

    private static final class ForceClose implements Runnable {
        private final SessionWorker session;

        ForceClose(SessionWorker session) {
            this.session = session;
        }

        @Override public void run() {
            DatagramSocket current = session.socket;
            if (current != null) current.close();
            Thread thread = session.worker;
            if (thread != null) thread.interrupt();
        }
    }

    final void probeHost() {
        probeRequested = true;
    }

    final void reopenSocket() throws IOException {
        // Bind the replacement before closing the old one so their ports differ.
        DatagramSocket previous = socket;
        DatagramSocket replacement = new DatagramSocket();
        boolean ready = false;
        try {
            replacement.setReceiveBufferSize(65536);
            try {
                // DSCP EF (0xB8) marks uplink packets for WMM AC_VO priority.
                replacement.setTrafficClass(0xB8);
            } catch (SocketException ignored) {
                // Some restricted interfaces ignore IP_TOS; proceed normally.
            }
            replacement.connect(address, port);
            if (previous != null) sendSubscribe(replacement, System.nanoTime());
            ready = true;
        } finally {
            if (!ready) replacement.close();
        }
        socket = replacement;
        if (previous != null) previous.close();
        timeout = 0;
    }

    private void sendSubscribe(DatagramSocket target, long now) throws IOException {
        target.send(new DatagramPacket(subscribe, subscribe.length));
        probeRequested = false;
        lastSubNs = now;
        lastUplinkNs = now;
        subscribed = true;
    }

    /** Sends a tiny uplink tickle (no host reply) to prevent Wi-Fi PSM deep sleep. */
    final boolean maybeSendUplinkTickle(long nowNs, long intervalNs) {
        DatagramSocket current = socket;
        if (!connected || !running() || current == null || current.isClosed()) return false;
        if (intervalNs > 0 && nowNs - lastUplinkNs < intervalNs) return false;
        try {
            pingPacket.setLength(PING.length);
            current.send(pingPacket);
            lastUplinkNs = nowNs;
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    /** Returns false on timeout, a transient socket failure, or terminal control. */
    final boolean receive(DatagramPacket packet, int waitMs) throws IOException {
        try {
            long now = System.nanoTime();
            if (probeRequested || !subscribed || now - lastSubNs >= 2_000_000_000L) {
                sendSubscribe(socket, now);
            }
            if (timeout != waitMs) {
                socket.setSoTimeout(waitMs);
                timeout = waitMs;
            }
            packet.setLength(packet.getData().length);
            socket.receive(packet);
        } catch (SocketTimeoutException ignored) {
            return false;
        } catch (SocketException error) {
            if (!running()) return false;
            if (!connected) throw error;
            // A network outage or ICMP from a restarting host is provisional.
            // Keep the established session until its liveness deadline.
            try {
                Thread.sleep(Math.min(waitMs, 50));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return false;
        }
        if (packet.getLength() > 0 && packet.getData()[0] == 'P') {
            String control = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.US_ASCII);
            if ("PAB_DENY\n".equals(control)) stop.compareAndSet(null, Stop.DENIED);
            if ("PAB_HOST_BYE\n".equals(control)) stop.compareAndSet(null, Stop.HOST_BYE);
            if (!"PAB_ACK\n".equals(control)) return false;
            connected = true;
        }
        return running();
    }

    @Override
    public final void run() {
        worker = Thread.currentThread();
        String error = "";
        try {
            address = InetAddress.getByName(host);
            if (!running()) return;
            reopenSocket();
            if (running()) stream();
        } catch (PortUnreachableException e) {
            stop.compareAndSet(null, Stop.LOST);
            error = connected ? "Host disconnected" : "Host unreachable";
        } catch (Exception e) {
            if (stop.compareAndSet(null, Stop.FAILURE)) {
                error = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            }
        } finally {
            Stop reason = stop.get();
            if (reason == Stop.DENIED) error = "Invalid PIN";
            if (reason == Stop.HOST_BYE) error = "Host disconnected";
            if (reason == Stop.LOST && error.isEmpty()) {
                error = connected ? "Connection lost" : "Host unreachable";
            }
            if (socket != null) {
                try {
                    if (subscribed && reason != Stop.DENIED && reason != Stop.HOST_BYE) {
                        sendBye(reason == Stop.USER ? 3 : 1);
                    }
                } finally {
                    socket.close();
                    socket = null;
                }
            }
            worker = null;
            finished(error);
        }
    }

    private void sendBye(int count) {
        for (int i = 0; i < count && !socket.isClosed(); i++) {
            try {
                if (i > 0) Thread.sleep(10);
                socket.send(new DatagramPacket(BYE, BYE.length));
            } catch (IOException ignored) {
                // The host subscription timeout remains the fallback.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    abstract void stream() throws IOException;
    abstract void finished(String error);
}
