package com.phoneaudio.app;

public final class PlayoutQueueTest {
    private static void offer(PlayoutQueue queue, long seq, int cap) {
        queue.offer(seq, new byte[]{(byte) seq}, cap);
    }

    public static void main(String[] args) {
        if (!PlayoutQueueTest.class.desiredAssertionStatus()) throw new AssertionError("Use -ea");
        PlayoutQueue queue = new PlayoutQueue();
        offer(queue, 100, 7);
        offer(queue, 102, 7);
        assert queue.poll(0, 20)[0] == 100;
        assert queue.poll(1, 20) == null : "Must wait briefly for 101";
        offer(queue, 101, 7);
        offer(queue, 102, 7);
        assert queue.poll(10, 20)[0] == 101;
        assert queue.poll(11, 20)[0] == 102;
        assert queue.size() == 0 && queue.lost == 0;

        offer(queue, 104, 7);
        assert queue.poll(20, 20) == null;
        assert queue.poll(39, 20) == null;
        assert queue.poll(40, 20)[0] == 104;
        offer(queue, 103, 7);
        assert queue.size() == 0 && queue.lost == 1;

        queue.clear();
        offer(queue, 0xffff_ffffL, 7);
        offer(queue, 0, 7);
        assert queue.poll(0, 20)[0] == -1;
        assert queue.poll(1, 20)[0] == 0;

        queue.clear();
        assert queue.controlIsCurrent(200);
        queue.startAfterControl(200);
        offer(queue, 199, 7);
        assert queue.size() == 0;
        offer(queue, 201, 7);
        assert !queue.controlIsCurrent(200) : "Old silence marker must not flush current audio";
        assert queue.poll(2, 20)[0] == (byte) 201;

        queue.clear();
        for (int i = 0; i < 9; i++) offer(queue, i, 4);
        assert queue.size() == 4 && queue.dropped == 5;
        assert queue.poll(0, 20)[0] == 5;

        queue.clear();
        byte[] frame = new byte[120];
        frame[16] = 42;
        frame[17] = 99;
        assert queue.offerCopy(500, frame, 16, 40, 4);
        frame[16] = 0; // Mutate caller buffer to ensure copy isolation.
        byte[] dst = new byte[64];
        assert queue.pollInto(0, 20, dst) == 40;
        assert dst[0] == 42 && dst[1] == 99;
        assert queue.pollInto(1, 20, dst) == -1;
        assert !queue.offerCopy(501, new byte[4097], 0, 4097, 4) : "Oversized payload must be rejected";
        assert queue.offerCopy(501, new byte[32], 0, 32, 4);
        assert queue.pollInto(2, 20, new byte[16]) == -1 : "Short dst must fail cleanly";
        // Confirm recycled slots stay healthy across multiple bursts.
        for (int round = 0; round < 5; round++) {
            for (int i = 0; i < 8; i++) {
                byte[] src = new byte[16 + i];
                src[0] = (byte) (round * 10 + i);
                assert queue.offerCopy(600 + round * 10 + i, src, 0, src.length, 4);
            }
            for (int i = 4; i < 8; i++) {
                int len = queue.pollInto(10 + round, 20, dst);
                assert len == 16 + i && dst[0] == (byte) (round * 10 + i);
            }
        }
        // Large 26-frame post-blackout burst must fit with zero drops inside the 32-slot ring.
        queue.clear();
        long dropsBefore = queue.dropped;
        for (int i = 0; i < 26; i++) {
            byte[] src = new byte[48];
            src[0] = (byte) i;
            assert queue.offerCopy(1000 + i, i * 20_000L, 1000L + (i == 15 ? 250L : i * 20L),
                    src, 0, src.length, 26);
        }
        assert queue.size() == 26 && queue.dropped == dropsBefore;
        for (int i = 0; i < 26; i++) {
            int len = queue.pollInto(2000L, 20, dst);
            assert len == 48 && dst[0] == (byte) i;
        }
        assert queue.size() == 0;
        // Transit jitter & slow clock-drift tracking across 32-bit sender timestamp wraparound.
        queue.clear();
        long baseTs = 0xFFFF_0000L;
        assert queue.offerCopy(2000, baseTs, 5000L, frame, 0, 24, 16);
        assert queue.lastJitterMs() == 0L;
        assert queue.offerCopy(2001, (baseTs + 20_000L) & 0xFFFF_FFFFL, 5020L, frame, 0, 24, 16);
        assert queue.lastJitterMs() == 0L;
        assert queue.offerCopy(2002, (baseTs + 40_000L) & 0xFFFF_FFFFL, 5140L, frame, 0, 24, 16);
        assert queue.lastJitterMs() >= 90L : "Expected jitter spike >=90 ms, got " + queue.lastJitterMs();
        // 5000-frame soak across ring wraparound and sequence jumps.
        queue.clear();
        for (int i = 0; i < 5000; i++) {
            byte[] src = new byte[32];
            src[0] = (byte) (i & 0xFF);
            assert queue.offerCopy(3000 + i, i * 20_000L, i * 20L, src, 0, src.length, 26);
            int len = queue.pollInto(i * 20L, 20, dst);
            assert len == 32 && dst[0] == (byte) (i & 0xFF);
        }
        // Huge sequence jump (>CAPACITY) must evict stale slots cleanly without corrupting state.
        queue.clear();
        assert queue.offerCopy(10, 0L, 0L, frame, 0, 16, 26);
        assert queue.offerCopy(100, 0L, 0L, frame, 0, 20, 26);
        assert queue.size() == 1;
        assert queue.pollInto(100L, 20, dst) == 20;
        System.out.println("PlayoutQueueTest passed");
    }
}
