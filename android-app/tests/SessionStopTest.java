package com.phoneaudio.app;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

// javac --release 8 -d /tmp/classes android-app/{src/com/phoneaudio/app/SessionWorker,tests/SessionStopTest}.java
// java -ea -cp /tmp/classes com.phoneaudio.app.SessionStopTest
public final class SessionStopTest {
    private static final class Client extends SessionWorker {
        final CountDownLatch ack = new CountDownLatch(1);
        final Thread thread = new Thread(this);
        final int wait;
        final boolean probeOnFirstAck;
        String result;

        Client(DatagramSocket host, int wait) {
            this(host, wait, false);
        }

        Client(DatagramSocket host, int wait, boolean probeOnFirstAck) {
            super("127.0.0.1", host.getLocalPort(), false, "");
            this.wait = wait;
            this.probeOnFirstAck = probeOnFirstAck;
            thread.setDaemon(true);
            thread.start();
        }

        @Override void stream() throws IOException {
            DatagramPacket packet = new DatagramPacket(new byte[64], 64);
            while (running()) {
                if (receive(packet, wait) && connected && ack.getCount() > 0) {
                    if (probeOnFirstAck) probeHost();
                    ack.countDown();
                }
            }
        }

        @Override void finished(String error) {
            result = error;
        }

        void checkExit(String expected) throws InterruptedException {
            thread.join(1500);
            assert !thread.isAlive() && expected.equals(result) : result;
        }
    }

    private static DatagramPacket read(DatagramSocket host) throws IOException {
        DatagramPacket message = new DatagramPacket(new byte[64], 64);
        host.receive(message);
        return message;
    }

    private static String body(DatagramPacket p) {
        return new String(p.getData(), 0, p.getLength(), StandardCharsets.US_ASCII);
    }

    private static SocketAddress respond(DatagramSocket host, String text) throws IOException {
        DatagramPacket sub = read(host);
        assert "PAB_SUB\n".equals(body(sub));
        byte[] data = text.getBytes(StandardCharsets.US_ASCII);
        host.send(new DatagramPacket(data, data.length, sub.getSocketAddress()));
        return sub.getSocketAddress();
    }

    private static void disconnect(DatagramSocket host, int wait, int delay) throws Exception {
        Client client = new Client(host, wait);
        SocketAddress peer = respond(host, "PAB_ACK\n");
        assert client.ack.await(1, TimeUnit.SECONDS);
        client.smooth = true;
        Thread.sleep(delay);
        long start = System.nanoTime();
        client.requestStop(SessionWorker.Stop.USER);
        client.requestStop(SessionWorker.Stop.USER);
        for (int i = 0; i < 3; i++) {
            DatagramPacket p = read(host);
            while ("PAB_SUB\n".equals(body(p)) && peer.equals(p.getSocketAddress())) p = read(host);
            assert peer.equals(p.getSocketAddress()) && "PAB_BYE\n".equals(body(p));
            if (i == 0) {
                long ms = (System.nanoTime() - start) / 1_000_000;
                System.out.printf("receive timeout %d ms, stop at %d ms, first BYE %d ms%n", wait, delay, ms);
                assert ms < 500;
            }
        }
        client.checkExit("");
    }

    private static void reconnect(DatagramSocket host) throws Exception {
        Client old = new Client(host, 250);
        SocketAddress previous = respond(host, "PAB_ACK\n");
        assert old.ack.await(1, TimeUnit.SECONDS);
        old.requestStop(SessionWorker.Stop.USER);
        Client fresh = new Client(host, 10);
        SocketAddress current = null;
        for (int i = 0; i < 4; i++) {
            DatagramPacket p = read(host);
            if ("PAB_SUB\n".equals(body(p))) {
                current = p.getSocketAddress();
                byte[] ack = "PAB_ACK\n".getBytes(StandardCharsets.US_ASCII);
                host.send(new DatagramPacket(ack, ack.length, current));
            } else {
                assert previous.equals(p.getSocketAddress()) && "PAB_BYE\n".equals(body(p));
            }
        }
        old.checkExit("");
        assert fresh.ack.await(1, TimeUnit.SECONDS) && fresh.running();
        fresh.requestStop(SessionWorker.Stop.USER);
        for (int i = 0; i < 3; i++) assert current.equals(read(host).getSocketAddress());
        fresh.checkExit("");
    }

