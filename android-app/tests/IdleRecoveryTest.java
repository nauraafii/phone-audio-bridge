package com.phoneaudio.app;

public final class IdleRecoveryTest {
    public static void main(String[] args) {
        IdleRecovery idle = new IdleRecovery();

        // Healthy keepalives prevent disconnect across a full silent film.
        for (long now = 1000; now <= 7_200_000; now += 1000) {
            assert idle.check(now, 1000, true, true) == IdleRecovery.WAIT;
            idle.received();
        }

        // When Wi-Fi leaves low-latency mode, reacquire the lock before the old deadline.
        assert idle.check(8000, 2999, true, true) == IdleRecovery.WAIT;
        assert idle.check(8001, 3000, true, true) == IdleRecovery.PROBE;
        assert idle.check(11001, 6000, true, false) == IdleRecovery.WAIT;
        idle.received(); // Valid ACK or keepalive after more than five seconds of loss.
        assert idle.check(11002, 0, true, false) == IdleRecovery.WAIT;
        assert idle.check(16002, 5000, true, false) == IdleRecovery.PROBE;
        assert idle.check(24001, 12999, true, false) == IdleRecovery.WAIT;
        assert idle.check(24002, 13000, true, false) == IdleRecovery.LOST;

        // An active stream still has the original deadline.
        idle.received();
        assert idle.check(29999, 4999, false, false) == IdleRecovery.WAIT;
        assert idle.check(30000, 5000, false, false) == IdleRecovery.LOST;
        System.out.println("IdleRecoveryTest passed");
    }
}
