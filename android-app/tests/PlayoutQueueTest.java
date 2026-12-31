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
        System.out.println("PlayoutQueueTest passed");
    }
}
