package com.phoneaudio.app;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.PortUnreachableException;
import java.net.SocketTimeoutException;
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
    private final AtomicReference<Stop> stop = new AtomicReference<>();
    private volatile DatagramSocket socket;
    private volatile Thread worker;
    private long lastSubNs;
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

    /** Returns false on timeout or terminal control. The socket filters the peer. */
    final boolean receive(DatagramPacket packet, int waitMs) throws IOException {
        long now = System.nanoTime();
        if (probeRequested || !subscribed || now - lastSubNs >= 2_000_000_000L) {
            socket.send(new DatagramPacket(subscribe, subscribe.length));
            probeRequested = false;
            lastSubNs = now;
            subscribed = true;
        }
        if (timeout != waitMs) {
            socket.setSoTimeout(waitMs);
            timeout = waitMs;
        }
        packet.setLength(packet.getData().length);
        try {
            socket.receive(packet);
        } catch (SocketTimeoutException ignored) {
            return false;
        }
        if (packet.getLength() > 0 && packet.getData()[0] == 'P') {
            String control = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.US_ASCII);
            if ("PAB_DENY\n".equals(control)) stop.set(Stop.DENIED);
            if ("PAB_HOST_BYE\n".equals(control)) stop.set(Stop.HOST_BYE);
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
            InetAddress address = InetAddress.getByName(host);
            if (!running()) return;
            socket = new DatagramSocket();
            socket.setReceiveBufferSize(65536);
            socket.connect(address, port);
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
