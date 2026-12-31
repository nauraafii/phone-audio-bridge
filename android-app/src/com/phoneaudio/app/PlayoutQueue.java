package com.phoneaudio.app;

import java.util.Arrays;

/** O(1) bounded circular ring buffer with zero per-packet allocation and transit skew tracking. */
final class PlayoutQueue {
    static final int CAPACITY = 32; /* 640 ms @ 20 ms/frame */
    private static final int MASK = CAPACITY - 1;
    private static final int DEFAULT_SLOT_BYTES = 512;
    private static final int MAX_SLOT_BYTES = 4096;

    private final boolean[] occupied = new boolean[CAPACITY];
    private final long[] slotSeq = new long[CAPACITY];
    private final long[] slotSenderTsUs = new long[CAPACITY];
    private final long[] slotArrivalMs = new long[CAPACITY];
    private final int[] slotLen = new int[CAPACITY];
    private final byte[][] slotData = new byte[CAPACITY][];

    private int count;
    private long oldestSeq;
    private long newestSeq;
    private long nextSeq;
    private boolean hasNewest;
    private boolean hasNext;
    private boolean started;
    private long waitingSinceMs = -1L;

    private boolean hasSenderTs;
    private long lastSenderTsUs;
    private boolean hasTransitBase;
    private long minTransitUs;
    private long lastJitterMs;

    long lost;
    long dropped;

    private long unwrap(long sequence) {
        return hasNewest ? (newestSeq + (int) (sequence - newestSeq)) : sequence;
    }

    private void ensureSlotCapacity(int idx, int length) {
        byte[] buf = slotData[idx];
        if (buf == null) {
            slotData[idx] = new byte[Math.max(DEFAULT_SLOT_BYTES, length)];
        } else if (buf.length < length) {
            slotData[idx] = new byte[Math.min(MAX_SLOT_BYTES, Math.max(buf.length * 2, length))];
        }
    }

    private void advanceOldestFrom(long startSeq) {
        if (count == 0) {
            return;
        }
        for (long s = startSeq; s <= newestSeq; s++) {
            if (occupied[(int) (s & MASK)]) {
                oldestSeq = s;
                return;
            }
        }
        count = 0;
    }

    private void evictOldest() {
        if (count == 0) {
            return;
        }
        int idx = (int) (oldestSeq & MASK);
        long discarded = oldestSeq;
        occupied[idx] = false;
        slotLen[idx] = 0;
        count--;
        advanceOldestFrom(discarded + 1L);
        nextSeq = discarded + 1L;
        hasNext = true;
        started = true;
        waitingSinceMs = -1L;
        dropped++;
    }

    private void updateTransit(long senderTsUs, long arrivalMs) {
        long unwrappedTs;
        if (hasSenderTs) {
            unwrappedTs = lastSenderTsUs + (int) (senderTsUs - lastSenderTsUs);
        } else {
            unwrappedTs = senderTsUs;
            hasSenderTs = true;
        }
        lastSenderTsUs = unwrappedTs;
        long transitUs = arrivalMs * 1000L - unwrappedTs;
        if (!hasTransitBase || transitUs < minTransitUs) {
            minTransitUs = transitUs;
            hasTransitBase = true;
            lastJitterMs = 0L;
        } else {
            long deltaUs = transitUs - minTransitUs;
            lastJitterMs = deltaUs / 1000L;
            /* Slow upward relaxation (~0.1%/frame) tracks 10-100 ppm sender/DAC clock drift. */
            minTransitUs += deltaUs >> 10;
        }
    }

    boolean offer(long sequence, byte[] data, int capacity) {
        return offerCopy(sequence, 0L, -1L, data, 0, data.length, capacity);
    }

    boolean offerCopy(long sequence, byte[] src, int offset, int length, int capacity) {
        return offerCopy(sequence, 0L, -1L, src, offset, length, capacity);
    }

