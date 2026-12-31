package com.phoneaudio.app;

/** Tracks retry deadlines for an established session, independently of audio silence. */
final class IdleRecovery {
    static final int WAIT = 0;
    static final int PROBE = 1;
    static final int REOPEN = 2;
    static final int LOST = 3;

    private static final long REPLY_TIMEOUT_MS = 5000L;
    private static final long IDLE_PROBE_MS = 3000L;
    private static final long REOPEN_AFTER_PROBE_MS = 8000L;
    private static final long RECOVERY_LIMIT_MS = 45000L;

    private long probeStartedMs = -1L;
    private boolean reopened;

    void received() {
        probeStartedMs = -1L;
        reopened = false;
    }

    boolean isRecovering() {
        return probeStartedMs >= 0;
    }

    int check(long nowMs, long receiveGapMs, boolean wifiReleased) {
        if (receiveGapMs >= RECOVERY_LIMIT_MS) return LOST;
        if (isRecovering()) {
            if (!reopened && nowMs - probeStartedMs >= REOPEN_AFTER_PROBE_MS) {
                reopened = true;
                return REOPEN;
            }
            return WAIT;
        }

        long deadline = wifiReleased ? IDLE_PROBE_MS : REPLY_TIMEOUT_MS;
        if (receiveGapMs < deadline) return WAIT;
        probeStartedMs = nowMs;
        return PROBE;
    }
}
