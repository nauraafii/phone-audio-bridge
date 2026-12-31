package com.phoneaudio.app;

/** Gives an idle session time to probe after the receive path goes quiet. */
final class IdleRecovery {
    static final int WAIT = 0;
    static final int PROBE = 1;
    static final int LOST = 2;

    private static final long ACTIVE_TIMEOUT_MS = 5000L;
    // The host normally sends a keepalive every second and expires the client after six.
    private static final long IDLE_PROBE_MS = 3000L;
    private static final long PROBE_GRACE_MS = 8000L;

    private long probeStartedMs = -1L;

    void received() {
        probeStartedMs = -1L;
    }

    int check(long nowMs, long receiveGapMs, boolean idle, boolean wifiReleased) {
        if (probeStartedMs >= 0) {
            return nowMs - probeStartedMs >= PROBE_GRACE_MS ? LOST : WAIT;
        }

        long deadline = wifiReleased ? IDLE_PROBE_MS : ACTIVE_TIMEOUT_MS;
        if (receiveGapMs < deadline) return WAIT;
        if (!idle) return LOST;

        probeStartedMs = nowMs;
        return PROBE;
    }
}