    boolean offerCopy(long sequence, long senderTsUs, long arrivalMs,
                      byte[] src, int offset, int length, int capacity) {
        if (length < 0 || length > MAX_SLOT_BYTES || capacity <= 0) {
            return false;
        }
        int cap = capacity > CAPACITY ? CAPACITY : capacity;
        long number = unwrap(sequence);
        if (started && hasNext && number < nextSeq) {
            return false;
        }
        if (hasNewest && newestSeq - number >= CAPACITY) {
            return false;
        }
        boolean jumped = false;
        while (count > 0 && number - oldestSeq >= CAPACITY) {
            evictOldest();
            jumped = true;
        }
        if (jumped && count == 0) {
            /* Entire ring window was invalidated by a huge forward jump; re-anchor at number. */
            hasNext = false;
            started = false;
            waitingSinceMs = -1L;
        }
        int idx = (int) (number & MASK);
        if (occupied[idx]) {
            return false;
        }
        ensureSlotCapacity(idx, length);
        System.arraycopy(src, offset, slotData[idx], 0, length);
        occupied[idx] = true;
        slotSeq[idx] = number;
        slotSenderTsUs[idx] = senderTsUs;
        slotArrivalMs[idx] = arrivalMs;
        slotLen[idx] = length;
        count++;

        if (count == 1 || number < oldestSeq) {
            oldestSeq = number;
        }
        if (!hasNewest || number > newestSeq) {
            newestSeq = number;
            hasNewest = true;
        }
        if (!hasNext || (!started && number < nextSeq)) {
            nextSeq = number;
            hasNext = true;
        }
        while (count > cap) {
            evictOldest();
        }
        if (arrivalMs >= 0L) {
            updateTransit(senderTsUs, arrivalMs);
        }
        return true;
    }

    int size() {
        return count;
    }

    long lastJitterMs() {
        return lastJitterMs;
    }

    private int pollSlotIndex(long nowMs, int reorderWaitMs) {
        if (count == 0) {
            return -1;
        }
        long missing = oldestSeq - nextSeq;
        if (missing > 0L) {
            if (waitingSinceMs < 0L) {
                waitingSinceMs = nowMs;
            }
            if (nowMs - waitingSinceMs < reorderWaitMs) {
                return -1;
            }
            if (missing <= 1000L) {
                lost += missing;
            }
        }
        waitingSinceMs = -1L;
        int idx = (int) (oldestSeq & MASK);
        long popped = oldestSeq;
        nextSeq = popped + 1L;
        hasNext = true;
        started = true;
        occupied[idx] = false;
        count--;
        advanceOldestFrom(popped + 1L);
        return idx;
    }

    /** Copies the next ready payload into dst without allocating; returns length or -1. */
    int pollInto(long nowMs, int reorderWaitMs, byte[] dst) {
        int idx = pollSlotIndex(nowMs, reorderWaitMs);
        if (idx < 0) {
            return -1;
        }
        int len = slotLen[idx];
        slotLen[idx] = 0;
        if (len > dst.length) {
            return -1;
        }
        System.arraycopy(slotData[idx], 0, dst, 0, len);
        return len;
    }

    byte[] poll(long nowMs, int reorderWaitMs) {
        int idx = pollSlotIndex(nowMs, reorderWaitMs);
        if (idx < 0) {
            return null;
        }
        int len = slotLen[idx];
        slotLen[idx] = 0;
        return Arrays.copyOf(slotData[idx], len);
    }

    boolean controlIsCurrent(long sequence) {
        long number = unwrap(sequence);
        if (hasNewest && number <= newestSeq) {
            return false;
        }
        newestSeq = number;
        hasNewest = true;
        return true;
    }

    void startAfterControl(long sequence) {
        clear();
        hasNewest = true;
        newestSeq = sequence;
        hasNext = true;
        nextSeq = sequence + 1L;
        started = true;
    }

    void clear() {
        Arrays.fill(occupied, false);
        Arrays.fill(slotLen, 0);
        count = 0;
        oldestSeq = 0L;
        newestSeq = 0L;
        nextSeq = 0L;
        hasNewest = false;
        hasNext = false;
        started = false;
        waitingSinceMs = -1L;
        hasSenderTs = false;
        lastSenderTsUs = 0L;
        hasTransitBase = false;
        minTransitUs = 0L;
        lastJitterMs = 0L;
    }
}
