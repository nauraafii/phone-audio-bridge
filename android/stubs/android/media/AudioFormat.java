package android.media;

public class AudioFormat {
    public static final int CHANNEL_OUT_STEREO = 12;
    public static final int ENCODING_PCM_16BIT = 2;

    public static class Builder {
        public Builder setSampleRate(int sampleRate) {
            throw new UnsupportedOperationException("stub");
        }

        public Builder setChannelMask(int channelMask) {
            throw new UnsupportedOperationException("stub");
        }

        public Builder setEncoding(int encoding) {
            throw new UnsupportedOperationException("stub");
        }

        public AudioFormat build() {
            throw new UnsupportedOperationException("stub");
        }
    }
}
