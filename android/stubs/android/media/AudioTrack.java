package android.media;

public class AudioTrack {
    public static final int MODE_STREAM = 1;
    public static final int PERFORMANCE_MODE_LOW_LATENCY = 1;
    public static final int ERROR_DEAD_OBJECT = -6;

    public static int getMinBufferSize(int sampleRateInHz, int channelConfig, int audioFormat) {
        throw new UnsupportedOperationException("stub");
    }

    public void play() {
        throw new UnsupportedOperationException("stub");
    }

    public void pause() {
        throw new UnsupportedOperationException("stub");
    }

    public void flush() {
        throw new UnsupportedOperationException("stub");
    }

    public int write(byte[] audioData, int offsetInBytes, int sizeInBytes) {
        throw new UnsupportedOperationException("stub");
    }

    public void stop() {
        throw new UnsupportedOperationException("stub");
    }

    public void release() {
        throw new UnsupportedOperationException("stub");
    }

    public static class Builder {
        public Builder setAudioAttributes(AudioAttributes attributes) {
            throw new UnsupportedOperationException("stub");
        }

        public Builder setAudioFormat(AudioFormat format) {
            throw new UnsupportedOperationException("stub");
        }

        public Builder setBufferSizeInBytes(int bufferSizeInBytes) {
            throw new UnsupportedOperationException("stub");
        }

        public Builder setTransferMode(int mode) {
            throw new UnsupportedOperationException("stub");
        }

        public Builder setPerformanceMode(int performanceMode) {
            throw new UnsupportedOperationException("stub");
        }

        public AudioTrack build() {
            throw new UnsupportedOperationException("stub");
        }
    }
}
