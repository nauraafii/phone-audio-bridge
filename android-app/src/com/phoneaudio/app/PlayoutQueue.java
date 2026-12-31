package com.phoneaudio.app;

import java.util.Map;
import java.util.TreeMap;

/** Bounded reorder window for a single stretch of audio. */
final class PlayoutQueue {
    private final TreeMap<Long, byte[]> packets = new TreeMap<>();
    private Long next;
    private Long newest;
    private boolean started;
    private long waitingSinceMs = -1;
    long lost;
    long dropped;

    private long unwrap(long sequence) {
        // Choosing the closest 32-bit representation also handles wraparound.
        return newest == null ? sequence : newest + (int) (sequence - newest);
    }

    boolean offer(long sequence, byte[] data, int capacity) {
        long number = unwrap(sequence);
        if ((started && number < next) || packets.containsKey(number)) return false;
        if (newest == null || number > newest) newest = number;
        if (next == null || (!started && number < next)) next = number;
        packets.put(number, data);
        while (packets.size() > capacity) {
            long discarded = packets.pollFirstEntry().getKey();
            next = discarded + 1;
            started = true;
            waitingSinceMs = -1;
            dropped++;
        }
        return true;
    }

    int size() {
        return packets.size();
    }

    byte[] poll(long nowMs, int reorderWaitMs) {
        Map.Entry<Long, byte[]> first = packets.firstEntry();
        if (first == null) return null;
        long missing = first.getKey() - next;
        if (missing > 0) {
            if (waitingSinceMs < 0) waitingSinceMs = nowMs;
            if (nowMs - waitingSinceMs < reorderWaitMs) return null;
            if (missing <= 1000) lost += missing;
        }
        waitingSinceMs = -1;
        next = first.getKey() + 1;
        started = true;
        return packets.pollFirstEntry().getValue();
    }

    boolean controlIsCurrent(long sequence) {
        long number = unwrap(sequence);
        if (newest != null && number <= newest) return false;
        newest = number;
        return true;
    }

    void startAfterControl(long sequence) {
        clear();
        newest = sequence;
        next = sequence + 1;
        started = true;
    }

    void clear() {
        packets.clear();
        next = null;
        newest = null;
        started = false;
        waitingSinceMs = -1;
    }
}