    private static void recoverFromClosedPort() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        int port;
        Client client;
        SocketAddress peer;
        try (DatagramSocket host = new DatagramSocket(0, loopback)) {
            port = host.getLocalPort();
            host.setSoTimeout(1200);
            client = new Client(host, 10, true);
            peer = respond(host, "PAB_ACK\n");
            assert client.ack.await(1, TimeUnit.SECONDS);
            assert peer.equals(read(host).getSocketAddress());
        }
        // Leave the port closed through at least one scheduled renewal. Linux
        // reports an ICMP port-unreachable on the connected client's socket.
        Thread.sleep(2500);
        assert client.running() : "An established session must survive transient ICMP";
        try (DatagramSocket host = new DatagramSocket(port, loopback)) {
            host.setSoTimeout(3500);
            assert peer.equals(respond(host, "PAB_HOST_BYE\n"));
            client.checkExit("Host disconnected");
        }
    }

    private static void testUplinkTickle(DatagramSocket host) throws Exception {
        final CountDownLatch ack = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        final boolean[] results = new boolean[3];
        SessionWorker client = new SessionWorker("127.0.0.1", host.getLocalPort(), false, "") {
            @Override void stream() throws IOException {
                DatagramPacket packet = new DatagramPacket(new byte[64], 64);
                assert receive(packet, 200) && connected;
                ack.countDown();
                long now = System.nanoTime();
                // Right after subscribe, a 500 ms interval must throttle the tickle.
                results[0] = maybeSendUplinkTickle(now, 500_000_000L);
                // Advancing past the interval sends exactly one PAB_PING.
                results[1] = maybeSendUplinkTickle(now + 600_000_000L, 500_000_000L);
                results[2] = maybeSendUplinkTickle(now + 700_000_000L, 500_000_000L);
                while (running()) receive(packet, 100);
            }

            @Override void finished(String error) {
                assert "".equals(error) : error;
                done.countDown();
            }
        };
        Thread t = new Thread(client);
        t.setDaemon(true);
        t.start();
        SocketAddress peer = respond(host, "PAB_ACK\n");
        assert ack.await(1, TimeUnit.SECONDS);
        DatagramPacket ping = read(host);
        assert peer.equals(ping.getSocketAddress()) && "PAB_PING\n".equals(body(ping));
        client.requestStop(SessionWorker.Stop.USER);
        for (int i = 0; i < 3; i++) {
            DatagramPacket bye = read(host);
            assert peer.equals(bye.getSocketAddress()) && "PAB_BYE\n".equals(body(bye));
        }
        assert done.await(1, TimeUnit.SECONDS);
        assert !results[0] && results[1] && !results[2] : "tickle interval mismatch";
    }

    public static void main(String[] args) throws Exception {
        if (!SessionStopTest.class.desiredAssertionStatus()) throw new IllegalStateException("Use -ea");
        recoverFromClosedPort();
        try (DatagramSocket host = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            host.setSoTimeout(1200);
            reconnect(host);
            for (int wait : new int[]{10, 250}) {
                for (int delay : new int[]{100, 1300, 1900}) disconnect(host, wait, delay);
            }
            Client denied = new Client(host, 10);
            respond(host, "PAB_DENY\n");
            denied.checkExit("Invalid PIN");
            Client ended = new Client(host, 250, true);
            SocketAddress peer = respond(host, "PAB_ACK\n");
            // The second SUB must arrive within the socket timeout, which is
            // shorter than the regular 2 s renewal. It uses the same socket.
            assert peer.equals(respond(host, "PAB_HOST_BYE\n"));
            ended.checkExit("Host disconnected");
            testUplinkTickle(host);
            host.setSoTimeout(100);
            try {
                read(host);
                throw new AssertionError("Unexpected BYE");
            } catch (SocketTimeoutException expected) {
                System.out.println("SessionStopTest passed");
            }
        }
    }
}
