package com.phoneaudio.app;

public final class IdleRecoveryTest {
    public static void main(String[] args) {
        IdleRecovery idle = new IdleRecovery();

        // Healthy keepalives prevent disconnect across a full silent film.
        for (long now = 1000; now <= 7_200_000; now += 1000) {
            assert idle.check(now, 1000, true) == IdleRecovery.WAIT;
            idle.received();
        }

        // When Wi-Fi leaves low-latency mode, reacquire the lock before the old deadline.
        assert idle.check(8000, 2999, true) == IdleRecovery.WAIT;
        assert idle.check(8001, 3000, true) == IdleRecovery.PROBE;
        assert idle.check(11001, 6000, false) == IdleRecovery.WAIT;
        idle.received(); // Valid ACK or keepalive after more than five seconds of loss.
        assert idle.check(11002, 0, false) == IdleRecovery.WAIT;
        assert idle.check(16002, 5000, false) == IdleRecovery.PROBE;
        assert idle.check(24002, 13000, false) == IdleRecovery.REOPEN;
        assert idle.check(31002, 20000, false) == IdleRecovery.WAIT;
        idle.received();
        assert idle.check(31003, 0, false) == IdleRecovery.WAIT;

        // The same recovery applies to established playback and is bounded.
        assert idle.check(36003, 5000, false) == IdleRecovery.PROBE;
        assert idle.check(44003, 13000, false) == IdleRecovery.REOPEN;
        assert idle.check(76002, 44999, false) == IdleRecovery.WAIT;
        assert idle.check(76003, 45000, false) == IdleRecovery.LOST;
        System.out.println("IdleRecoveryTest passed");
    }
}
