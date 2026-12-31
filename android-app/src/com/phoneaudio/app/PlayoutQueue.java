package com.phoneaudio.app;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;

/** Bounded, slot-reusing reorder window for a single stretch of audio. */
final class PlayoutQueue {
    private static final int DEFAULT_SLOT_BYTES = 512;
    private static final int MAX_SLOT_BYTES = 4096;

    private static final class Slot {
        byte[] data;
        int length;

        Slot(int initialCapacity) {
            this.data = new byte[initialCapacity];
        }
    }

    private final TreeMap<Long, Slot> packets = new TreeMap<>();
    private final ArrayDeque<Slot> freeSlots = new ArrayDeque<>();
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

    private Slot acquireSlot(int length) {
        Slot slot = freeSlots.pollFirst();
        if (slot == null) {
            return new Slot(Math.max(DEFAULT_SLOT_BYTES, length));
        }
        if (slot.data.length < length) {
            slot.data = new byte[Math.min(MAX_SLOT_BYTES, Math.max(slot.data.length * 2, length))];
        }
        return slot;
    }

    private void recycleSlot(Slot slot) {
        if (slot != null && freeSlots.size() < 16) {
            slot.length = 0;
            freeSlots.addFirst(slot);
        }
    }

    boolean offer(long sequence, byte[] data, int capacity) {
        return offerCopy(sequence, data, 0, data.length, capacity);
    }

    boolean offerCopy(long sequence, byte[] src, int offset, int length, int capacity) {
        if (length < 0 || length > MAX_SLOT_BYTES || capacity <= 0) return false;
        long number = unwrap(sequence);
        if ((started && number < next) || packets.containsKey(number)) return false;
        if (newest == null || number > newest) newest = number;
        if (next == null || (!started && number < next)) next = number;
        Slot slot = acquireSlot(length);
        System.arraycopy(src, offset, slot.data, 0, length);
        slot.length = length;
        packets.put(number, slot);
        while (packets.size() > capacity) {
            Map.Entry<Long, Slot> evicted = packets.pollFirstEntry();
            long discarded = evicted.getKey();
            recycleSlot(evicted.getValue());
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

    private Slot pollSlot(long nowMs, int reorderWaitMs) {
        Map.Entry<Long, Slot> first = packets.firstEntry();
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

    /** Copies the next ready payload into dst without allocating; returns length or -1. */
    int pollInto(long nowMs, int reorderWaitMs, byte[] dst) {
        Slot slot = pollSlot(nowMs, reorderWaitMs);
        if (slot == null) return -1;
        int len = slot.length;
        if (len > dst.length) {
            recycleSlot(slot);
            return -1;
        }
        System.arraycopy(slot.data, 0, dst, 0, len);
        recycleSlot(slot);
        return len;
    }

    byte[] poll(long nowMs, int reorderWaitMs) {
        Slot slot = pollSlot(nowMs, reorderWaitMs);
        if (slot == null) return null;
        byte[] copy = Arrays.copyOf(slot.data, slot.length);
        recycleSlot(slot);
        return copy;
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
        while (!packets.isEmpty()) {
            recycleSlot(packets.pollFirstEntry().getValue());
        }
        next = null;
        newest = null;
        started = false;
        waitingSinceMs = -1;
    }
}
